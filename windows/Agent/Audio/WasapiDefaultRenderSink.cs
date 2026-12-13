using Microsoft.Extensions.Logging;
using NAudio.CoreAudioApi;
using NAudio.CoreAudioApi.Interfaces;
using NAudio.Wave;

namespace PhonePeriph.Agent.Audio;

/// <summary>
/// Plays 48 kHz stereo PCM16 audio through NAudio <see cref="WasapiOut"/> on the Windows default
/// render endpoint in shared mode so Windows mixes it with other system audio, and automatically
/// re-initializes onto the new default endpoint when headphones/speakers are plugged or unplugged.
/// </summary>
public sealed class WasapiDefaultRenderSink : IPhoneAudioRenderSink, IDisposable
{
    private readonly ILogger<WasapiDefaultRenderSink> _logger;
    private readonly SemaphoreSlim _lifecycleGate = new(1, 1);
    private readonly object _gate = new();

    private MMDeviceEnumerator? _enumerator;
    private NotificationClient? _notificationClient;
    private MMDevice? _device;
    private WasapiOut? _wasapiOut;
    private BufferedWaveProvider? _buffer;
    private string? _currentDeviceId;
    private string? _currentDeviceName;
    private int _sampleRate = 48000;
    private int _channels = 2;
    private volatile bool _isOpen;
    private bool _disposed;
    private int _wasapiLatencyMs = 40;

    public int WasapiLatencyMs
    {
        get => Volatile.Read(ref _wasapiLatencyMs);
        set => Volatile.Write(ref _wasapiLatencyMs, Math.Clamp(value, 20, 60));
    }

    public WasapiDefaultRenderSink(ILogger<WasapiDefaultRenderSink> logger)
    {
        _logger = logger;
    }

    public string? CurrentDeviceName => _currentDeviceName;

    public async Task OpenAsync(int sampleRate, int channels, CancellationToken ct = default)
    {
        ObjectDisposedException.ThrowIf(_disposed, this);

        await _lifecycleGate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            _sampleRate = sampleRate;
            _channels = channels;
            EnsureNotificationRegistered();
            _isOpen = true;
            OpenDefaultDeviceInternal("open");
        }
        finally
        {
            _lifecycleGate.Release();
        }
    }

    public Task WriteAsync(ReadOnlyMemory<byte> pcm16, CancellationToken ct = default)
    {
        BufferedWaveProvider? buffer;
        lock (_gate)
        {
            buffer = _buffer;
        }

        if (buffer is null || pcm16.IsEmpty)
        {
            return Task.CompletedTask;
        }

        byte[] samples = pcm16.ToArray();
        buffer.AddSamples(samples, 0, samples.Length);
        return Task.CompletedTask;
    }

    public async Task CloseAsync(CancellationToken ct = default)
    {
        await _lifecycleGate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            _isOpen = false;
            CloseOutputInternal();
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
        _isOpen = false;
        CloseOutputInternal();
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
            try { _enumerator.UnregisterEndpointNotificationCallback(_notificationClient); }
            catch (Exception ex) { _logger.LogDebug(ex, "UnregisterEndpointNotificationCallback failed"); }
        }
        _notificationClient = null;
        _enumerator?.Dispose();
        _enumerator = null;
    }

    private void OpenDefaultDeviceInternal(string reason)
    {
        CloseOutputInternal();

        MMDeviceEnumerator? enumerator = _enumerator;
        if (enumerator is null) return;

        MMDevice device;
        try
        {
            device = enumerator.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "No default render endpoint available for PhoneAudio ({Reason})", reason);
            _currentDeviceId = null;
            _currentDeviceName = null;
            return;
        }

        var waveFormat = new WaveFormat(_sampleRate, 16, _channels);
        var bufferedProvider = new BufferedWaveProvider(waveFormat)
        {
            BufferDuration = TimeSpan.FromMilliseconds(300),
            DiscardOnBufferOverflow = true,
            ReadFully = true
        };

        int latencyMs = WasapiLatencyMs;
        var wasapiOut = new WasapiOut(device, AudioClientShareMode.Shared, useEventSync: true, latency: latencyMs);
        try
        {
            wasapiOut.PlaybackStopped += OnPlaybackStopped;
            wasapiOut.Init(bufferedProvider);
            wasapiOut.Play();
        }
        catch
        {
            wasapiOut.PlaybackStopped -= OnPlaybackStopped;
            wasapiOut.Dispose();
            device.Dispose();
            throw;
        }

        lock (_gate)
        {
            _device = device;
            _buffer = bufferedProvider;
            _wasapiOut = wasapiOut;
            _currentDeviceId = device.ID;
            _currentDeviceName = device.FriendlyName;
        }

        _logger.LogInformation(
            "WasapiDefaultRenderSink opened ({Reason}): device='{DeviceName}' id='{DeviceId}' input={SampleRate}Hz/{Channels}ch PCM16 mixFormat={MixFormat}",
            reason,
            device.FriendlyName,
            device.ID,
            _sampleRate,
            _channels,
            device.AudioClient.MixFormat);
    }

    private void CloseOutputInternal()
    {
        WasapiOut? wasapiOut;
        MMDevice? device;
        BufferedWaveProvider? buffer;

        lock (_gate)
        {
            wasapiOut = _wasapiOut;
            device = _device;
            buffer = _buffer;
            _wasapiOut = null;
            _device = null;
            _buffer = null;
            _currentDeviceId = null;
            _currentDeviceName = null;
        }

        if (wasapiOut is not null)
        {
            wasapiOut.PlaybackStopped -= OnPlaybackStopped;
            try { wasapiOut.Stop(); } catch { /* ignore */ }
            wasapiOut.Dispose();
        }
        buffer?.ClearBuffer();
        device?.Dispose();
    }

    private void OnPlaybackStopped(object? sender, StoppedEventArgs e)
    {
        if (_isOpen && !_disposed && e.Exception is not null)
        {
            _logger.LogWarning(e.Exception, "WasapiDefaultRenderSink playback stopped with error; scheduling re-init");
            ScheduleReinitialize("playback_stopped_error");
        }
    }

    private void ScheduleReinitialize(string reason)
    {
        if (!_isOpen || _disposed) return;

        _ = Task.Run(async () =>
        {
            try
            {
                await Task.Delay(80).ConfigureAwait(false);
                await _lifecycleGate.WaitAsync().ConfigureAwait(false);
                try
                {
                    if (!_isOpen || _disposed) return;
                    _logger.LogInformation("Re-initializing WasapiDefaultRenderSink (reason={Reason})", reason);
                    OpenDefaultDeviceInternal(reason);
                }
                finally
                {
                    _lifecycleGate.Release();
                }
            }
            catch (Exception ex)
            {
                _logger.LogError(ex, "Failed to re-initialize WasapiDefaultRenderSink ({Reason})", reason);
            }
        });
    }

    private sealed class NotificationClient : IMMNotificationClient
    {
        private readonly WasapiDefaultRenderSink _owner;

        public NotificationClient(WasapiDefaultRenderSink owner) => _owner = owner;

        public void OnDeviceStateChanged(string deviceId, DeviceState newState)
        {
            if (string.Equals(deviceId, _owner._currentDeviceId, StringComparison.OrdinalIgnoreCase) &&
                newState is DeviceState.Unplugged or DeviceState.Disabled or DeviceState.NotPresent)
            {
                _owner._logger.LogInformation(
                    "PhoneAudio render device '{DeviceId}' state changed to {State}; scheduling re-init",
                    deviceId,
                    newState);
                _owner.ScheduleReinitialize($"device_state_{newState}");
            }
        }

        public void OnDeviceAdded(string pwstrDeviceId) { }

        public void OnDeviceRemoved(string deviceId)
        {
            if (string.Equals(deviceId, _owner._currentDeviceId, StringComparison.OrdinalIgnoreCase))
            {
                _owner._logger.LogInformation("PhoneAudio render device '{DeviceId}' removed; scheduling re-init", deviceId);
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
                    "PhoneAudio default render device changed (role={Role}) to '{DeviceId}'; scheduling re-init",
                    role,
                    defaultDeviceId);
                _owner.ScheduleReinitialize("default_device_changed");
            }
        }

        public void OnPropertyValueChanged(string pwstrDeviceId, PropertyKey key) { }
    }
}
