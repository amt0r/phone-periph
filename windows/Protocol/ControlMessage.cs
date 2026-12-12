using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.Json.Serialization;

namespace PhonePeriph.Protocol;

/// <summary>
/// Control messages transmitted as UTF-8 JSON objects on channel 0.
/// Unknown JSON properties and unknown message types ("t") are ignored for forward compatibility.
/// </summary>
public abstract record ControlMessage
{
    private ControlMessage() { }

    public sealed record Hello(
        int V,
        string DeviceId,
        string DeviceName,
        string Nonce,
        IReadOnlyList<string> Caps) : ControlMessage
    {
        public bool Equals(Hello? other)
        {
            if (other is null) return false;
            if (ReferenceEquals(this, other)) return true;
            return V == other.V
                && DeviceId == other.DeviceId
                && DeviceName == other.DeviceName
                && Nonce == other.Nonce
                && Caps.SequenceEqual(other.Caps);
        }

        public override int GetHashCode()
        {
            var hash = new HashCode();
            hash.Add(V);
            hash.Add(DeviceId);
            hash.Add(DeviceName);
            hash.Add(Nonce);
            foreach (var cap in Caps) hash.Add(cap);
            return hash.ToHashCode();
        }
    }

    public sealed record AuthProof(string Proof) : ControlMessage;

    public sealed record AuthOk : ControlMessage
    {
        public static AuthOk Instance { get; } = new();
    }

    public sealed record AuthFail(string Reason) : ControlMessage;

    public sealed record Ping(long Id) : ControlMessage;

    public sealed record Pong(long Id) : ControlMessage;

    public sealed record StartFeature(string Feature, JsonObject Params) : ControlMessage
    {
        public bool Equals(StartFeature? other)
        {
            if (other is null) return false;
            if (ReferenceEquals(this, other)) return true;
            return Feature == other.Feature && JsonNode.DeepEquals(Params, other.Params);
        }

        public override int GetHashCode() => HashCode.Combine(Feature, Params.ToJsonString());
    }

    public sealed record StopFeature(string Feature) : ControlMessage;

    public sealed record FeatureState(string Feature, string State, string? Detail = null) : ControlMessage;

    public sealed record Settings(long Version, string UpdatedBy, JsonObject Doc) : ControlMessage
    {
        public bool Equals(Settings? other)
        {
            if (other is null) return false;
            if (ReferenceEquals(this, other)) return true;
            return Version == other.Version
                && UpdatedBy == other.UpdatedBy
                && JsonNode.DeepEquals(Doc, other.Doc);
        }

        public override int GetHashCode() => HashCode.Combine(Version, UpdatedBy, Doc.ToJsonString());
    }

    public sealed record Bye(string Reason = "") : ControlMessage;

    public sealed record UdpOffer : ControlMessage
    {
        public int Port { get; }

        public UdpOffer(int port)
        {
            if (port is < 1 or > 65535)
            {
                throw new ProtocolException($"UdpOffer port out of range: {port}");
            }
            Port = port;
        }
    }

    public sealed record Unknown(string Type) : ControlMessage;
}

/// <summary>
/// JSON codec for <see cref="ControlMessage"/> (channel 0).
/// Uses a custom JsonConverter so "t" can appear at any property order under .NET 8 System.Text.Json.
/// </summary>
public static class ControlJson
{
    private static readonly JsonSerializerOptions SerializerOptions = new()
    {
        Converters = { new ControlMessageJsonConverter() },
    };

    public static byte[] Encode(ControlMessage message) =>
        Encoding.UTF8.GetBytes(EncodeToString(message));

    public static string EncodeToString(ControlMessage message)
    {
        ArgumentNullException.ThrowIfNull(message);
        if (message is ControlMessage.Unknown u)
        {
            throw new ProtocolException($"Cannot serialize unknown ControlMessage type '{u.Type}'");
        }
        return JsonSerializer.Serialize(message, SerializerOptions);
    }

    public static ControlMessage Decode(ReadOnlySpan<byte> utf8Json)
    {
        try
        {
            var msg = JsonSerializer.Deserialize<ControlMessage>(utf8Json, SerializerOptions);
            return msg ?? throw new ProtocolException("Control message JSON deserialized to null");
        }
        catch (ProtocolException)
        {
            throw;
        }
        catch (JsonException ex)
        {
            throw new ProtocolException("Malformed control JSON", ex);
        }
    }

    public static ControlMessage Decode(string jsonText)
    {
        ArgumentNullException.ThrowIfNull(jsonText);
        return Decode(Encoding.UTF8.GetBytes(jsonText));
    }

    private sealed class ControlMessageJsonConverter : JsonConverter<ControlMessage>
    {
        public override ControlMessage Read(ref Utf8JsonReader reader, Type typeToConvert, JsonSerializerOptions options)
        {
            using var doc = JsonDocument.ParseValue(ref reader);
            var root = doc.RootElement;
            if (root.ValueKind != JsonValueKind.Object)
            {
                throw new ProtocolException("Control message must be a JSON object");
            }

            if (!root.TryGetProperty("t", out var typeProp) || typeProp.ValueKind != JsonValueKind.String)
            {
                throw new ProtocolException("Control message missing string discriminator 't'");
            }

            string type = typeProp.GetString() ?? "";
            if (type.Length == 0)
            {
                throw new ProtocolException("Control message discriminator 't' must be a non-empty string");
            }

            return type switch
            {
                "Hello" => new ControlMessage.Hello(
                    V: RequireInt32(root, "v"),
                    DeviceId: RequireString(root, "deviceId"),
                    DeviceName: RequireString(root, "deviceName"),
                    Nonce: RequireString(root, "nonce"),
                    Caps: OptionalStringList(root, "caps")),
                "AuthProof" => new ControlMessage.AuthProof(RequireString(root, "proof")),
                "AuthOk" => ControlMessage.AuthOk.Instance,
                "AuthFail" => new ControlMessage.AuthFail(RequireString(root, "reason")),
                "Ping" => new ControlMessage.Ping(RequireInt64(root, "id")),
                "Pong" => new ControlMessage.Pong(RequireInt64(root, "id")),
                "StartFeature" => new ControlMessage.StartFeature(
                    Feature: RequireString(root, "feature"),
                    Params: OptionalJsonObject(root, "params")),
                "StopFeature" => new ControlMessage.StopFeature(RequireString(root, "feature")),
                "FeatureState" => new ControlMessage.FeatureState(
                    Feature: RequireString(root, "feature"),
                    State: RequireString(root, "state"),
                    Detail: OptionalNullableString(root, "detail")),
                "Settings" => new ControlMessage.Settings(
                    Version: RequireInt64(root, "version"),
                    UpdatedBy: RequireString(root, "updatedBy"),
                    Doc: RequireJsonObject(root, "doc")),
                "Bye" => new ControlMessage.Bye(OptionalString(root, "reason") ?? ""),
                "UdpOffer" => new ControlMessage.UdpOffer(RequireInt32(root, "port")),
                _ => new ControlMessage.Unknown(type),
            };
        }

        public override void Write(Utf8JsonWriter writer, ControlMessage value, JsonSerializerOptions options)
        {
            writer.WriteStartObject();
            switch (value)
            {
                case ControlMessage.Hello h:
                    writer.WriteString("t", "Hello");
                    writer.WriteNumber("v", h.V);
                    writer.WriteString("deviceId", h.DeviceId);
                    writer.WriteString("deviceName", h.DeviceName);
                    writer.WriteString("nonce", h.Nonce);
                    writer.WriteStartArray("caps");
                    foreach (var cap in h.Caps) writer.WriteStringValue(cap);
                    writer.WriteEndArray();
                    break;

                case ControlMessage.AuthProof ap:
                    writer.WriteString("t", "AuthProof");
                    writer.WriteString("proof", ap.Proof);
                    break;

                case ControlMessage.AuthOk:
                    writer.WriteString("t", "AuthOk");
                    break;

                case ControlMessage.AuthFail af:
                    writer.WriteString("t", "AuthFail");
                    writer.WriteString("reason", af.Reason);
                    break;

                case ControlMessage.Ping ping:
                    writer.WriteString("t", "Ping");
                    writer.WriteNumber("id", ping.Id);
                    break;

                case ControlMessage.Pong pong:
                    writer.WriteString("t", "Pong");
                    writer.WriteNumber("id", pong.Id);
                    break;

                case ControlMessage.StartFeature sf:
                    writer.WriteString("t", "StartFeature");
                    writer.WriteString("feature", sf.Feature);
                    writer.WritePropertyName("params");
                    sf.Params.WriteTo(writer);
                    break;

                case ControlMessage.StopFeature stop:
                    writer.WriteString("t", "StopFeature");
                    writer.WriteString("feature", stop.Feature);
                    break;

                case ControlMessage.FeatureState fs:
                    writer.WriteString("t", "FeatureState");
                    writer.WriteString("feature", fs.Feature);
                    writer.WriteString("state", fs.State);
                    if (fs.Detail is not null)
                    {
                        writer.WriteString("detail", fs.Detail);
                    }
                    break;

                case ControlMessage.Settings s:
                    writer.WriteString("t", "Settings");
                    writer.WriteNumber("version", s.Version);
                    writer.WriteString("updatedBy", s.UpdatedBy);
                    writer.WritePropertyName("doc");
                    s.Doc.WriteTo(writer);
                    break;

                case ControlMessage.Bye b:
                    writer.WriteString("t", "Bye");
                    writer.WriteString("reason", b.Reason);
                    break;

                case ControlMessage.UdpOffer uo:
                    writer.WriteString("t", "UdpOffer");
                    writer.WriteNumber("port", uo.Port);
                    break;

                case ControlMessage.Unknown u:
                    throw new ProtocolException($"Cannot serialize unknown ControlMessage type '{u.Type}'");

                default:
                    throw new ProtocolException($"Unsupported ControlMessage type: {value.GetType().Name}");
            }
            writer.WriteEndObject();
        }

        private static string RequireString(JsonElement root, string name)
        {
            if (!root.TryGetProperty(name, out var prop) || prop.ValueKind != JsonValueKind.String)
            {
                throw new ProtocolException($"Control message missing required string field '{name}'");
            }
            return prop.GetString()!;
        }

        private static string? OptionalString(JsonElement root, string name)
        {
            if (!root.TryGetProperty(name, out var prop)) return null;
            if (prop.ValueKind != JsonValueKind.String)
            {
                throw new ProtocolException($"Control message field '{name}' must be a string");
            }
            return prop.GetString();
        }

        private static string? OptionalNullableString(JsonElement root, string name)
        {
            if (!root.TryGetProperty(name, out var prop) || prop.ValueKind == JsonValueKind.Null) return null;
            if (prop.ValueKind != JsonValueKind.String)
            {
                throw new ProtocolException($"Control message field '{name}' must be a string or null");
            }
            return prop.GetString();
        }

        private static int RequireInt32(JsonElement root, string name)
        {
            if (!root.TryGetProperty(name, out var prop) || prop.ValueKind != JsonValueKind.Number || !prop.TryGetInt32(out int val))
            {
                throw new ProtocolException($"Control message missing required integer field '{name}'");
            }
            return val;
        }

        private static long RequireInt64(JsonElement root, string name)
        {
            if (!root.TryGetProperty(name, out var prop) || prop.ValueKind != JsonValueKind.Number || !prop.TryGetInt64(out long val))
            {
                throw new ProtocolException($"Control message missing required integer field '{name}'");
            }
            return val;
        }

        private static IReadOnlyList<string> OptionalStringList(JsonElement root, string name)
        {
            if (!root.TryGetProperty(name, out var prop)) return Array.Empty<string>();
            if (prop.ValueKind != JsonValueKind.Array)
            {
                throw new ProtocolException($"Control message field '{name}' must be an array");
            }
            var list = new List<string>(prop.GetArrayLength());
            foreach (var item in prop.EnumerateArray())
            {
                if (item.ValueKind != JsonValueKind.String)
                {
                    throw new ProtocolException($"Control message array '{name}' must contain only strings");
                }
                list.Add(item.GetString()!);
            }
            return list;
        }

        private static JsonObject RequireJsonObject(JsonElement root, string name)
        {
            if (!root.TryGetProperty(name, out var prop) || prop.ValueKind != JsonValueKind.Object)
            {
                throw new ProtocolException($"Control message missing required object field '{name}'");
            }
            return JsonNode.Parse(prop.GetRawText())!.AsObject();
        }

        private static JsonObject OptionalJsonObject(JsonElement root, string name)
        {
            if (!root.TryGetProperty(name, out var prop)) return new JsonObject();
            if (prop.ValueKind != JsonValueKind.Object)
            {
                throw new ProtocolException($"Control message field '{name}' must be an object");
            }
            return JsonNode.Parse(prop.GetRawText())!.AsObject();
        }
    }
}
