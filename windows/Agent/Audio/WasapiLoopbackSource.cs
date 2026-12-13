using Microsoft.Extensions.Logging;
using NAudio.CoreAudioApi;
using NAudio.CoreAudioApi.Interfaces;
using NAudio.Wave;
using NAudio.Wave.SampleProviders;
using PhonePeriph.Protocol;

namespace PhonePeriph.Agent.Audio;

/// <summary>
/// Captures the Windows default render endpoint via NAudio <see cref="WasapiLoopbackCapture"/>,
/// converts/resamples any mix format to PCM16 LE at the requested sample rate and channel count,
/// slices into exact 20 ms frames, and re-initializes on default device change or removal via
/// <see cref="IMMNotificationClient"/>.
/// </summary>
public sealed class WasapiLoopbackSource : ILoopbackSource, IDisposable
{
    private readonly ILogger<WasapiLoopbackSource> _logger;
    private readonly SemaphoreSlim _lifecycleGate = new(1, 1);
    private readonly object _pipelineGate = new();

    private MMDeviceEnumerator? _enumerator;
    private NotificationClient? _notificationClient;
    private MMDevice? _device;
    private WasapiLoopbackCapture? _capture;
    private BufferedWaveProvider? _captureBuffer;
    private IWaveProvider? _pcm16Provider;

    private string? _currentDeviceId;
    private string? _currentDeviceName;
    private int _targetSampleRate = 48000;
    private int _targetChannels = 2;
    private int _targetFrameDurationMs = ProtocolConstants.AudioFrameDurationMs;
    private int _targetFrameBytes = 3840;
    private byte[] _frameAccum = new byte[3840];
    private int _frameAccumCount;
    private readonly byte[] _drainScratch = new byte[8192];

    private volatile bool _isCapturing;
    private bool _disposed;

    public WasapiLoopbackSource(ILogger<WasapiLoopbackSource> logger)
    {
        _logger = logger;
    }

    public string Id => "wasapi-loopback";
    public string? CurrentDeviceName => _currentDeviceName;
    public bool IsCapturing => _isCapturing;

    public event Action<ReadOnlyMemory<byte>>? FrameAvailable;

    public Task StartAsync(int sampleRate, int channels, CancellationToken ct = default) =>
        StartAsync(sampleRate, channels, ProtocolConstants.AudioFrameDurationMs, ct);

    public async Task StartAsync(int sampleRate, int channels, int frameDurationMs, CancellationToken ct = default)
    {
        ObjectDisposedException.ThrowIf(_disposed, this);
        int normalizedFrameMs = SettingsDocument.NormalizeFrameDurationMs(frameDurationMs);

        await _lifecycleGate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            _targetSampleRate = sampleRate;
            _targetChannels = channels;
            _targetFrameDurationMs = normalizedFrameMs;
            _targetFrameBytes = (sampleRate * normalizedFrameMs / 1000) * channels * 2;
            _frameAccum = new byte[_targetFrameBytes];
            _frameAccumCount = 0;

            EnsureNotificationRegistered();
            _isCapturing = true;
            StartCaptureOnDefaultDevice("start");
        }
        finally
        {
            _lifecycleGate.Release();
        }
    }

    public async Task StopAsync(CancellationToken ct = default)
    {
        await _lifecycleGate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            _isCapturing = false;
            StopCaptureInternal();
            UnregisterNotification();
        }
        finally
        {
            _lifecycleGate.Release();
        }
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        _isCapturing = false;
        StopCaptureInternal();
        UnregisterNotification();
        _lifecycleGate.Dispose();
    }

    private void EnsureNotificationRegistered()
    {
        if (_enumerator is not null) return;
        _enumerator = new MMDeviceEnumerator();
        _notificationClient = new NotificationClient(this);
        _enumerator.RegisterEndpointNotificationCallback(_notificationClient);
    }

    private void UnregisterNotification()
    {
        if (_enumerator is not null && _notificationClient is not null)
        {
            try
            {
                _enumerator.UnregisterEndpointNotificationCallback(_notificationClient);
            }
            catch (Exception ex)
            {
                _logger.LogDebug(ex, "UnregisterEndpointNotificationCallback failed");
            }
        }
        _notificationClient = null;
        _enumerator?.Dispose();
        _enumerator = null;
    }

    private void StartCaptureOnDefaultDevice(string reason)
    {
        StopCaptureInternal();

        MMDeviceEnumerator? enumerator = _enumerator;
        if (enumerator is null) return;

        MMDevice device;
        try
        {
            device = enumerator.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "No default render endpoint available ({Reason})", reason);
            _currentDeviceId = null;
            _currentDeviceName = null;
            return;
        }

        WasapiLoopbackCapture capture;
        try
        {
            capture = new WasapiLoopbackCapture(device);
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Failed to create WasapiLoopbackCapture for '{Device}' ({Reason})", device.FriendlyName, reason);
            device.Dispose();
            _currentDeviceId = null;
            _currentDeviceName = null;
            return;
        }

        WaveFormat mixFormat = capture.WaveFormat;
        var captureBuffer = new BufferedWaveProvider(mixFormat)
        {
            BufferDuration = TimeSpan.FromMilliseconds(500),
            ReadFully = false,
            DiscardOnBufferOverflow = true
        };

        ISampleProvider sampleProvider = captureBuffer.ToSampleProvider();
        if (_targetChannels == 2 && sampleProvider.WaveFormat.Channels == 1)
        {
            sampleProvider = new MonoToStereoSampleProvider(sampleProvider);
        }
        else if (_targetChannels == 2 && sampleProvider.WaveFormat.Channels > 2)
        {
            var mux = new MultiplexingSampleProvider(new[] { sampleProvider }, 2);
            sampleProvider = mux;
        }
        else if (_targetChannels == 1 && sampleProvider.WaveFormat.Channels > 1)
        {
            sampleProvider = new StereoToMonoSampleProvider(sampleProvider);
        }

        if (sampleProvider.WaveFormat.SampleRate != _targetSampleRate)
        {
            sampleProvider = new WdlResamplingSampleProvider(sampleProvider, _targetSampleRate);
        }

        IWaveProvider pcm16Provider = new SampleToWaveProvider16(sampleProvider);

        lock (_pipelineGate)
        {
            _device = device;
            _capture = capture;
            _captureBuffer = captureBuffer;
            _pcm16Provider = pcm16Provider;
            _frameAccumCount = 0;
            _currentDeviceId = device.ID;
            _currentDeviceName = device.FriendlyName;
        }

        capture.DataAvailable += OnDataAvailable;
        capture.RecordingStopped += OnRecordingStopped;
        capture.StartRecording();

        _logger.LogInformation(
            "WASAPI loopback started ({Reason}): device='{DeviceName}' id='{DeviceId}' mixFormat={MixRate}Hz/{MixCh}ch/{MixEnc} -> target={TargetRate}Hz/{TargetCh}ch/PCM16 frameMs={FrameMs}",
            reason,
            device.FriendlyName,
            device.ID,
            mixFormat.SampleRate,
            mixFormat.Channels,
            mixFormat.Encoding,
            _targetSampleRate,
            _targetChannels,
            _targetFrameDurationMs);
    }

    private void StopCaptureInternal()
    {
        WasapiLoopbackCapture? capture;
        MMDevice? device;

        lock (_pipelineGate)
        {
            capture = _capture;
            device = _device;
            _capture = null;
            _device = null;
            _captureBuffer = null;
            _pcm16Provider = null;
            _frameAccumCount = 0;
        }

        if (capture is not null)
        {
            capture.DataAvailable -= OnDataAvailable;
            capture.RecordingStopped -= OnRecordingStopped;
            try { capture.StopRecording(); } catch { /* ignore */ }
            capture.Dispose();
        }

        device?.Dispose();
    }

    private void OnDataAvailable(object? sender, WaveInEventArgs e)
    {
        if (!_isCapturing || e.BytesRecorded <= 0) return;

        BufferedWaveProvider? captureBuffer;
        IWaveProvider? pcm16Provider;
        lock (_pipelineGate)
        {
            captureBuffer = _captureBuffer;
            pcm16Provider = _pcm16Provider;
        }

        if (captureBuffer is null || pcm16Provider is null) return;

        captureBuffer.AddSamples(e.Buffer, 0, e.BytesRecorded);

        while (true)
        {
            int read = pcm16Provider.Read(_drainScratch, 0, _drainScratch.Length);
            if (read <= 0) break;

            int offset = 0;
            while (offset < read)
            {
                int needed = _targetFrameBytes - _frameAccumCount;
                int toCopy = Math.Min(needed, read - offset);
                Buffer.BlockCopy(_drainScratch, offset, _frameAccum, _frameAccumCount, toCopy);
                _frameAccumCount += toCopy;
                offset += toCopy;

                if (_frameAccumCount == _targetFrameBytes)
                {
                    var frame = new byte[_targetFrameBytes];
                    Buffer.BlockCopy(_frameAccum, 0, frame, 0, _targetFrameBytes);
                    _frameAccumCount = 0;
                    FrameAvailable?.Invoke(frame);
                }
            }
        }
    }

    private void OnRecordingStopped(object? sender, StoppedEventArgs e)
    {
        if (e.Exception is not null)
        {
            _logger.LogWarning(e.Exception, "WASAPI loopback recording stopped with error; scheduling re-init");
            ScheduleReinitialize("recording_stopped_error");
        }
    }

    private void ScheduleReinitialize(string reason)
    {
        if (!_isCapturing || _disposed) return;

        _ = Task.Run(async () =>
        {
            try
            {
                await Task.Delay(50).ConfigureAwait(false);
                await _lifecycleGate.WaitAsync().ConfigureAwait(false);
                try
                {
                    if (!_isCapturing || _disposed) return;
                    _logger.LogInformation("Re-initializing WASAPI loopback capture (reason={Reason})", reason);
                    StartCaptureOnDefaultDevice(reason);
                }
                finally
                {
                    _lifecycleGate.Release();
                }
            }
            catch (Exception ex)
            {
                _logger.LogError(ex, "Failed to re-initialize WASAPI loopback capture ({Reason})", reason);
            }
        });
    }

    private sealed class NotificationClient : IMMNotificationClient
    {
        private readonly WasapiLoopbackSource _owner;

        public NotificationClient(WasapiLoopbackSource owner)
        {
            _owner = owner;
        }

        public void OnDeviceStateChanged(string deviceId, DeviceState newState)
        {
            if (string.Equals(deviceId, _owner._currentDeviceId, StringComparison.OrdinalIgnoreCase) &&
                newState is DeviceState.Unplugged or DeviceState.Disabled or DeviceState.NotPresent)
            {
                _owner._logger.LogInformation(
                    "Active render device '{DeviceId}' state changed to {State}; triggering loopback re-init",
                    deviceId,
                    newState);
                _owner.ScheduleReinitialize($"device_state_{newState}");
            }
        }

        public void OnDeviceAdded(string pwstrDeviceId)
        {
            // No-op; OnDefaultDeviceChanged fires if the new device becomes default.
        }

        public void OnDeviceRemoved(string deviceId)
        {
            if (string.Equals(deviceId, _owner._currentDeviceId, StringComparison.OrdinalIgnoreCase))
            {
                _owner._logger.LogInformation(
                    "Active render device '{DeviceId}' was removed; triggering loopback re-init",
                    deviceId);
                _owner.ScheduleReinitialize("device_removed");
            }
        }

        public void OnDefaultDeviceChanged(DataFlow flow, Role role, string defaultDeviceId)
        {
            if (flow == DataFlow.Render &&
                (role == Role.Multimedia || role == Role.Console) &&
                !string.Equals(defaultDeviceId, _owner._currentDeviceId, StringComparison.OrdinalIgnoreCase))
            {
                _owner._logger.LogInformation(
                    "Default render device changed (role={Role}) to '{DeviceId}'; triggering loopback re-init",
                    role,
                    defaultDeviceId);
                _owner.ScheduleReinitialize("default_device_changed");
            }
        }

        public void OnPropertyValueChanged(string pwstrDeviceId, PropertyKey key)
        {
            // No-op
        }
    }
}
