using System.Text;
using Xunit;

namespace PhonePeriph.Protocol.Tests;

public sealed class FrameCodecTests
{
    private sealed record ValidFrameVector(
        string Name,
        string Description,
        byte Channel,
        byte Kind,
        ushort Flags,
        string TimestampUs,
        string PayloadHex,
        string FrameHex);

    private sealed record OversizeHeaderVector(
        string Name,
        uint PayloadLength,
        string HeaderHex);

    private sealed record FrameVectorsFile(
        int MaxPayloadLength,
        List<ValidFrameVector> Valid,
        List<OversizeHeaderVector> OversizeHeaders);

    private readonly FrameVectorsFile _vectors = VectorLoader.LoadJson<FrameVectorsFile>("frame_vectors.json");

    [Fact]
    public void GoldenVectorsEncodeAndDecodeSingleShot()
    {
        Assert.Equal(ProtocolConstants.MaxPayloadLength, _vectors.MaxPayloadLength);
        foreach (var v in _vectors.Valid)
        {
            byte[] payload = VectorLoader.HexToBytes(v.PayloadHex);
            byte[] expectedFrameBytes = VectorLoader.HexToBytes(v.FrameHex);
            ulong timestampUs = ulong.Parse(v.TimestampUs);
            var frame = new Frame(v.Channel, v.Kind, v.Flags, timestampUs, payload);

            byte[] encoded = FrameCodec.Encode(frame);
            Assert.Equal(v.FrameHex, VectorLoader.ToHex(encoded));

            var decoder = FrameCodec.CreateDecoder();
            var decoded = decoder.Feed(expectedFrameBytes);
            Assert.Single(decoded);
            Assert.Equal(frame, decoded[0]);
            Assert.False(decoder.HasPendingBytes);
        }
    }

    [Fact]
    public void GoldenVectorsByteByByteFeeding()
    {
        foreach (var v in _vectors.Valid)
        {
            byte[] frameBytes = VectorLoader.HexToBytes(v.FrameHex);
            var decoder = FrameCodec.CreateDecoder();
            var emitted = new List<Frame>();

            for (int i = 0; i < frameBytes.Length; i++)
            {
                var outFrames = decoder.Feed(new[] { frameBytes[i] });
                emitted.AddRange(outFrames);
                if (i < frameBytes.Length - 1)
                {
                    Assert.True(decoder.HasPendingBytes);
                }
            }

            Assert.Single(emitted);
            Assert.Equal(v.Channel, emitted[0].Channel);
            Assert.Equal(v.Kind, emitted[0].Kind);
            Assert.Equal(v.Flags, emitted[0].Flags);
            Assert.Equal(ulong.Parse(v.TimestampUs), emitted[0].TimestampUs);
            Assert.Equal(VectorLoader.HexToBytes(v.PayloadHex), emitted[0].Payload);
            Assert.False(decoder.HasPendingBytes);
        }
    }

    [Fact]
    public void CoalescedFramesAcrossArbitraryChunkSizes()
    {
        var expected = _vectors.Valid.Select(v => new Frame(
            v.Channel,
            v.Kind,
            v.Flags,
            ulong.Parse(v.TimestampUs),
            VectorLoader.HexToBytes(v.PayloadHex))).ToList();

        byte[] stream = expected.SelectMany(FrameCodec.Encode).ToArray();

        foreach (int chunkSize in new[] { 1, 2, 3, 5, 7, 13, 16, 17, 64, stream.Length })
        {
            var decoder = FrameCodec.CreateDecoder();
            var actual = new List<Frame>();
            int pos = 0;
            while (pos < stream.Length)
            {
                int len = Math.Min(chunkSize, stream.Length - pos);
                actual.AddRange(decoder.Feed(stream, pos, len));
                pos += len;
            }
            Assert.Equal(expected, actual);
            Assert.False(decoder.HasPendingBytes);
        }
    }

    [Fact]
    public void TruncatedFramesHoldPartialStateWithoutThrowing()
    {
        var frame = new Frame(Channels.Control, timestampUs: 55, payload: Encoding.UTF8.GetBytes("""{"t":"Ping","id":7}"""));
        byte[] wire = FrameCodec.Encode(frame);

        var decoder1 = FrameCodec.CreateDecoder();
        Assert.Empty(decoder1.Feed(wire.AsSpan(0, 10)));
        Assert.True(decoder1.HasPendingBytes);
        Assert.Equal(10, decoder1.PendingByteCount);

        var decoder2 = FrameCodec.CreateDecoder();
        Assert.Empty(decoder2.Feed(wire.AsSpan(0, ProtocolConstants.HeaderSize + 3)));
        Assert.True(decoder2.HasPendingBytes);
        Assert.Equal(ProtocolConstants.HeaderSize + 3, decoder2.PendingByteCount);

        var rest = decoder2.Feed(wire.AsSpan(ProtocolConstants.HeaderSize + 3));
        Assert.Single(rest);
        Assert.Equal(frame, rest[0]);
        Assert.False(decoder2.HasPendingBytes);
    }

    [Fact]
    public void OversizeHeadersThrowProtocolExceptionImmediately()
    {
        foreach (var ov in _vectors.OversizeHeaders)
        {
            byte[] hdr = VectorLoader.HexToBytes(ov.HeaderHex);
            var decoder = FrameCodec.CreateDecoder();

            Assert.Throws<ProtocolException>(() =>
            {
                foreach (byte b in hdr)
                {
                    decoder.Feed(new[] { b });
                }
            });
            Assert.True(decoder.IsFailed);
            Assert.Throws<ProtocolException>(() => decoder.Feed(new byte[] { 0, 1, 2 }));
        }
    }

    [Fact]
    public void ExactOneMibPayloadAllowedAndOneByteOverRejected()
    {
        var maxPayload = new byte[ProtocolConstants.MaxPayloadLength];
        for (int i = 0; i < maxPayload.Length; i++) maxPayload[i] = (byte)(i & 0xFF);

        var maxFrame = new Frame(Channels.Mic, timestampUs: 123, payload: maxPayload);
        byte[] encoded = FrameCodec.Encode(maxFrame);
        var decoded = FrameCodec.CreateDecoder().Feed(encoded);
        Assert.Single(decoded);
        Assert.Equal(maxFrame, decoded[0]);

        Assert.Throws<ProtocolException>(() =>
            new Frame(Channels.Mic, payload: new byte[ProtocolConstants.MaxPayloadLength + 1]));
    }

    [Fact]
    public void RandomBytesNeverCrashWithUncaughtNonProtocolExceptions()
    {
        var rng = new Random(20261210);
        for (int iter = 0; iter < 200; iter++)
        {
            var bytes = new byte[128];
            rng.NextBytes(bytes);
            var decoder = FrameCodec.CreateDecoder();
            try
            {
                int pos = 0;
                while (pos < bytes.Length)
                {
                    int step = rng.Next(1, 20);
                    int len = Math.Min(step, bytes.Length - pos);
                    decoder.Feed(bytes, pos, len);
                    pos += len;
                }
            }
            catch (ProtocolException)
            {
                Assert.True(decoder.IsFailed);
            }
        }
    }
}
