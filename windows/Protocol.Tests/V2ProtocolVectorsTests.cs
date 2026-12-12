using Xunit;

namespace PhonePeriph.Protocol.Tests;

public sealed class V2ProtocolVectorsTests
{
    private sealed record UdpVector(
        ulong Seq,
        byte FrameChannel,
        byte FrameKind,
        ushort FrameFlags,
        ulong FrameTimestampUs,
        string FramePayloadHex,
        string ExpectedFrameHex,
        string ExpectedDatagramHex);

    private sealed record PairingVector(
        int Version,
        string DeviceId,
        string DeviceName,
        string Host,
        int Port,
        string SecretBase64,
        string Fingerprint,
        List<string> Hosts,
        string ExpectedUri);

    private sealed record UsbWakeVector(
        string DeviceId,
        string Host,
        int Port,
        long Ts,
        string ExpectedPacketHex);

    private sealed record V2VectorsFile(
        string UdpKdfDomain,
        string SecretBase64,
        string NonceABase64,
        string NonceBBase64,
        string DeviceIdA,
        string DeviceIdB,
        string ExpectedKeyAtoBHex,
        string ExpectedKeyBtoAHex,
        string ExpectedSessionTagHex,
        UdpVector UdpVector,
        string UdpOfferJson,
        int UdpOfferPort,
        PairingVector Pairing,
        UsbWakeVector UsbWake);

    private readonly V2VectorsFile _v = VectorLoader.LoadJson<V2VectorsFile>("v2_vectors.json");

    [Fact]
    public void UdpKdfAndAeadGoldenVectorMatchesBitForBit()
    {
        Assert.Equal(ProtocolConstants.UdpKdfDomain, _v.UdpKdfDomain);
        byte[] secret = AuthHelper.DecodeSecretBase64(_v.SecretBase64);
        byte[] nonceA = AuthHelper.DecodeNonceBase64(_v.NonceABase64);
        byte[] nonceB = AuthHelper.DecodeNonceBase64(_v.NonceBBase64);

        var keys = AuthHelper.DeriveUdpKeys(secret, nonceA, nonceB, _v.DeviceIdA, _v.DeviceIdB);
        Assert.Equal(_v.ExpectedKeyAtoBHex, VectorLoader.ToHex(keys.KeyAtoB));
        Assert.Equal(_v.ExpectedKeyBtoAHex, VectorLoader.ToHex(keys.KeyBtoA));
        Assert.Equal(_v.ExpectedSessionTagHex, VectorLoader.ToHex(keys.SessionTag));

        var uv = _v.UdpVector;
        var frame = new Frame(
            uv.FrameChannel,
            uv.FrameKind,
            uv.FrameFlags,
            uv.FrameTimestampUs,
            VectorLoader.HexToBytes(uv.FramePayloadHex));
        byte[] encodedFrame = FrameCodec.Encode(frame);
        Assert.Equal(uv.ExpectedFrameHex, VectorLoader.ToHex(encodedFrame));

        byte[] datagram = UdpPacketCodec.Encrypt(keys.KeyAtoB, keys.SessionTag, uv.Seq, encodedFrame);
        Assert.Equal(uv.ExpectedDatagramHex, VectorLoader.ToHex(datagram));

        var decrypted = UdpPacketCodec.Decrypt(keys.KeyAtoB, keys.SessionTag, datagram);
        Assert.Equal(uv.Seq, decrypted.Seq);
        Assert.Equal(encodedFrame, decrypted.Plaintext);

        byte[] tampered = (byte[])datagram.Clone();
        tampered[^1] ^= 0xFF;
        Assert.Throws<ProtocolException>(() => UdpPacketCodec.Decrypt(keys.KeyAtoB, keys.SessionTag, tampered));
    }

    [Fact]
    public void UdpOfferRoundTrip()
    {
        var decoded = ControlJson.Decode(_v.UdpOfferJson);
        Assert.Equal(new ControlMessage.UdpOffer(_v.UdpOfferPort), decoded);
        string reEncoded = ControlJson.EncodeToString(decoded);
        Assert.Equal(decoded, ControlJson.Decode(reEncoded));
    }

    [Fact]
    public void PairingPayloadRoundTripAndNormalization()
    {
        var pv = _v.Pairing;
        var payload = new PairingPayload(
            pv.DeviceId,
            pv.DeviceName,
            pv.Host,
            pv.Port,
            pv.SecretBase64,
            pv.Fingerprint,
            pv.Hosts,
            pv.Version);
        Assert.Equal(pv.ExpectedUri, payload.ToUriString());
        var parsed = PairingPayload.Parse(pv.ExpectedUri);
        Assert.Equal(payload.DeviceId, parsed.DeviceId);
        Assert.Equal(payload.DeviceName, parsed.DeviceName);
        Assert.Equal(payload.Host, parsed.Host);
        Assert.Equal(payload.Port, parsed.Port);
        Assert.Equal(payload.SecretBase64, parsed.SecretBase64);
        Assert.Equal(payload.CertFingerprintSha256, parsed.CertFingerprintSha256);
        Assert.Equal(payload.Hosts, parsed.Hosts);

        string colonFp = PairingPayload.FormatFingerprintColon(pv.Fingerprint);
        Assert.Equal(pv.Fingerprint, PairingPayload.NormalizeFingerprint(colonFp));
    }

    [Fact]
    public void UsbWakePacketGoldenVectorAndReplayWindow()
    {
        byte[] secret = AuthHelper.DecodeSecretBase64(_v.SecretBase64);
        var wv = _v.UsbWake;
        var beacon = new UsbWakeBeacon(wv.DeviceId, wv.Host, wv.Port, wv.Ts);
        byte[] pkt = UsbWakePacket.Encode(beacon, secret);
        Assert.Equal(wv.ExpectedPacketHex, VectorLoader.ToHex(pkt));

        var verified = UsbWakePacket.DecodeAndVerify(pkt, secret, nowEpochSec: wv.Ts + 10);
        Assert.Equal(beacon, verified);

        Assert.Throws<ProtocolException>(() => UsbWakePacket.DecodeAndVerify(pkt, secret, nowEpochSec: wv.Ts + 120));

        var win = new ReplayWindow();
        Assert.False(win.CheckAndAccept(0));
        Assert.True(win.CheckAndAccept(1));
        Assert.False(win.CheckAndAccept(1));
        Assert.True(win.CheckAndAccept(100));
        Assert.True(win.CheckAndAccept(99));
        AssertFalseCheck(win.CheckAndAccept(99));
        Assert.False(win.CheckAndAccept(36));
        Assert.True(win.CheckAndAccept(37));

        static void AssertFalseCheck(bool v) => Assert.False(v);
    }
}
