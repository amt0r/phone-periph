using System.Net;

namespace PhonePeriph.Protocol;

/// <summary>
/// QR pairing payload encoded as:
/// phoneperiph://pair?v=2&amp;id=&lt;pcDeviceId&gt;&amp;name=&lt;pcName&gt;&amp;host=&lt;primaryIp&gt;&amp;port=&lt;47801&gt;&amp;secret=&lt;base64&gt;&amp;fp=&lt;64hexSha256&gt;&amp;hosts=&lt;ip1,ip2&gt;
/// </summary>
public sealed record PairingPayload
{
    public const string Scheme = "phoneperiph";
    public const string Authority = "pair";

    public int Version { get; }
    public string DeviceId { get; }
    public string DeviceName { get; }
    public string Host { get; }
    public int Port { get; }
    public string SecretBase64 { get; }
    public string CertFingerprintSha256 { get; }
    public IReadOnlyList<string> Hosts { get; }
    public IReadOnlyList<string> AllCandidateHosts { get; }

    public PairingPayload(
        string deviceId,
        string deviceName,
        string host,
        int port,
        string secretBase64,
        string certFingerprintSha256,
        IReadOnlyList<string>? hosts = null,
        int version = ProtocolConstants.ProtocolVersion)
    {
        if (version < 2)
        {
            throw new ProtocolException($"Pairing version must be >= 2: {version}");
        }
        if (string.IsNullOrWhiteSpace(deviceId))
        {
            throw new ProtocolException("Pairing deviceId must not be empty");
        }
        if (port is < 1 or > 65535)
        {
            throw new ProtocolException($"Pairing port out of range: {port}");
        }

        string trimmedSecret = (secretBase64 ?? string.Empty).Trim();
        AuthHelper.DecodeSecretBase64(trimmedSecret);

        string normalizedFp = NormalizeFingerprint(certFingerprintSha256);

        var candidates = new List<string>();
        if (!string.IsNullOrWhiteSpace(host))
        {
            candidates.Add(host.Trim());
        }
        if (hosts is not null)
        {
            foreach (var h in hosts)
            {
                string trimmed = h?.Trim() ?? string.Empty;
                if (!string.IsNullOrEmpty(trimmed) && !candidates.Contains(trimmed, StringComparer.OrdinalIgnoreCase))
                {
                    candidates.Add(trimmed);
                }
            }
        }
        if (candidates.Count == 0)
        {
            throw new ProtocolException("Pairing payload must include at least one host");
        }

        Version = version;
        DeviceId = deviceId.Trim();
        DeviceName = string.IsNullOrWhiteSpace(deviceName) ? "PC" : deviceName.Trim();
        Host = candidates[0];
        Port = port;
        SecretBase64 = trimmedSecret;
        CertFingerprintSha256 = normalizedFp;
        Hosts = candidates;
        AllCandidateHosts = candidates;
    }

    public string ToUriString()
    {
        var pairs = new List<string>
        {
            $"v={Uri.EscapeDataString(Version.ToString())}",
            $"id={Uri.EscapeDataString(DeviceId)}",
            $"name={Uri.EscapeDataString(DeviceName)}",
            $"host={Uri.EscapeDataString(Host)}",
            $"port={Uri.EscapeDataString(Port.ToString())}",
            $"secret={Uri.EscapeDataString(SecretBase64)}",
            $"fp={Uri.EscapeDataString(CertFingerprintSha256)}",
            $"hosts={Uri.EscapeDataString(string.Join(",", AllCandidateHosts))}",
        };
        return $"{Scheme}://{Authority}?{string.Join("&", pairs)}";
    }

    public static string NormalizeFingerprint(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw))
        {
            throw new ProtocolException("Invalid SHA-256 certificate fingerprint (empty)");
        }
        string cleaned = raw.Replace(":", "", StringComparison.Ordinal).Replace(" ", "", StringComparison.Ordinal).Trim().ToLowerInvariant();
        if (cleaned.Length != 64)
        {
            throw new ProtocolException("Invalid SHA-256 certificate fingerprint (expected 64 hex chars)");
        }
        foreach (char c in cleaned)
        {
            bool isHex = c is (>= '0' and <= '9') or (>= 'a' and <= 'f');
            if (!isHex)
            {
                throw new ProtocolException("Invalid SHA-256 certificate fingerprint (non-hex char)");
            }
        }
        return cleaned;
    }

    public static string FormatFingerprintColon(string hex64)
    {
        string norm = NormalizeFingerprint(hex64).ToUpperInvariant();
        var parts = new string[32];
        for (int i = 0; i < 32; i++)
        {
            parts[i] = norm.Substring(i * 2, 2);
        }
        return string.Join(":", parts);
    }

    public static PairingPayload Parse(string uriString)
    {
        if (string.IsNullOrWhiteSpace(uriString))
        {
            throw new ProtocolException("Empty pairing URI");
        }
        if (!Uri.TryCreate(uriString.Trim(), UriKind.Absolute, out var uri))
        {
            throw new ProtocolException("Invalid pairing URI syntax");
        }
        if (!string.Equals(uri.Scheme, Scheme, StringComparison.OrdinalIgnoreCase) ||
            !string.Equals(uri.Authority, Authority, StringComparison.OrdinalIgnoreCase))
        {
            throw new ProtocolException($"Unsupported pairing URI scheme/host: {uri.Scheme}://{uri.Authority}");
        }

        string rawQuery = uri.Query;
        if (string.IsNullOrEmpty(rawQuery) || rawQuery == "?")
        {
            throw new ProtocolException("Pairing URI missing query parameters");
        }

        var query = ParseQuery(rawQuery.TrimStart('?'));
        if (!query.TryGetValue("v", out string? vStr) || !int.TryParse(vStr, out int version))
        {
            throw new ProtocolException("Pairing URI missing integer 'v'");
        }
        if (!query.TryGetValue("id", out string? deviceId) || string.IsNullOrWhiteSpace(deviceId))
        {
            throw new ProtocolException("Pairing URI missing 'id'");
        }
        query.TryGetValue("name", out string? deviceName);
        if (!query.TryGetValue("port", out string? portStr) || !int.TryParse(portStr, out int port))
        {
            throw new ProtocolException("Pairing URI missing integer 'port'");
        }
        if (!query.TryGetValue("secret", out string? secret) || string.IsNullOrWhiteSpace(secret))
        {
            throw new ProtocolException("Pairing URI missing 'secret'");
        }
        if (!query.TryGetValue("fp", out string? fp) || string.IsNullOrWhiteSpace(fp))
        {
            throw new ProtocolException("Pairing URI missing 'fp'");
        }

        query.TryGetValue("host", out string? host);
        var hosts = query.TryGetValue("hosts", out string? hostsStr) && !string.IsNullOrWhiteSpace(hostsStr)
            ? hostsStr.Split(',', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries).ToList()
            : new List<string>();

        string primaryHost = !string.IsNullOrWhiteSpace(host)
            ? host.Trim()
            : (hosts.FirstOrDefault() ?? string.Empty);
        if (string.IsNullOrWhiteSpace(primaryHost))
        {
            throw new ProtocolException("Pairing URI missing 'host'");
        }

        return new PairingPayload(
            deviceId: deviceId,
            deviceName: deviceName ?? "PC",
            host: primaryHost,
            port: port,
            secretBase64: secret,
            certFingerprintSha256: fp,
            hosts: hosts.Count > 0 ? hosts : [primaryHost],
            version: version);
    }

    private static Dictionary<string, string> ParseQuery(string rawQuery)
    {
        var map = new Dictionary<string, string>(StringComparer.Ordinal);
        foreach (string pair in rawQuery.Split('&', StringSplitOptions.RemoveEmptyEntries))
        {
            int eq = pair.IndexOf('=');
            if (eq <= 0) continue;
            string key = WebUtility.UrlDecode(pair[..eq]);
            string value = WebUtility.UrlDecode(pair[(eq + 1)..]);
            map[key] = value;
        }
        return map;
    }
}
