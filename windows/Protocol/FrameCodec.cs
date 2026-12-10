using System.Buffers.Binary;

namespace PhonePeriph.Protocol;

/// <summary>
/// Parsed 16-byte little-endian frame header.
/// </summary>
public readonly record struct FrameHeader
{
    public int PayloadLength { get; }
    public byte Channel { get; }
    public byte Kind { get; }
    public ushort Flags { get; }
    public ulong TimestampUs { get; }

    public FrameHeader(int payloadLength, byte channel, byte kind, ushort flags, ulong timestampUs)
    {
        if (payloadLength is < 0 or > ProtocolConstants.MaxPayloadLength)
        {
            throw new ProtocolException(
                $"Frame payloadLength {payloadLength} exceeds maximum {ProtocolConstants.MaxPayloadLength}");
        }

        PayloadLength = payloadLength;
        Channel = channel;
        Kind = kind;
        Flags = flags;
        TimestampUs = timestampUs;
    }

    public bool IsGapOrSilence => (Flags & ProtocolConstants.FlagGapOrSilence) != 0;
}

/// <summary>
/// Complete protocol frame consisting of header fields and raw payload bytes.
/// </summary>
public sealed record Frame
{
    public byte Channel { get; }
    public byte Kind { get; }
    public ushort Flags { get; }
    public ulong TimestampUs { get; }
    public byte[] Payload { get; }

    public Frame(byte channel, byte kind = 0, ushort flags = 0, ulong timestampUs = 0, byte[]? payload = null)
    {
        var actualPayload = payload ?? Array.Empty<byte>();
        if (actualPayload.Length > ProtocolConstants.MaxPayloadLength)
        {
            throw new ProtocolException(
                $"Payload length {actualPayload.Length} exceeds max {ProtocolConstants.MaxPayloadLength}");
        }

        Channel = channel;
        Kind = kind;
        Flags = flags;
        TimestampUs = timestampUs;
        Payload = actualPayload;
    }

    public bool IsGapOrSilence => (Flags & ProtocolConstants.FlagGapOrSilence) != 0;

    public bool Equals(Frame? other)
    {
        if (other is null) return false;
        if (ReferenceEquals(this, other)) return true;
        return Channel == other.Channel
            && Kind == other.Kind
            && Flags == other.Flags
            && TimestampUs == other.TimestampUs
            && Payload.AsSpan().SequenceEqual(other.Payload);
    }

    public override int GetHashCode()
    {
        var hash = new HashCode();
        hash.Add(Channel);
        hash.Add(Kind);
        hash.Add(Flags);
        hash.Add(TimestampUs);
        hash.AddBytes(Payload);
        return hash.ToHashCode();
    }
}

/// <summary>
/// Little-endian encoder/decoder for PhonePeriph 16-byte-header frames.
/// </summary>
public static class FrameCodec
{
    public static byte[] Encode(Frame frame)
    {
        var outBytes = new byte[ProtocolConstants.HeaderSize + frame.Payload.Length];
        WriteHeader(
            payloadLength: frame.Payload.Length,
            channel: frame.Channel,
            kind: frame.Kind,
            flags: frame.Flags,
            timestampUs: frame.TimestampUs,
            dest: outBytes);
        frame.Payload.CopyTo(outBytes.AsSpan(ProtocolConstants.HeaderSize));
        return outBytes;
    }

    public static byte[] EncodeHeader(
        int payloadLength,
        byte channel,
        byte kind = 0,
        ushort flags = 0,
        ulong timestampUs = 0)
    {
        var header = new byte[ProtocolConstants.HeaderSize];
        WriteHeader(payloadLength, channel, kind, flags, timestampUs, header);
        return header;
    }

    public static void WriteHeader(
        int payloadLength,
        byte channel,
        byte kind,
        ushort flags,
        ulong timestampUs,
        Span<byte> dest)
    {
        if (payloadLength is < 0 or > ProtocolConstants.MaxPayloadLength)
        {
            throw new ProtocolException(
                $"Payload length {payloadLength} exceeds max {ProtocolConstants.MaxPayloadLength}");
        }
        if (dest.Length < ProtocolConstants.HeaderSize)
        {
            throw new ArgumentException($"Destination span must be at least {ProtocolConstants.HeaderSize} bytes", nameof(dest));
        }

        BinaryPrimitives.WriteUInt32LittleEndian(dest[..4], (uint)payloadLength);
        dest[4] = channel;
        dest[5] = kind;
        BinaryPrimitives.WriteUInt16LittleEndian(dest.Slice(6, 2), flags);
        BinaryPrimitives.WriteUInt64LittleEndian(dest.Slice(8, 8), timestampUs);
    }

    public static FrameHeader DecodeHeader(ReadOnlySpan<byte> bytes)
    {
        if (bytes.Length < ProtocolConstants.HeaderSize)
        {
            throw new ProtocolException("Insufficient bytes for 16-byte frame header");
        }

        uint payloadLengthU32 = BinaryPrimitives.ReadUInt32LittleEndian(bytes[..4]);
        if (payloadLengthU32 > ProtocolConstants.MaxPayloadLength)
        {
            throw new ProtocolException(
                $"Frame payloadLength {payloadLengthU32} exceeds maximum {ProtocolConstants.MaxPayloadLength}");
        }

        byte channel = bytes[4];
        byte kind = bytes[5];
        ushort flags = BinaryPrimitives.ReadUInt16LittleEndian(bytes.Slice(6, 2));
        ulong timestampUs = BinaryPrimitives.ReadUInt64LittleEndian(bytes.Slice(8, 8));

        return new FrameHeader((int)payloadLengthU32, channel, kind, flags, timestampUs);
    }

    public static FrameDecoder CreateDecoder() => new();
}

/// <summary>
/// Stateful streaming frame decoder tolerating arbitrary chunk boundaries (1-byte reads,
/// partial headers, partial payloads, and multiple coalesced frames per feed).
/// </summary>
public sealed class FrameDecoder
{
    private readonly byte[] _headerBuffer = new byte[ProtocolConstants.HeaderSize];
    private int _headerBytesRead;
    private FrameHeader? _currentHeader;
    private byte[]? _payloadBuffer;
    private int _payloadBytesRead;

    public bool IsFailed { get; private set; }

    public int PendingByteCount => _currentHeader is not null
        ? ProtocolConstants.HeaderSize + _payloadBytesRead
        : _headerBytesRead;

    public bool HasPendingBytes => PendingByteCount > 0;

    public IReadOnlyList<Frame> Feed(byte[] data)
    {
        ArgumentNullException.ThrowIfNull(data);
        return Feed(data.AsSpan());
    }

    public IReadOnlyList<Frame> Feed(byte[] data, int offset, int count)
    {
        ArgumentNullException.ThrowIfNull(data);
        return Feed(data.AsSpan(offset, count));
    }

    public IReadOnlyList<Frame> Feed(ReadOnlySpan<byte> data)
    {
        if (IsFailed)
        {
            throw new ProtocolException("FrameDecoder is in a failed state; close the transport");
        }
        if (data.IsEmpty)
        {
            return Array.Empty<Frame>();
        }

        var frames = new List<Frame>(2);
        int pos = 0;

        while (pos < data.Length)
        {
            if (_currentHeader is null)
            {
                int needed = ProtocolConstants.HeaderSize - _headerBytesRead;
                int toCopy = Math.Min(needed, data.Length - pos);
                data.Slice(pos, toCopy).CopyTo(_headerBuffer.AsSpan(_headerBytesRead));
                _headerBytesRead += toCopy;
                pos += toCopy;

                if (_headerBytesRead == ProtocolConstants.HeaderSize)
                {
                    FrameHeader parsed;
                    try
                    {
                        parsed = FrameCodec.DecodeHeader(_headerBuffer);
                    }
                    catch (ProtocolException)
                    {
                        IsFailed = true;
                        throw;
                    }

                    _headerBytesRead = 0;
                    if (parsed.PayloadLength == 0)
                    {
                        frames.Add(new Frame(
                            channel: parsed.Channel,
                            kind: parsed.Kind,
                            flags: parsed.Flags,
                            timestampUs: parsed.TimestampUs,
                            payload: Array.Empty<byte>()));
                    }
                    else
                    {
                        _currentHeader = parsed;
                        _payloadBuffer = new byte[parsed.PayloadLength];
                        _payloadBytesRead = 0;
                    }
                }
            }
            else
            {
                var hdr = _currentHeader.Value;
                var buf = _payloadBuffer!;
                int needed = hdr.PayloadLength - _payloadBytesRead;
                int toCopy = Math.Min(needed, data.Length - pos);
                data.Slice(pos, toCopy).CopyTo(buf.AsSpan(_payloadBytesRead));
                _payloadBytesRead += toCopy;
                pos += toCopy;

                if (_payloadBytesRead == hdr.PayloadLength)
                {
                    frames.Add(new Frame(
                        channel: hdr.Channel,
                        kind: hdr.Kind,
                        flags: hdr.Flags,
                        timestampUs: hdr.TimestampUs,
                        payload: buf));
                    _currentHeader = null;
                    _payloadBuffer = null;
                    _payloadBytesRead = 0;
                }
            }
        }

        return frames;
    }
}
