namespace PhonePeriph.Agent.Audio;

public readonly record struct JitterBufferStats(
    int DepthFrames,
    int DepthMs,
    long FramesReceived,
    long FramesPlayed,
    long Underruns,
    long Overruns,
    long DroppedFrames);

/// <summary>
/// Thread-safe FIFO jitter buffer for fixed-duration PCM16 frames (20 ms default).
/// Primes to <see cref="TargetFrames"/> (60 ms) before draining, writes silence on underrun,
/// and drops the oldest frame on overflow above <see cref="MaxFrames"/> (200 ms).
/// </summary>
public sealed class AudioJitterBuffer
{
    private readonly object _gate = new();
    private readonly Queue<byte[]> _queue = new();
    private bool _priming;

    private long _framesReceived;
    private long _framesPlayed;
    private long _underruns;
    private long _overruns;
    private long _droppedFrames;

    public AudioJitterBuffer(
        int frameBytes = 1920,
        int frameDurationMs = 20,
        int targetMs = 60,
        int maxMs = 200)
    {
        if (frameBytes <= 0) throw new ArgumentOutOfRangeException(nameof(frameBytes));
        if (frameDurationMs <= 0) throw new ArgumentOutOfRangeException(nameof(frameDurationMs));
        if (targetMs < 0) throw new ArgumentOutOfRangeException(nameof(targetMs));
        if (maxMs < frameDurationMs) throw new ArgumentOutOfRangeException(nameof(maxMs));

        FrameBytes = frameBytes;
        FrameDurationMs = frameDurationMs;
        TargetFrames = ComputeTargetFrames(targetMs, frameDurationMs);
        MaxFrames = ComputeMaxFrames(maxMs, frameDurationMs, TargetFrames);
        _priming = TargetFrames > 0;
    }

    public int FrameBytes { get; }
    public int FrameDurationMs { get; }
    public int TargetFrames { get; private set; }
    public int MaxFrames { get; private set; }

    public void Reconfigure(int targetMs, int maxMs)
    {
        if (targetMs < 0) throw new ArgumentOutOfRangeException(nameof(targetMs));
        if (maxMs < FrameDurationMs) throw new ArgumentOutOfRangeException(nameof(maxMs));

        int nextTarget = ComputeTargetFrames(targetMs, FrameDurationMs);
        int nextMax = ComputeMaxFrames(maxMs, FrameDurationMs, nextTarget);

        lock (_gate)
        {
            TargetFrames = nextTarget;
            MaxFrames = nextMax;
            while (_queue.Count > MaxFrames)
            {
                _queue.Dequeue();
                _overruns++;
                _droppedFrames++;
            }
            if (TargetFrames == 0)
            {
                _priming = false;
            }
        }
    }

    private static int ComputeTargetFrames(int targetMs, int frameDurationMs) =>
        targetMs <= 0 ? 0 : Math.Max(1, targetMs / frameDurationMs);

    private static int ComputeMaxFrames(int maxMs, int frameDurationMs, int targetFrames) =>
        Math.Max(Math.Max(1, targetFrames), maxMs / frameDurationMs);

    /// <summary>
    /// Enqueues a single audio frame (or an empty/gap frame which becomes silence).
    /// Drops the oldest frame if the buffer is already at <see cref="MaxFrames"/>.
    /// </summary>
    public void Enqueue(ReadOnlySpan<byte> frame)
    {
        var copy = new byte[FrameBytes];
        if (!frame.IsEmpty)
        {
            int toCopy = Math.Min(frame.Length, FrameBytes);
            frame[..toCopy].CopyTo(copy);
        }

        lock (_gate)
        {
            while (_queue.Count >= MaxFrames)
            {
                _queue.Dequeue();
                _overruns++;
                _droppedFrames++;
            }

            _queue.Enqueue(copy);
            _framesReceived++;
        }
    }

    /// <summary>
    /// Dequeues the next audio frame into <paramref name="destination"/>, or writes silence if
    /// the buffer is priming or empty (underrun). Returns true if real audio was written.
    /// </summary>
    public bool Dequeue(Span<byte> destination)
    {
        if (destination.Length < FrameBytes)
        {
            throw new ArgumentException($"Destination must be at least {FrameBytes} bytes.", nameof(destination));
        }

        lock (_gate)
        {
            if (_queue.Count == 0)
            {
                _underruns++;
                _priming = TargetFrames > 0;
                destination[..FrameBytes].Clear();
                return false;
            }

            if (_priming)
            {
                if (_queue.Count < TargetFrames)
                {
                    destination[..FrameBytes].Clear();
                    return false;
                }
                _priming = false;
            }

            byte[] frame = _queue.Dequeue();
            frame.AsSpan(0, FrameBytes).CopyTo(destination);
            _framesPlayed++;
            return true;
        }
    }

    public void Reset()
    {
        lock (_gate)
        {
            _queue.Clear();
            _priming = TargetFrames > 0;
        }
    }

    public JitterBufferStats GetStats()
    {
        lock (_gate)
        {
            int depth = _queue.Count;
            return new JitterBufferStats(
                DepthFrames: depth,
                DepthMs: depth * FrameDurationMs,
                FramesReceived: _framesReceived,
                FramesPlayed: _framesPlayed,
                Underruns: _underruns,
                Overruns: _overruns,
                DroppedFrames: _droppedFrames);
        }
    }
}
