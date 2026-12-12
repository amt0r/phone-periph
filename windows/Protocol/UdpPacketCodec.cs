using System.Buffers.Binary;
using System.Security.Cryptography;

namespace PhonePeriph.Protocol;

public sealed record UdpSessionKeys
{
    public byte[] KeyAtoB { get; }
    public byte[] KeyBtoA { get; }
    public byte[] SessionTag { get; }

    public UdpSessionKeys(byte[] keyAtoB, byte[] keyBtoA, byte[] sessionTag)
    {
        ArgumentNullException.ThrowIfNull(keyAtoB);
        ArgumentNullException.ThrowIfNull(keyBtoA);
        ArgumentNullException.ThrowIfNull(sessionTag);
        if (keyAtoB.Length != UdpPacketCodec.AesKeyLength)
        {
            throw new ProtocolException($"keyAtoB must be {UdpPacketCodec.AesKeyLength} bytes");
        }
        if (keyBtoA.Length != UdpPacketCodec.AesKeyLength)
        {
            throw new ProtocolException($"keyBtoA must be {UdpPacketCodec.AesKeyLength} bytes");
        }
        if (sessionTag.Length != UdpPacketCodec.SessionTagLength)
        {
            throw new ProtocolException($"sessionTag must be {UdpPacketCodec.SessionTagLength} bytes");
        }

        KeyAtoB = keyAtoB;
        KeyBtoA = keyBtoA;
        SessionTag = sessionTag;
    }

    public bool Equals(UdpSessionKeys? other)
    {
        if (other is null) return false;
        if (ReferenceEquals(this, other)) return true;
        return KeyAtoB.AsSpan().SequenceEqual(other.KeyAtoB)
            && KeyBtoA.AsSpan().SequenceEqual(other.KeyBtoA)
            && SessionTag.AsSpan().SequenceEqual(other.SessionTag);
    }

    public override int GetHashCode()
    {
        var hash = new HashCode();
        hash.AddBytes(KeyAtoB);
        hash.AddBytes(KeyBtoA);
        hash.AddBytes(SessionTag);
        return hash.ToHashCode();
    }
}

public readonly record struct DecryptedUdpPacket(ulong Seq, byte[] Plaintext);

/// <summary>
/// 64-bit sliding anti-replay window for strictly monotonic 1-based unsigned sequence numbers.
/// </summary>
public sealed class ReplayWindow
{
    private readonly object _gate = new();
    private ulong _maxSeq;
    private ulong _bitmap;

    public bool CheckAndAccept(ulong seq)
    {
        if (seq == 0) return false;
        lock (_gate)
        {
            if (_maxSeq == 0)
            {
                _maxSeq = seq;
                _bitmap = 1UL;
                return true;
            }
            if (seq > _maxSeq)
            {
                ulong shift = seq - _maxSeq;
                _bitmap = shift >= 64 ? 1UL : ((_bitmap << (int)shift) | 1UL);
                _maxSeq = seq;
                return true;
            }
            ulong diff = _maxSeq - seq;
            if (diff >= 64)
            {
                return false;
            }
            ulong bit = 1UL << (int)diff;
            if ((_bitmap & bit) != 0)
            {
                return false;
            }
            _bitmap |= bit;
            return true;
        }
    }

    public void Reset()
    {
        lock (_gate)
        {
            _maxSeq = 0;
            _bitmap = 0;
        }
    }
}

/// <summary>
/// Encrypted UDP datagram codec:
/// [sessionTag (4B)] || [seq (u64 LE, 8B)] || [AES-256-GCM ciphertext] || [GCM tag (16B)]
/// Nonce (12B) = AAD (12B) = sessionTag || seq_le64.
/// </summary>
public static class UdpPacketCodec
{
    public const int AesKeyLength = 32;
    public const int SessionTagLength = 4;
    public const int SeqLength = 8;
    public const int HeaderLength = SessionTagLength + SeqLength; // 12
    public const int GcmTagLength = 16;
    public const int OverheadLength = HeaderLength + GcmTagLength; // 28

    public static byte[] Encrypt(
        ReadOnlySpan<byte> key,
        ReadOnlySpan<byte> sessionTag,
        ulong seq,
        ReadOnlySpan<byte> plaintext)
    {
        if (key.Length != AesKeyLength)
        {
            throw new ProtocolException($"key must be {AesKeyLength} bytes");
        }
        if (sessionTag.Length != SessionTagLength)
        {
            throw new ProtocolException($"sessionTag must be {SessionTagLength} bytes");
        }
        if (seq == 0)
        {
            throw new ProtocolException("seq must be >= 1");
        }

        byte[] output = new byte[OverheadLength + plaintext.Length];
        Span<byte> header = output.AsSpan(0, HeaderLength);
        sessionTag.CopyTo(header);
        BinaryPrimitives.WriteUInt64LittleEndian(header.Slice(SessionTagLength, SeqLength), seq);

        Span<byte> cipherSpan = output.AsSpan(HeaderLength, plaintext.Length);
        Span<byte> tagSpan = output.AsSpan(HeaderLength + plaintext.Length, GcmTagLength);

        using var aes = new AesGcm(key, GcmTagLength);
        aes.Encrypt(nonce: header, plaintext: plaintext, ciphertext: cipherSpan, tag: tagSpan, associatedData: header);
        return output;
    }

    public static DecryptedUdpPacket Decrypt(
        ReadOnlySpan<byte> key,
        ReadOnlySpan<byte> expectedSessionTag,
        ReadOnlySpan<byte> datagram)
    {
        if (key.Length != AesKeyLength)
        {
            throw new ProtocolException($"key must be {AesKeyLength} bytes");
        }
        if (expectedSessionTag.Length != SessionTagLength)
        {
            throw new ProtocolException($"expectedSessionTag must be {SessionTagLength} bytes");
        }
        if (datagram.Length < OverheadLength)
        {
            throw new ProtocolException($"UDP datagram too short: {datagram.Length} bytes");
        }

        ReadOnlySpan<byte> header = datagram[..HeaderLength];
        if (!CryptographicOperations.FixedTimeEquals(expectedSessionTag, header[..SessionTagLength]))
        {
            throw new ProtocolException("UDP sessionTag mismatch");
        }

        ulong seq = BinaryPrimitives.ReadUInt64LittleEndian(header.Slice(SessionTagLength, SeqLength));
        if (seq == 0)
        {
            throw new ProtocolException("UDP packet seq must not be 0");
        }

        int cipherLen = datagram.Length - OverheadLength;
        ReadOnlySpan<byte> cipherSpan = datagram.Slice(HeaderLength, cipherLen);
        ReadOnlySpan<byte> tagSpan = datagram.Slice(HeaderLength + cipherLen, GcmTagLength);
        byte[] plaintext = new byte[cipherLen];

        try
        {
            using var aes = new AesGcm(key, GcmTagLength);
            aes.Decrypt(nonce: header, ciphertext: cipherSpan, tag: tagSpan, plaintext: plaintext, associatedData: header);
        }
        catch (CryptographicException ex)
        {
            throw new ProtocolException("UDP AES-GCM authentication failed", ex);
        }

        return new DecryptedUdpPacket(seq, plaintext);
    }
}
