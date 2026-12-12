using System.Security.Cryptography;
using System.Text;

namespace PhonePeriph.Protocol;

/// <summary>
/// Mutual-authentication and version-negotiation helper per docs/PROTOCOL.md.
/// proof = HMAC-SHA256(secret, "phoneperiph-v1" || nonceA || nonceB || deviceIdA || deviceIdB)
/// where A = connecting side (PC) and B = listening side (phone).
/// </summary>
public static class AuthHelper
{
    private static readonly byte[] DomainBytes = Encoding.ASCII.GetBytes(ProtocolConstants.AuthDomain);

    public static byte[] GenerateSecret() => RandomNumberGenerator.GetBytes(ProtocolConstants.SecretLength);

    public static byte[] GenerateNonce() => RandomNumberGenerator.GetBytes(ProtocolConstants.NonceLength);

    public static string EncodeBase64(ReadOnlySpan<byte> bytes) => Convert.ToBase64String(bytes);

    public static byte[] DecodeNonceBase64(string nonceBase64)
    {
        var decoded = DecodeBase64Strict(nonceBase64, "nonce");
        if (decoded.Length != ProtocolConstants.NonceLength)
        {
            throw new ProtocolException(
                $"Invalid nonce length: expected {ProtocolConstants.NonceLength} bytes, got {decoded.Length}");
        }
        return decoded;
    }

    public static byte[] DecodeSecretBase64(string secretBase64)
    {
        var decoded = DecodeBase64Strict(secretBase64, "secret");
        if (decoded.Length != ProtocolConstants.SecretLength)
        {
            throw new ProtocolException(
                $"Invalid secret length: expected {ProtocolConstants.SecretLength} bytes, got {decoded.Length}");
        }
        return decoded;
    }

    public static byte[] BuildProofInput(
        ReadOnlySpan<byte> nonceA,
        ReadOnlySpan<byte> nonceB,
        string deviceIdA,
        string deviceIdB)
    {
        if (nonceA.Length != ProtocolConstants.NonceLength)
        {
            throw new ProtocolException($"nonceA must be {ProtocolConstants.NonceLength} bytes");
        }
        if (nonceB.Length != ProtocolConstants.NonceLength)
        {
            throw new ProtocolException($"nonceB must be {ProtocolConstants.NonceLength} bytes");
        }
        if (string.IsNullOrEmpty(deviceIdA))
        {
            throw new ProtocolException("deviceIdA must not be empty");
        }
        if (string.IsNullOrEmpty(deviceIdB))
        {
            throw new ProtocolException("deviceIdB must not be empty");
        }

        byte[] idABytes = Encoding.UTF8.GetBytes(deviceIdA);
        byte[] idBBytes = Encoding.UTF8.GetBytes(deviceIdB);
        var outBytes = new byte[DomainBytes.Length + nonceA.Length + nonceB.Length + idABytes.Length + idBBytes.Length];
        int offset = 0;
        DomainBytes.CopyTo(outBytes.AsSpan(offset));
        offset += DomainBytes.Length;
        nonceA.CopyTo(outBytes.AsSpan(offset));
        offset += nonceA.Length;
        nonceB.CopyTo(outBytes.AsSpan(offset));
        offset += nonceB.Length;
        idABytes.CopyTo(outBytes.AsSpan(offset));
        offset += idABytes.Length;
        idBBytes.CopyTo(outBytes.AsSpan(offset));
        return outBytes;
    }

    public static byte[] ComputeProof(
        ReadOnlySpan<byte> secret,
        ReadOnlySpan<byte> nonceA,
        ReadOnlySpan<byte> nonceB,
        string deviceIdA,
        string deviceIdB)
    {
        if (secret.Length != ProtocolConstants.SecretLength)
        {
            throw new ProtocolException($"secret must be {ProtocolConstants.SecretLength} bytes");
        }
        byte[] input = BuildProofInput(nonceA, nonceB, deviceIdA, deviceIdB);
        return HMACSHA256.HashData(secret, input);
    }

    public static string ComputeProofBase64(
        ReadOnlySpan<byte> secret,
        ReadOnlySpan<byte> nonceA,
        ReadOnlySpan<byte> nonceB,
        string deviceIdA,
        string deviceIdB) => EncodeBase64(ComputeProof(secret, nonceA, nonceB, deviceIdA, deviceIdB));

    public static bool VerifyProof(
        ReadOnlySpan<byte> secret,
        ReadOnlySpan<byte> nonceA,
        ReadOnlySpan<byte> nonceB,
        string deviceIdA,
        string deviceIdB,
        ReadOnlySpan<byte> actualProof)
    {
        if (actualProof.Length != ProtocolConstants.AuthProofLength)
        {
            return false;
        }
        byte[] expected = ComputeProof(secret, nonceA, nonceB, deviceIdA, deviceIdB);
        return CryptographicOperations.FixedTimeEquals(expected, actualProof);
    }

    public static bool VerifyProofBase64(
        ReadOnlySpan<byte> secret,
        ReadOnlySpan<byte> nonceA,
        ReadOnlySpan<byte> nonceB,
        string deviceIdA,
        string deviceIdB,
        string actualProofBase64)
    {
        byte[] decoded;
        try
        {
            decoded = Convert.FromBase64String(actualProofBase64);
        }
        catch (FormatException)
        {
            return false;
        }
        return VerifyProof(secret, nonceA, nonceB, deviceIdA, deviceIdB, decoded);
    }

    public static int NegotiateVersion(int localVersion, int peerVersion)
    {
        int negotiated = Math.Min(localVersion, peerVersion);
        if (negotiated < ProtocolConstants.MinProtocolVersion)
        {
            throw new ProtocolException($"Unsupported protocol version: peer={peerVersion}, local={localVersion}");
        }
        return negotiated;
    }

    public static UdpSessionKeys DeriveUdpKeys(
        ReadOnlySpan<byte> secret,
        ReadOnlySpan<byte> nonceA,
        ReadOnlySpan<byte> nonceB,
        string deviceIdA,
        string deviceIdB)
    {
        if (secret.Length != ProtocolConstants.SecretLength)
        {
            throw new ProtocolException($"secret must be {ProtocolConstants.SecretLength} bytes");
        }
        if (nonceA.Length != ProtocolConstants.NonceLength)
        {
            throw new ProtocolException($"nonceA must be {ProtocolConstants.NonceLength} bytes");
        }
        if (nonceB.Length != ProtocolConstants.NonceLength)
        {
            throw new ProtocolException($"nonceB must be {ProtocolConstants.NonceLength} bytes");
        }
        if (string.IsNullOrEmpty(deviceIdA))
        {
            throw new ProtocolException("deviceIdA must not be empty");
        }
        if (string.IsNullOrEmpty(deviceIdB))
        {
            throw new ProtocolException("deviceIdB must not be empty");
        }

        byte[] kdfDomain = Encoding.UTF8.GetBytes(ProtocolConstants.UdpKdfDomain);
        byte[] idABytes = Encoding.UTF8.GetBytes(deviceIdA);
        byte[] idBBytes = Encoding.UTF8.GetBytes(deviceIdB);
        int baseLen = kdfDomain.Length + nonceA.Length + nonceB.Length + idABytes.Length + idBBytes.Length;
        byte[] input = new byte[baseLen + 1];
        int offset = 0;
        kdfDomain.CopyTo(input.AsSpan(offset));
        offset += kdfDomain.Length;
        nonceA.CopyTo(input.AsSpan(offset));
        offset += nonceA.Length;
        nonceB.CopyTo(input.AsSpan(offset));
        offset += nonceB.Length;
        idABytes.CopyTo(input.AsSpan(offset));
        offset += idABytes.Length;
        idBBytes.CopyTo(input.AsSpan(offset));

        byte[] keyAtoB = ComputeTaggedKdf(secret, input, baseLen, 0x01);
        byte[] keyBtoA = ComputeTaggedKdf(secret, input, baseLen, 0x02);
        byte[] sessionTag = ComputeTaggedKdf(secret, input, baseLen, 0x03)[..UdpPacketCodec.SessionTagLength];
        return new UdpSessionKeys(keyAtoB, keyBtoA, sessionTag);
    }

    private static byte[] ComputeTaggedKdf(ReadOnlySpan<byte> secret, byte[] input, int baseLen, byte tagByte)
    {
        input[baseLen] = tagByte;
        return HMACSHA256.HashData(secret, input);
    }

    private static byte[] DecodeBase64Strict(string value, string label)
    {
        ArgumentNullException.ThrowIfNull(value);
        try
        {
            return Convert.FromBase64String(value);
        }
        catch (FormatException ex)
        {
            throw new ProtocolException($"Invalid Base64 for {label}", ex);
        }
    }
}
