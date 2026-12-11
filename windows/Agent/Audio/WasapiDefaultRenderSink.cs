using Microsoft.Extensions.Logging;
using NAudio.CoreAudioApi;
using NAudio.Wave;

namespace PhonePeriph.Agent.Audio;

/// <summary>
/// Plays 48 kHz stereo PCM16 audio through NAudio <see cref="WasapiOut"/> on the Windows default
/// render endpoint in shared mode so Windows mixes it with other system audio.
/// </summary>
public sealed class WasapiDefaultRenderSink : IPhoneAudioRenderSink, IDisposable
{
    private readonly ILogger<WasapiDefaultRenderSink> _logger;
    private readonly object _gate = new();

    private MMDeviceEnumerator? _enumerator;
    private MMDevice? _device;
    private WasapiOut? _wasapiOut;
    private BufferedWaveProvider? _buffer;
    private string? _currentDeviceName;
    private bool _disposed;

    public WasapiDefaultRenderSink(ILogger<WasapiDefaultRenderSink> logger)
    {
        _logger = logger;
    }

    public string? CurrentDeviceName => _currentDeviceName;

    public async Task OpenAsync(int sampleRate, int channels, CancellationToken ct = default)
    {
        ObjectDisposedException.ThrowIf(_disposed, this);
        await CloseAsync(ct).ConfigureAwait(false);

        var enumerator = new MMDeviceEnumerator();
        MMDevice device;
        try
        {
            device = enumerator.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);
        }
        catch
        {
            enumerator.Dispose();
            throw;
        }

        var waveFormat = new WaveFormat(sampleRate, 16, channels);
        var bufferedProvider = new BufferedWaveProvider(waveFormat)
        {
            BufferDuration = TimeSpan.FromMilliseconds(300),
            DiscardOnBufferOverflow = true,
            ReadFully = true
        };

        var wasapiOut = new WasapiOut(device, AudioClientShareMode.Shared, useEventSync: true, latency: 40);
        try
        {
            wasapiOut.Init(bufferedProvider);
            wasapiOut.Play();
        }
        catch
        {
            wasapiOut.Dispose();
            device.Dispose();
            enumerator.Dispose();
            throw;
        }

        lock (_gate)
        {
            _enumerator = enumerator;
            _device = device;
            _buffer = bufferedProvider;
            _wasapiOut = wasapiOut;
            _currentDeviceName = device.FriendlyName;
        }

        _logger.LogInformation(
            "WasapiDefaultRenderSink opened (shared): device='{DeviceName}' input={SampleRate}Hz/{Channels}ch PCM16 mixFormat={MixFormat}",
            device.FriendlyName,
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
        MMDeviceEnumerator? enumerator;
        BufferedWaveProvider? buffer;

        lock (_gate)
        {
            wasapiOut = _wasapiOut;
            device = _device;
            enumerator = _enumerator;
            buffer = _buffer;
            _wasapiOut = null;
            _device = null;
            _enumerator = null;
            _buffer = null;
            _currentDeviceName = null;
        }

        if (wasapiOut is not null)
        {
            try { wasapiOut.Stop(); } catch { /* ignore */ }
            wasapiOut.Dispose();
        }
        buffer?.ClearBuffer();
        device?.Dispose();
        enumerator?.Dispose();
        return Task.CompletedTask;
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        CloseAsync().GetAwaiter().GetResult();
    }
}
