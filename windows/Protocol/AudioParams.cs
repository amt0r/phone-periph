using System.Text.Json.Nodes;

namespace PhonePeriph.Protocol;

/// <summary>
/// Audio stream parameters declared in <see cref="ControlMessage.StartFeature.Params"/>.
/// </summary>
public sealed record AudioParams
{
    public const string CodecPcm16 = "pcm16";
    public const string CodecOpus = "opus";

    public int SampleRate { get; }
    public int Channels { get; }
    public string Codec { get; }

    public AudioParams(int sampleRate, int channels, string codec = CodecPcm16)
    {
        if (sampleRate <= 0) throw new ArgumentOutOfRangeException(nameof(sampleRate), "sampleRate must be positive");
        if (channels is not (1 or 2)) throw new ArgumentOutOfRangeException(nameof(channels), "channels must be 1 or 2");
        if (string.IsNullOrEmpty(codec)) throw new ArgumentException("codec must not be empty", nameof(codec));

        SampleRate = sampleRate;
        Channels = channels;
        Codec = codec;
    }

    /// <summary>
    /// Exact byte count for one PCM16 LE interleaved frame of <paramref name="durationMs"/> (20 ms default).
    /// </summary>
    public int FrameByteSize(int durationMs = ProtocolConstants.AudioFrameDurationMs)
    {
        if (durationMs <= 0) throw new ArgumentOutOfRangeException(nameof(durationMs));
        if (Codec != CodecPcm16)
        {
            throw new ProtocolException($"Unsupported audio codec '{Codec}' for PCM frame size calculation");
        }
        int samplesPerChannel = (SampleRate * durationMs) / 1000;
        return samplesPerChannel * Channels * 2;
    }

    public JsonObject ToJsonObject() => new()
    {
        ["sampleRate"] = SampleRate,
        ["channels"] = Channels,
        ["codec"] = Codec,
    };

    public static AudioParams FromJsonObject(JsonObject obj)
    {
        ArgumentNullException.ThrowIfNull(obj);
        if (obj["sampleRate"] is not JsonValue srVal || !srVal.TryGetValue<int>(out int sampleRate))
        {
            throw new ProtocolException("Audio params missing integer 'sampleRate'");
        }
        if (obj["channels"] is not JsonValue chVal || !chVal.TryGetValue<int>(out int channels))
        {
            throw new ProtocolException("Audio params missing integer 'channels'");
        }
        if (obj["codec"] is not JsonValue codecVal || !codecVal.TryGetValue<string>(out string? codec) || string.IsNullOrEmpty(codec))
        {
            throw new ProtocolException("Audio params missing string 'codec'");
        }
        if (sampleRate <= 0 || channels is not (1 or 2))
        {
            throw new ProtocolException($"Invalid audio params: sampleRate={sampleRate} channels={channels} codec={codec}");
        }
        return new AudioParams(sampleRate, channels, codec);
    }
}
