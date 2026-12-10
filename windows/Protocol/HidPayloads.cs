using System.Buffers.Binary;
using System.Text;

namespace PhonePeriph.Protocol;

/// <summary>
/// Mouse payload on channel 4 (7 bytes little-endian).
/// </summary>
public readonly record struct MouseEvent(short Dx, short Dy, short Wheel, byte ButtonsMask)
{
    public const int PayloadSize = 7;
    public const byte ButtonLeft = 0x01;
    public const byte ButtonRight = 0x02;
    public const byte ButtonMiddle = 0x04;

    public byte[] Encode()
    {
        var outBytes = new byte[PayloadSize];
        BinaryPrimitives.WriteInt16LittleEndian(outBytes.AsSpan(0, 2), Dx);
        BinaryPrimitives.WriteInt16LittleEndian(outBytes.AsSpan(2, 2), Dy);
        BinaryPrimitives.WriteInt16LittleEndian(outBytes.AsSpan(4, 2), Wheel);
        outBytes[6] = ButtonsMask;
        return outBytes;
    }

    public static MouseEvent Decode(ReadOnlySpan<byte> payload)
    {
        if (payload.Length != PayloadSize)
        {
            throw new ProtocolException($"Mouse payload must be {PayloadSize} bytes, got {payload.Length}");
        }

        return new MouseEvent(
            Dx: BinaryPrimitives.ReadInt16LittleEndian(payload.Slice(0, 2)),
            Dy: BinaryPrimitives.ReadInt16LittleEndian(payload.Slice(2, 2)),
            Wheel: BinaryPrimitives.ReadInt16LittleEndian(payload.Slice(4, 2)),
            ButtonsMask: payload[6]);
    }
}

/// <summary>
/// Keyboard payload on channel 5 (u8 op + data).
/// </summary>
public abstract record KeyboardEvent
{
    public const byte OpText = 1;
    public const byte OpKeyDown = 2;
    public const byte OpKeyUp = 3;

    private KeyboardEvent() { }

    public abstract byte[] Encode();

    public sealed record Text(string Value) : KeyboardEvent
    {
        public override byte[] Encode()
        {
            byte[] textBytes = Encoding.UTF8.GetBytes(Value);
            var outBytes = new byte[1 + textBytes.Length];
            outBytes[0] = OpText;
            textBytes.CopyTo(outBytes.AsSpan(1));
            return outBytes;
        }
    }

    public sealed record KeyDown(ushort VirtualKeyCode) : KeyboardEvent
    {
        public override byte[] Encode() => EncodeKeyOp(OpKeyDown, VirtualKeyCode);
    }

    public sealed record KeyUp(ushort VirtualKeyCode) : KeyboardEvent
    {
        public override byte[] Encode() => EncodeKeyOp(OpKeyUp, VirtualKeyCode);
    }

    public sealed record Unknown(byte Op, byte[] RawData) : KeyboardEvent
    {
        public override byte[] Encode()
        {
            var outBytes = new byte[1 + RawData.Length];
            outBytes[0] = Op;
            RawData.CopyTo(outBytes.AsSpan(1));
            return outBytes;
        }

        public bool Equals(Unknown? other)
        {
            if (other is null) return false;
            if (ReferenceEquals(this, other)) return true;
            return Op == other.Op && RawData.AsSpan().SequenceEqual(other.RawData);
        }

        public override int GetHashCode()
        {
            var hash = new HashCode();
            hash.Add(Op);
            hash.AddBytes(RawData);
            return hash.ToHashCode();
        }
    }

    public static KeyboardEvent Decode(ReadOnlySpan<byte> payload)
    {
        if (payload.IsEmpty)
        {
            throw new ProtocolException("Keyboard payload must contain at least 1 op byte");
        }

        byte op = payload[0];
        return op switch
        {
            OpText => new Text(Encoding.UTF8.GetString(payload[1..])),
            OpKeyDown => payload.Length == 3
                ? new KeyDown(BinaryPrimitives.ReadUInt16LittleEndian(payload.Slice(1, 2)))
                : throw new ProtocolException($"keyDown payload must be 3 bytes, got {payload.Length}"),
            OpKeyUp => payload.Length == 3
                ? new KeyUp(BinaryPrimitives.ReadUInt16LittleEndian(payload.Slice(1, 2)))
                : throw new ProtocolException($"keyUp payload must be 3 bytes, got {payload.Length}"),
            _ => new Unknown(op, payload[1..].ToArray()),
        };
    }

    private static byte[] EncodeKeyOp(byte op, ushort vk)
    {
        var outBytes = new byte[3];
        outBytes[0] = op;
        BinaryPrimitives.WriteUInt16LittleEndian(outBytes.AsSpan(1, 2), vk);
        return outBytes;
    }
}
