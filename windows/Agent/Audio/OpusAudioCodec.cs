using Concentus;
using Concentus.Enums;
using PhonePeriph.Protocol;

namespace PhonePeriph.Agent.Audio;

/// <summary>
/// RFC 6716 Opus codec powered by Concentus (pure C#, 10/20/40 ms frames at 48 kHz).
/// </summary>
public sealed class OpusAudioCodec : IAudioCodec, IDisposable
{
    public const string CodecId = "opus";
    public const int MaxOpusPacketBytes = 1275;
    private const int MaxDecodeSamplesPerChannel = 2880; // 60 ms at 48 kHz

    private readonly object _encodeGate = new();
    private readonly object _decodeGate = new();
    private readonly IOpusEncoder _encoder;
    private readonly IOpusDecoder _decoder;
    private readonly int _frameSizePerChannel;
    private readonly short[] _encodeShorts;
    private readonly byte[] _encodeBytes;
    private readonly short[] _decodeShorts;

    public int SampleRate { get; }
    public int Channels { get; }
    public int Bitrate { get; private set; }
    public int FrameDurationMs { get; }
    public int PcmFrameBytes => _frameSizePerChannel * Channels * 2;
    public string Id => CodecId;

    public OpusAudioCodec(
        int sampleRate = 48000,
        int channels = 2,
        int bitrate = 96000,
        OpusApplication application = OpusApplication.OPUS_APPLICATION_AUDIO,
        int complexity = 5,
        int frameDurationMs = ProtocolConstants.AudioFrameDurationMs,
        bool useInbandFec = true)
    {
        if (sampleRate != 48000)
        {
            throw new ArgumentOutOfRangeException(nameof(sampleRate), "OpusAudioCodec expects 48000 Hz");
        }
        if (channels is not (1 or 2))
        {
            throw new ArgumentOutOfRangeException(nameof(channels), "channels must be 1 or 2");
        }
        if (frameDurationMs is not (10 or 20 or 40))
        {
            throw new ArgumentOutOfRangeException(nameof(frameDurationMs), "frameDurationMs must be 10, 20, or 40");
        }

        SampleRate = sampleRate;
        Channels = channels;
        Bitrate = bitrate;
        FrameDurationMs = frameDurationMs;
        _frameSizePerChannel = (sampleRate * frameDurationMs) / 1000;

        _encoder = OpusCodecFactory.CreateEncoder(sampleRate, channels, application);
        _encoder.Bitrate = bitrate;
        _encoder.Complexity = Math.Clamp(complexity, 0, 10);
        _encoder.UseInbandFEC = useInbandFec;
        _encoder.PacketLossPercent = useInbandFec ? 2 : 0;

        _decoder = OpusCodecFactory.CreateDecoder(sampleRate, channels);

        _encodeShorts = new short[_frameSizePerChannel * channels];
        _encodeBytes = new byte[MaxOpusPacketBytes];
        _decodeShorts = new short[MaxDecodeSamplesPerChannel * channels];
    }

    public static OpusAudioCodec CreateForMic(
        int frameDurationMs = ProtocolConstants.AudioFrameDurationMs,
        int bitrate = 32000,
        int complexity = 5,
        bool useInbandFec = true) =>
        new(48000, 1, bitrate, OpusApplication.OPUS_APPLICATION_VOIP, complexity, frameDurationMs, useInbandFec);

    public static OpusAudioCodec CreateForStereoAudio(
        int frameDurationMs = ProtocolConstants.AudioFrameDurationMs,
        int bitrate = 96000,
        int complexity = 5,
        bool useInbandFec = true) =>
        new(48000, 2, bitrate, OpusApplication.OPUS_APPLICATION_AUDIO, complexity, frameDurationMs, useInbandFec);

    public void UpdateEncoderConfig(int bitrate, int complexity, bool useInbandFec)
    {
        lock (_encodeGate)
        {
            Bitrate = bitrate;
            _encoder.Bitrate = bitrate;
            _encoder.Complexity = Math.Clamp(complexity, 0, 10);
            _encoder.UseInbandFEC = useInbandFec;
            _encoder.PacketLossPercent = useInbandFec ? 2 : 0;
        }
    }

    public byte[] Encode(ReadOnlySpan<short> pcm16)
    {
        int expectedSamples = _frameSizePerChannel * Channels;
        if (pcm16.Length != expectedSamples)
        {
            throw new ArgumentException($"Expected {expectedSamples} PCM16 samples, got {pcm16.Length}", nameof(pcm16));
        }

        lock (_encodeGate)
        {
            pcm16.CopyTo(_encodeShorts);
            int encodedLen = _encoder.Encode(_encodeShorts, _frameSizePerChannel, _encodeBytes, _encodeBytes.Length);
            return _encodeBytes.AsSpan(0, encodedLen).ToArray();
        }
    }

    public byte[] EncodePcmBytes(ReadOnlySpan<byte> pcm16Le)
    {
        int expectedBytes = PcmFrameBytes;
        if (pcm16Le.Length != expectedBytes)
        {
            throw new ArgumentException($"Expected {expectedBytes} PCM16 bytes, got {pcm16Le.Length}", nameof(pcm16Le));
        }

        lock (_encodeGate)
        {
            Pcm16AudioCodec.BytesToPcm16(pcm16Le, _encodeShorts);
            int encodedLen = _encoder.Encode(_encodeShorts, _frameSizePerChannel, _encodeBytes, _encodeBytes.Length);
            return _encodeBytes.AsSpan(0, encodedLen).ToArray();
        }
    }

    public short[] Decode(ReadOnlySpan<byte> payload)
    {
        lock (_decodeGate)
        {
            int decodedPerChannel = _decoder.Decode(payload, _decodeShorts, MaxDecodeSamplesPerChannel, false);
            int totalSamples = decodedPerChannel * Channels;
            return _decodeShorts.AsSpan(0, totalSamples).ToArray();
        }
    }

    public byte[] DecodeToPcmBytes(ReadOnlySpan<byte> opusPayload)
    {
        lock (_decodeGate)
        {
            int decodedPerChannel = _decoder.Decode(opusPayload, _decodeShorts, MaxDecodeSamplesPerChannel, false);
            int totalSamples = decodedPerChannel * Channels;
            byte[] pcmBytes = new byte[totalSamples * 2];
            Pcm16AudioCodec.Pcm16ToBytes(_decodeShorts.AsSpan(0, totalSamples), pcmBytes);
            return pcmBytes;
        }
    }

    public byte[] DecodePlcToPcmBytes()
    {
        lock (_decodeGate)
        {
            int decodedPerChannel = _decoder.Decode(ReadOnlySpan<byte>.Empty, _decodeShorts, _frameSizePerChannel, false);
            int totalSamples = decodedPerChannel * Channels;
            byte[] pcmBytes = new byte[totalSamples * 2];
            Pcm16AudioCodec.Pcm16ToBytes(_decodeShorts.AsSpan(0, totalSamples), pcmBytes);
            return pcmBytes;
        }
    }

    public void Reset()
    {
        lock (_encodeGate) _encoder.ResetState();
        lock (_decodeGate) _decoder.ResetState();
    }

    public void Dispose()
    {
        _encoder.Dispose();
        _decoder.Dispose();
    }
}
