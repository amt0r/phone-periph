using System.Diagnostics;
using PhonePeriph.Agent.Session;

namespace PhonePeriph.Agent.Input;

public readonly record struct OneWayDelaySnapshot(
    int Count,
    double? AvgMs,
    double? P95Ms,
    double? LastMs,
    double? RttHalfMs);

/// <summary>
/// Estimates one-way frame latency using the Ping/Pong clock offset (<c>RTT / 2</c> midpoint)
/// against each incoming frame's sender monotonic timestamp.
/// </summary>
public sealed class OneWayDelayTracker
{
    private readonly object _gate = new();
    private readonly List<double> _samplesMs = new();
    private double? _lastMs;

    public static double CurrentPcMonotonicUs() =>
        (double)Stopwatch.GetTimestamp() * 1_000_000.0 / Stopwatch.Frequency;

    public void Record(ulong senderTimestampUs, double pcNowUs, RttStats rttStats)
    {
        if (senderTimestampUs == 0 || rttStats.ClockOffsetUs is not double offsetUs)
        {
            return;
        }

        double oneWayMs = (pcNowUs - ((double)senderTimestampUs + offsetUs)) / 1000.0;
        lock (_gate)
        {
            _samplesMs.Add(oneWayMs);
            _lastMs = oneWayMs;
        }
    }

    public OneWayDelaySnapshot DrainSnapshot(RttStats rttStats)
    {
        double? rttHalfMs = (rttStats.EwmaMs ?? rttStats.LastMs) / 2.0;

        lock (_gate)
        {
            if (_samplesMs.Count == 0)
            {
                return new OneWayDelaySnapshot(0, null, null, _lastMs, rttHalfMs);
            }

            int count = _samplesMs.Count;
            double sum = 0.0;
            for (int i = 0; i < count; i++)
            {
                sum += _samplesMs[i];
            }
            _samplesMs.Sort();
            int p95Idx = Math.Clamp((int)Math.Ceiling(0.95 * count) - 1, 0, count - 1);
            double avg = sum / count;
            double p95 = _samplesMs[p95Idx];
            double? last = _lastMs;
            _samplesMs.Clear();
            return new OneWayDelaySnapshot(count, avg, p95, last, rttHalfMs);
        }
    }

    public void Reset()
    {
        lock (_gate)
        {
            _samplesMs.Clear();
            _lastMs = null;
        }
    }
}
