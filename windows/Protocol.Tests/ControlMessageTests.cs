using Xunit;

namespace PhonePeriph.Protocol.Tests;

public sealed class ControlMessageTests
{
    private sealed record ValidControlVector(
        string Name,
        string ExpectedType,
        string? UnknownTypeName,
        string Json,
        bool Roundtrip);

    private sealed record InvalidControlVector(
        string Name,
        string Json);

    private sealed record ControlVectorsFile(
        List<ValidControlVector> Valid,
        List<InvalidControlVector> Invalid);

    private readonly ControlVectorsFile _vectors = VectorLoader.LoadJson<ControlVectorsFile>("control_vectors.json");

    [Fact]
    public void GoldenControlVectorsDecodeAndRoundtrip()
    {
        foreach (var v in _vectors.Valid)
        {
            var decoded = ControlJson.Decode(v.Json);
            switch (v.ExpectedType)
            {
                case "Hello": Assert.IsType<ControlMessage.Hello>(decoded); break;
                case "AuthProof": Assert.IsType<ControlMessage.AuthProof>(decoded); break;
                case "AuthOk": Assert.Equal(ControlMessage.AuthOk.Instance, decoded); break;
                case "AuthFail": Assert.IsType<ControlMessage.AuthFail>(decoded); break;
                case "Ping": Assert.IsType<ControlMessage.Ping>(decoded); break;
                case "Pong": Assert.IsType<ControlMessage.Pong>(decoded); break;
                case "StartFeature": Assert.IsType<ControlMessage.StartFeature>(decoded); break;
                case "StopFeature": Assert.IsType<ControlMessage.StopFeature>(decoded); break;
                case "FeatureState": Assert.IsType<ControlMessage.FeatureState>(decoded); break;
                case "Settings": Assert.IsType<ControlMessage.Settings>(decoded); break;
                case "Bye": Assert.IsType<ControlMessage.Bye>(decoded); break;
                case "Unknown":
                    var unk = Assert.IsType<ControlMessage.Unknown>(decoded);
                    Assert.Equal(v.UnknownTypeName, unk.Type);
                    break;
                default:
                    Assert.Fail($"Unexpected expectedType {v.ExpectedType}");
                    break;
            }

            if (v.Name == "unknown_fields_ignored")
            {
                Assert.Equal(new ControlMessage.Pong(99), decoded);
            }
            if (v.Name == "out_of_order_discriminator")
            {
                Assert.Equal(new ControlMessage.Ping(123), decoded);
            }
            if (v.Name == "feature_state_no_detail")
            {
                var fs = Assert.IsType<ControlMessage.FeatureState>(decoded);
                Assert.Equal("mouse", fs.Feature);
                Assert.Equal("stopped", fs.State);
                Assert.Null(fs.Detail);
            }
            if (v.Name == "start_feature_mic")
            {
                var sf = Assert.IsType<ControlMessage.StartFeature>(decoded);
                var audioParams = AudioParams.FromJsonObject(sf.Params);
                Assert.Equal(48000, audioParams.SampleRate);
                Assert.Equal(1, audioParams.Channels);
                Assert.Equal(AudioParams.CodecPcm16, audioParams.Codec);
                Assert.Equal(1920, audioParams.FrameByteSize());
            }

            if (v.Roundtrip)
            {
                byte[] reencoded = ControlJson.Encode(decoded);
                var redecoded = ControlJson.Decode(reencoded);
                Assert.Equal(decoded, redecoded);
            }
        }
    }

    [Fact]
    public void InvalidControlVectorsThrowProtocolException()
    {
        foreach (var v in _vectors.Invalid)
        {
            Assert.Throws<ProtocolException>(() => ControlJson.Decode(v.Json));
        }
    }

    [Fact]
    public void AudioParamsFrameByteSizes()
    {
        Assert.Equal(1920, new AudioParams(48000, 1).FrameByteSize());
        Assert.Equal(3840, new AudioParams(48000, 2).FrameByteSize());
        Assert.Equal(1764, new AudioParams(44100, 1).FrameByteSize());
        Assert.Equal(3528, new AudioParams(44100, 2).FrameByteSize());
        Assert.Equal(640, new AudioParams(16000, 1).FrameByteSize());

        var roundtrip = AudioParams.FromJsonObject(new AudioParams(48000, 2).ToJsonObject());
        Assert.Equal(48000, roundtrip.SampleRate);
        Assert.Equal(2, roundtrip.Channels);
        Assert.Equal("pcm16", roundtrip.Codec);
    }
}
