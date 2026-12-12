using System.Buffers.Binary;

namespace PhonePeriph.Agent.Audio;

public sealed class Pcm16AudioCodec : IAudioCodec
{
    public const string CodecId = "pcm16";
    public string Id => CodecId;

    public byte[] Encode(ReadOnlySpan<short> pcm16)
    {
        byte[] bytes = new byte[pcm16.Length * 2];
        Pcm16ToBytes(pcm16, bytes);
        return bytes;
    }

    public short[] Decode(ReadOnlySpan<byte> payload)
    {
        if ((payload.Length & 1) != 0)
        {
            throw new ArgumentException($"PCM16 byte length must be even, got {payload.Length}", nameof(payload));
        }
        var shorts = new short[payload.Length / 2];
        BytesToPcm16(payload, shorts);
        return shorts;
    }

    public static void BytesToPcm16(ReadOnlySpan<byte> pcm16Le, Span<short> dest)
    {
        int samples = pcm16Le.Length / 2;
        for (int i = 0; i < samples; i++)
        {
            dest[i] = BinaryPrimitives.ReadInt16LittleEndian(pcm16Le.Slice(i * 2, 2));
        }
    }

    public static void Pcm16ToBytes(ReadOnlySpan<short> pcm16, Span<byte> dest)
    {
        for (int i = 0; i < pcm16.Length; i++)
        {
            BinaryPrimitives.WriteInt16LittleEndian(dest.Slice(i * 2, 2), pcm16[i]);
        }
    }
}
