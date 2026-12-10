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
/// Audio codec seam (MVP uses PCM16 LE).
/// </summary>
public interface IAudioCodec
{
    string Id { get; }
    byte[] Encode(ReadOnlySpan<short> pcm16);
    short[] Decode(ReadOnlySpan<byte> payload);
}
