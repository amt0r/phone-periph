using System.Buffers.Binary;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization;

namespace PhonePeriph.Protocol;

public sealed record UsbWakeBeacon
{
    [JsonPropertyName("deviceId")]
    public string DeviceId { get; }

    [JsonPropertyName("host")]
    public string Host { get; }

    [JsonPropertyName("port")]
    public int Port { get; }

    [JsonPropertyName("ts")]
    public long Ts { get; }

    [JsonConstructor]
    public UsbWakeBeacon(string deviceId, string host, int port, long ts)
    {
        if (string.IsNullOrWhiteSpace(deviceId)) throw new ProtocolException("UsbWakeBeacon deviceId must not be empty");
        if (string.IsNullOrWhiteSpace(host)) throw new ProtocolException("UsbWakeBeacon host must not be empty");
        if (port is < 1 or > 65535) throw new ProtocolException($"UsbWakeBeacon port out of range: {port}");

        DeviceId = deviceId;
        Host = host;
        Port = port;
        Ts = ts;
    }
}

/// <summary>
/// Signed USB-tether wake beacon:
/// ASCII("PPW2") (4B) || u16 LE jsonLen (2B) || UTF8(json) || HMAC-SHA256(secret, magic || u16_le || json) (32B)
/// </summary>
public static class UsbWakePacket
{
    private static readonly byte[] MagicBytes = Encoding.ASCII.GetBytes(ProtocolConstants.UsbWakeMagic);
    private const int HeaderLen = 4 + 2;
    private const int HmacLen = 32;
    public const long DefaultMaxDriftSec = 60;

    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        PropertyNameCaseInsensitive = false
    };

    public static byte[] Encode(UsbWakeBeacon beacon, ReadOnlySpan<byte> secret)
    {
        ArgumentNullException.ThrowIfNull(beacon);
        if (secret.Length != ProtocolConstants.SecretLength)
        {
            throw new ProtocolException($"secret must be {ProtocolConstants.SecretLength} bytes");
        }

        byte[] jsonBytes = JsonSerializer.SerializeToUtf8Bytes(beacon, JsonOptions);
        if (jsonBytes.Length > ushort.MaxValue)
        {
            throw new ProtocolException($"UsbWakeBeacon JSON too large: {jsonBytes.Length}");
        }

        int bodyLen = HeaderLen + jsonBytes.Length;
        byte[] output = new byte[bodyLen + HmacLen];
        MagicBytes.CopyTo(output, 0);
        BinaryPrimitives.WriteUInt16LittleEndian(output.AsSpan(4, 2), (ushort)jsonBytes.Length);
        jsonBytes.CopyTo(output, HeaderLen);

        byte[] tag = HMACSHA256.HashData(secret, output.AsSpan(0, bodyLen));
        tag.CopyTo(output, bodyLen);
        return output;
    }

    public static UsbWakeBeacon DecodeAndVerify(
        ReadOnlySpan<byte> packet,
        ReadOnlySpan<byte> secret,
        long? nowEpochSec = null,
        long maxDriftSec = DefaultMaxDriftSec)
    {
        if (secret.Length != ProtocolConstants.SecretLength)
        {
            throw new ProtocolException($"secret must be {ProtocolConstants.SecretLength} bytes");
        }
        if (packet.Length < HeaderLen + HmacLen)
        {
            throw new ProtocolException($"UsbWakePacket too short: {packet.Length}");
        }
        if (!packet[..4].SequenceEqual(MagicBytes))
        {
            throw new ProtocolException("Invalid UsbWakePacket magic");
        }

        ushort jsonLen = BinaryPrimitives.ReadUInt16LittleEndian(packet.Slice(4, 2));
        int expectedLen = HeaderLen + jsonLen + HmacLen;
        if (packet.Length != expectedLen)
        {
            throw new ProtocolException($"UsbWakePacket length mismatch: expected={expectedLen} actual={packet.Length}");
        }

        int bodyLen = HeaderLen + jsonLen;
        byte[] expectedTag = HMACSHA256.HashData(secret, packet[..bodyLen]);
        if (!CryptographicOperations.FixedTimeEquals(expectedTag, packet.Slice(bodyLen, HmacLen)))
        {
            throw new ProtocolException("UsbWakePacket HMAC verification failed");
        }

        UsbWakeBeacon? beacon;
        try
        {
            beacon = JsonSerializer.Deserialize<UsbWakeBeacon>(packet.Slice(HeaderLen, jsonLen), JsonOptions);
        }
        catch (JsonException ex)
        {
            throw new ProtocolException("Malformed UsbWakeBeacon JSON", ex);
        }
        if (beacon is null)
        {
            throw new ProtocolException("Null UsbWakeBeacon JSON");
        }

        long effectiveNow = nowEpochSec ?? DateTimeOffset.UtcNow.ToUnixTimeSeconds();
        if (Math.Abs(effectiveNow - beacon.Ts) > maxDriftSec)
        {
            throw new ProtocolException($"UsbWakeBeacon timestamp drift too large: ts={beacon.Ts} now={effectiveNow}");
        }
        return beacon;
    }
}
