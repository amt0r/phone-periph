using System.Buffers.Binary;

namespace PhonePeriph.Agent.Audio;

public static class AudioLevelMeter
{
    public const double MinDbfs = -96.0;

    /// <summary>
    /// Computes normalized RMS [0..1] and dBFS [-96..0] for little-endian PCM16 samples.
    /// </summary>
    public static (double RmsLinear, double Dbfs) ComputeRmsDbfs(ReadOnlySpan<byte> pcm16Le)
    {
        int sampleCount = pcm16Le.Length / 2;
        if (sampleCount == 0)
        {
            return (0.0, MinDbfs);
        }

        double sumSq = 0.0;
        for (int i = 0; i < sampleCount * 2; i += 2)
        {
            short sample = BinaryPrimitives.ReadInt16LittleEndian(pcm16Le.Slice(i, 2));
            double norm = sample / 32768.0;
            sumSq += norm * norm;
        }

        double rms = Math.Sqrt(sumSq / sampleCount);
        if (rms <= 1e-6)
        {
            return (0.0, MinDbfs);
        }

        double dbfs = Math.Max(MinDbfs, 20.0 * Math.Log10(rms));
        return (rms, dbfs);
    }

    public static string FormatBar(double dbfs, int width = 10)
    {
        double clamped = Math.Clamp(dbfs, -60.0, 0.0);
        int filled = (int)Math.Round(((clamped + 60.0) / 60.0) * width);
        filled = Math.Clamp(filled, 0, width);
        return $"[{new string('#', filled)}{new string('.', width - filled)}]";
    }
}
