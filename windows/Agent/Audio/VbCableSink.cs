using Microsoft.Extensions.Logging;
using NAudio.CoreAudioApi;
using NAudio.Wave;
using PhonePeriph.Agent.Config;

namespace PhonePeriph.Agent.Audio;

/// <summary>
/// Virtual microphone sink backed by VB-Cable ('CABLE Input' render endpoint) via NAudio WASAPI shared mode
/// with automatic format conversion and a <see cref="BufferedWaveProvider"/>.
/// </summary>
public sealed class VbCableSink : IVirtualMicSink
{
    private readonly AgentConfigStore _configStore;
    private readonly ILogger<VbCableSink> _logger;
    private readonly object _gate = new();

    private MMDevice? _device;
    private WasapiOut? _wasapiOut;
    private BufferedWaveProvider? _buffer;
    private string _configuredName = "CABLE Input";
    private int _wasapiLatencyMs = 40;

    public int WasapiLatencyMs
    {
        get => Volatile.Read(ref _wasapiLatencyMs);
        set => Volatile.Write(ref _wasapiLatencyMs, Math.Clamp(value, 20, 60));
    }

    public VbCableSink(AgentConfigStore configStore, ILogger<VbCableSink> logger)
    {
        _configStore = configStore;
        _logger = logger;
    }

    public string Id => "vb-cable";

    public bool IsAvailable()
    {
        string targetName = GetTargetDeviceName();
        return FindRenderDevice(targetName) is not null;
    }

    public async Task OpenAsync(int sampleRate, int channels, CancellationToken ct = default)
    {
        await CloseAsync(ct).ConfigureAwait(false);

        var config = await _configStore.LoadOrCreateAsync(ct).ConfigureAwait(false);
        string targetName = string.IsNullOrWhiteSpace(config.VirtualMicDeviceName)
            ? "CABLE Input"
            : config.VirtualMicDeviceName.Trim();
        _configuredName = targetName;

        MMDevice device = FindRenderDevice(targetName)
            ?? throw new InvalidOperationException(
                $"No active WASAPI render device matching '{targetName}' was found.");

        var waveFormat = new WaveFormat(sampleRate, 16, channels);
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
            wasapiOut.Init(bufferedProvider);
            wasapiOut.Play();
        }
        catch
        {
            wasapiOut.Dispose();
            device.Dispose();
            throw;
        }

        lock (_gate)
        {
            _device = device;
            _buffer = bufferedProvider;
            _wasapiOut = wasapiOut;
        }

        _logger.LogInformation(
            "VbCableSink opened: device='{DeviceName}' filter='{Filter}' input={SampleRate}Hz/{Channels}ch PCM16 mixFormat={MixFormat}",
            device.FriendlyName,
            targetName,
            sampleRate,
            channels,
            device.AudioClient.MixFormat);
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

    public Task CloseAsync(CancellationToken ct = default)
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
        }

        if (wasapiOut is not null)
        {
            try { wasapiOut.Stop(); } catch { /* ignore */ }
            wasapiOut.Dispose();
            _logger.LogInformation("VbCableSink closed (filter='{Filter}')", _configuredName);
        }

        buffer?.ClearBuffer();
        device?.Dispose();
        return Task.CompletedTask;
    }

    private string GetTargetDeviceName()
    {
        try
        {
            var config = _configStore.LoadOrCreateAsync().GetAwaiter().GetResult();
            return string.IsNullOrWhiteSpace(config.VirtualMicDeviceName)
                ? "CABLE Input"
                : config.VirtualMicDeviceName.Trim();
        }
        catch
        {
            return _configuredName;
        }
    }

    private static MMDevice? FindRenderDevice(string nameSubstring)
    {
        using var enumerator = new MMDeviceEnumerator();
        var devices = enumerator.EnumerateAudioEndPoints(DataFlow.Render, DeviceState.Active);
        MMDevice? matched = null;
        foreach (var dev in devices)
        {
            if (matched is null &&
                dev.FriendlyName.Contains(nameSubstring, StringComparison.OrdinalIgnoreCase))
            {
                matched = dev;
            }
            else
            {
                dev.Dispose();
            }
        }
        return matched;
    }
}
