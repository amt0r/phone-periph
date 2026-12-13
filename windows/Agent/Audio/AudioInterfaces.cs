namespace PhonePeriph.Agent.Audio;

/// <summary>
/// Audio capture backend seam (Windows loopback capture in Stage 3).
/// </summary>
public interface IAudioCaptureBackend
{
    string Id { get; }
    bool IsAvailable();
    IAsyncEnumerable<ReadOnlyMemory<byte>> StartCaptureAsync(int sampleRate, int channels, CancellationToken ct = default);
    Task StopCaptureAsync(CancellationToken ct = default);
}

/// <summary>
/// Virtual microphone sink seam (VB-Cable playback in Stage 2B/audio).
/// </summary>
public interface IVirtualMicSink
{
    string Id { get; }
    bool IsAvailable();
    Task OpenAsync(int sampleRate, int channels, CancellationToken ct = default);
    Task WriteAsync(ReadOnlyMemory<byte> pcm16, CancellationToken ct = default);
    Task CloseAsync(CancellationToken ct = default);
}

/// <summary>
/// Loopback audio capture source (WASAPI default render endpoint in Stage 5;
/// Stage 6 adds a second implementation).
/// Delivers exact 20 ms PCM16 LE frames at the requested sample rate and channel count.
/// </summary>
public interface ILoopbackSource
{
    string Id { get; }
    string? CurrentDeviceName { get; }
    bool IsCapturing { get; }

    event Action<ReadOnlyMemory<byte>>? FrameAvailable;

    Task StartAsync(int sampleRate, int channels, CancellationToken ct = default);
    Task StartAsync(int sampleRate, int channels, int frameDurationMs, CancellationToken ct = default) =>
        StartAsync(sampleRate, channels, ct);
    Task StopAsync(CancellationToken ct = default);
}

/// <summary>
/// Shared-mode render sink on the default Windows playback device (used by PhoneAudioFeature).
/// </summary>
public interface IPhoneAudioRenderSink
{
    string? CurrentDeviceName { get; }
    Task OpenAsync(int sampleRate, int channels, CancellationToken ct = default);
    Task WriteAsync(ReadOnlyMemory<byte> pcm16, CancellationToken ct = default);
    Task CloseAsync(CancellationToken ct = default);
}

/// <summary>
/// Audio codec seam (MVP uses PCM16 LE).
/// </summary>
public interface IAudioCodec
{
    string Id { get; }
    byte[] Encode(ReadOnlySpan<short> pcm16);
    short[] Decode(ReadOnlySpan<byte> payload);
}
