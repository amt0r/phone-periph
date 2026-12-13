using Xunit;

namespace PhonePeriph.Protocol.Tests;

public sealed class AuthHelperTests
{
    private sealed record AuthVector(
        string Name,
        string SecretBase64,
        string SecretHex,
        string NonceABase64,
        string NonceAHex,
        string NonceBBase64,
        string NonceBHex,
        string DeviceIdA,
        string DeviceIdB,
        string ExpectedInputHex,
        string ExpectedProofHex,
        string ExpectedProofBase64);

    private sealed record AuthVectorsFile(
        string Domain,
        List<AuthVector> Vectors);

    private readonly AuthVectorsFile _vectors = VectorLoader.LoadJson<AuthVectorsFile>("auth_vectors.json");

    [Fact]
    public void GoldenAuthVectorsMatchBitForBit()
    {
        Assert.Equal(ProtocolConstants.AuthDomain, _vectors.Domain);
        foreach (var v in _vectors.Vectors)
        {
            byte[] secret = AuthHelper.DecodeSecretBase64(v.SecretBase64);
            Assert.Equal(VectorLoader.HexToBytes(v.SecretHex), secret);

            byte[] nonceA = AuthHelper.DecodeNonceBase64(v.NonceABase64);
            Assert.Equal(VectorLoader.HexToBytes(v.NonceAHex), nonceA);

            byte[] nonceB = AuthHelper.DecodeNonceBase64(v.NonceBBase64);
            Assert.Equal(VectorLoader.HexToBytes(v.NonceBHex), nonceB);

            byte[] input = AuthHelper.BuildProofInput(nonceA, nonceB, v.DeviceIdA, v.DeviceIdB);
            Assert.Equal(v.ExpectedInputHex, VectorLoader.ToHex(input));

            byte[] proof = AuthHelper.ComputeProof(secret, nonceA, nonceB, v.DeviceIdA, v.DeviceIdB);
            Assert.Equal(v.ExpectedProofHex, VectorLoader.ToHex(proof));
            Assert.Equal(
                v.ExpectedProofBase64,
                AuthHelper.ComputeProofBase64(secret, nonceA, nonceB, v.DeviceIdA, v.DeviceIdB));

            Assert.True(AuthHelper.VerifyProof(secret, nonceA, nonceB, v.DeviceIdA, v.DeviceIdB, proof));
            Assert.True(AuthHelper.VerifyProofBase64(secret, nonceA, nonceB, v.DeviceIdA, v.DeviceIdB, v.ExpectedProofBase64));

            byte[] tampered = (byte[])proof.Clone();
            tampered[0] ^= 0x01;
            Assert.False(AuthHelper.VerifyProof(secret, nonceA, nonceB, v.DeviceIdA, v.DeviceIdB, tampered));
            Assert.False(AuthHelper.VerifyProof(secret, nonceA, nonceB, v.DeviceIdA, v.DeviceIdB, new byte[31]));
            Assert.False(AuthHelper.VerifyProofBase64(secret, nonceA, nonceB, v.DeviceIdA, v.DeviceIdB, "not-valid-base64!"));
        }
    }

    [Fact]
    public void VersionNegotiationAndGeneration()
    {
        Assert.Equal(32, AuthHelper.GenerateSecret().Length);
        Assert.Equal(16, AuthHelper.GenerateNonce().Length);

        Assert.Equal(1, AuthHelper.NegotiateVersion(1, 1));
        Assert.Equal(1, AuthHelper.NegotiateVersion(2, 1));
        Assert.Equal(1, AuthHelper.NegotiateVersion(1, 2));

        Assert.Throws<ProtocolException>(() => AuthHelper.NegotiateVersion(1, 0));
    }

    [Fact]
    public void BusyAuthFailReasonHelpers_FormatParseAndDetectCorrectly()
    {
        Assert.Equal("busy", ProtocolConstants.FormatBusyAuthFailReason(null));
        Assert.Equal("busy", ProtocolConstants.FormatBusyAuthFailReason("   "));
        Assert.Equal("busy:OnePlus 11", ProtocolConstants.FormatBusyAuthFailReason(" OnePlus 11 "));

        Assert.True(ProtocolConstants.IsBusyAuthFailReason("busy"));
        Assert.True(ProtocolConstants.IsBusyAuthFailReason("busy:OnePlus 11"));
        Assert.False(ProtocolConstants.IsBusyAuthFailReason("invalid_proof"));
        Assert.False(ProtocolConstants.IsBusyAuthFailReason("busy_other"));
        Assert.False(ProtocolConstants.IsBusyAuthFailReason(null));

        Assert.Null(ProtocolConstants.ExtractBusyPeerName("busy"));
        Assert.Null(ProtocolConstants.ExtractBusyPeerName("busy:   "));
        Assert.Null(ProtocolConstants.ExtractBusyPeerName("invalid_proof"));
        Assert.Equal("OnePlus 11", ProtocolConstants.ExtractBusyPeerName("busy:OnePlus 11"));
    }

    [Fact]
    public void PcShutdownByeReasonDetection()
    {
        Assert.True(ProtocolConstants.IsPcShutdownByeReason(ProtocolConstants.ByeReasonPcShutdown));
        Assert.True(ProtocolConstants.IsPcShutdownByeReason(ProtocolConstants.ByeReasonAgentStopped));
        Assert.False(ProtocolConstants.IsPcShutdownByeReason(ProtocolConstants.ByeReasonSwitchedToOtherDevice));
        Assert.False(ProtocolConstants.IsPcShutdownByeReason("user_disconnect"));
        Assert.False(ProtocolConstants.IsPcShutdownByeReason(null));
    }
}
