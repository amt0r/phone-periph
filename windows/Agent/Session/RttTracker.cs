namespace PhonePeriph.Agent.Session;

public sealed record RttStats(
    double? LastMs = null,
    double? EwmaMs = null,
    double? P50Ms = null,
    double? P95Ms = null,
    double? AvgMs = null,
    int SampleCount60s = 0,
    double? ClockOffsetUs = null);

/// <summary>
/// Tracks round-trip time samples over a sliding 60-second window plus session-wide average.
/// </summary>
public sealed class RttTracker
{
    private readonly long _windowMs;
    private readonly double _ewmaAlpha;
    private readonly Func<long> _nowMs;
    private readonly object _gate = new();
    private readonly Queue<(long TimestampMs, double RttMs)> _window = new();
    private double? _ewma;
    private double? _clockOffsetUs;
    private double _totalSum;
    private long _totalCount;

    public RttTracker(long windowMs = 60_000, double ewmaAlpha = 0.2, Func<long>? nowMs = null)
    {
        _windowMs = windowMs;
        _ewmaAlpha = ewmaAlpha;
        _nowMs = nowMs ?? (() => Environment.TickCount64);
    }

    public RttStats RecordSample(double rttMs, double? clockOffsetSampleUs = null)
    {
        lock (_gate)
        {
            long now = _nowMs();
            double clamped = Math.Max(0.0, rttMs);
            _window.Enqueue((now, clamped));
            long cutoff = now - _windowMs;
            while (_window.Count > 0 && _window.Peek().TimestampMs < cutoff)
            {
                _window.Dequeue();
            }

            _ewma = _ewma.HasValue
                ? _ewmaAlpha * clamped + (1.0 - _ewmaAlpha) * _ewma.Value
                : clamped;
            if (clockOffsetSampleUs is double offsetSample)
            {
                if (_clockOffsetUs is null || Math.Abs(offsetSample - _clockOffsetUs.Value) > 500_000.0)
                {
                    _clockOffsetUs = offsetSample;
                }
                else
                {
                    _clockOffsetUs = _ewmaAlpha * offsetSample + (1.0 - _ewmaAlpha) * _clockOffsetUs.Value;
                }
            }
            _totalSum += clamped;
            _totalCount++;

            var sorted = _window.Select(x => x.RttMs).OrderBy(x => x).ToArray();
            return new RttStats(
                LastMs: clamped,
                EwmaMs: _ewma,
                P50Ms: Percentile(sorted, 0.50),
                P95Ms: Percentile(sorted, 0.95),
                AvgMs: _totalCount > 0 ? _totalSum / _totalCount : null,
                SampleCount60s: sorted.Length,
                ClockOffsetUs: _clockOffsetUs);
        }
    }

    private static double? Percentile(double[] sorted, double p)
    {
        if (sorted.Length == 0) return null;
        int index = Math.Clamp((int)Math.Ceiling(p * sorted.Length) - 1, 0, sorted.Length - 1);
        return sorted[index];
    }
}
