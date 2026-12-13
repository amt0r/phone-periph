using System.Security.Cryptography;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.Json.Serialization;
using Microsoft.Extensions.Logging;
using PhonePeriph.Protocol;

namespace PhonePeriph.Agent.Config;

public sealed class AgentPaths
{
    public string AppDataDir { get; }
    public string ConfigFilePath { get; }
    public string LogsDir { get; }
    public string CertPfxPath { get; }

    public AgentPaths(string? appDataDir = null)
    {
        AppDataDir = appDataDir ?? Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData),
            "PhonePeriph");
        ConfigFilePath = Path.Combine(AppDataDir, "config.json");
        LogsDir = Path.Combine(AppDataDir, "logs");
        CertPfxPath = Path.Combine(AppDataDir, "pc-cert.pfx");
    }
}

public sealed class AgentConfigModel
{
    [JsonPropertyName("deviceId")]
    public string DeviceId { get; set; } = string.Empty;

    [JsonPropertyName("deviceName")]
    public string DeviceName { get; set; } = string.Empty;

    [JsonPropertyName("secret")]
    public string Secret { get; set; } = string.Empty;

    [JsonPropertyName("phoneHost")]
    public string PhoneHost { get; set; } = string.Empty;

    [JsonPropertyName("lastKnownHost")]
    public string LastKnownHost { get; set; } = string.Empty;

    [JsonPropertyName("lastKnownPort")]
    public int LastKnownPort { get; set; } = Transport.TcpTransport.DefaultPort;

    [JsonPropertyName("lastKnownDeviceId")]
    public string LastKnownDeviceId { get; set; } = string.Empty;

    [JsonPropertyName("hasPairedPhone")]
    public bool HasPairedPhone { get; set; }

    [JsonPropertyName("lastPairedDeviceName")]
    public string LastPairedDeviceName { get; set; } = string.Empty;

    [JsonPropertyName("usbInterfacePatterns")]
    public List<string> UsbInterfacePatterns { get; set; } = ["RNDIS", "Remote NDIS", "Android", "USB Ethernet"];

    [JsonPropertyName("virtualMicDeviceName")]
    public string VirtualMicDeviceName { get; set; } = "CABLE Input";

    [JsonPropertyName("useWavFileSink")]
    public bool UseWavFileSink { get; set; }

    [JsonPropertyName("wavSinkOutputPath")]
    public string WavSinkOutputPath { get; set; } = string.Empty;

    [JsonPropertyName("listenPort")]
    public int ListenPort { get; set; } = ProtocolConstants.DefaultPcTlsPort;

    [JsonPropertyName("udpPort")]
    public int UdpPort { get; set; } = ProtocolConstants.DefaultUdpMediaPort;

    [JsonPropertyName("allowLegacyPlaintextOutbound")]
    public bool AllowLegacyPlaintextOutbound { get; set; }

    [JsonPropertyName("preferOpus")]
    public bool PreferOpus { get; set; } = true;

    [JsonPropertyName("preferUdpMedia")]
    public bool PreferUdpMedia { get; set; } = true;

    [JsonPropertyName("settings")]
    public JsonObject Settings { get; set; } = SettingsDocument.Default().ToStorageJsonObject();
}

public sealed class AgentConfigStore : ISettingsStore
{
    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        WriteIndented = true,
        Encoder = System.Text.Encodings.Web.JavaScriptEncoder.UnsafeRelaxedJsonEscaping
    };

    private readonly AgentPaths _paths;
    private readonly ILogger<AgentConfigStore> _logger;
    private readonly SemaphoreSlim _gate = new(1, 1);
    private AgentConfigModel? _cached;

    public AgentConfigStore(AgentPaths paths, ILogger<AgentConfigStore> logger)
    {
        _paths = paths;
        _logger = logger;
    }

    /// <summary>
    /// Populated only during the first-run session when a new 32-byte secret is generated.
    /// Null on subsequent launches so the secret is only surfaced once for copying.
    /// </summary>
    public string? FirstRunSecret { get; private set; }

    public event Action<SettingsSnapshot>? SettingsChanged;
    public event Action<SettingsDocument>? SharedSettingsChanged;
    public event Action<AgentConfigModel>? ConfigChanged;

    public async Task<AgentConfigModel> LoadOrCreateAsync(CancellationToken ct = default)
    {
        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            if (_cached is not null)
            {
                return _cached;
            }

            Directory.CreateDirectory(_paths.AppDataDir);

            AgentConfigModel config;
            bool createdOrUpdated = false;

            if (File.Exists(_paths.ConfigFilePath))
            {
                var raw = await File.ReadAllTextAsync(_paths.ConfigFilePath, ct).ConfigureAwait(false);
                config = JsonSerializer.Deserialize<AgentConfigModel>(raw, JsonOptions) ?? new AgentConfigModel();
            }
            else
            {
                config = new AgentConfigModel();
                createdOrUpdated = true;
            }

            if (string.IsNullOrWhiteSpace(config.DeviceId))
            {
                config.DeviceId = Guid.NewGuid().ToString("D");
                createdOrUpdated = true;
            }

            if (string.IsNullOrWhiteSpace(config.DeviceName))
            {
                config.DeviceName = Environment.MachineName;
                createdOrUpdated = true;
            }

            if (string.IsNullOrWhiteSpace(config.Secret))
            {
                config.Secret = Convert.ToBase64String(RandomNumberGenerator.GetBytes(32));
                FirstRunSecret = config.Secret;
                createdOrUpdated = true;
                _logger.LogInformation("Generated new 32-byte base64 secret on first run (len={Length})", config.Secret.Length);
            }

            config.PhoneHost ??= string.Empty;
            config.LastKnownHost ??= string.Empty;
            config.LastKnownDeviceId ??= string.Empty;
            config.LastPairedDeviceName ??= string.Empty;
            if (!config.HasPairedPhone && !string.IsNullOrWhiteSpace(config.LastKnownDeviceId))
            {
                config.HasPairedPhone = true;
                createdOrUpdated = true;
            }
            if (config.LastKnownPort <= 0)
            {
                config.LastKnownPort = Transport.TcpTransport.DefaultPort;
                createdOrUpdated = true;
            }
            if (config.ListenPort is <= 0 or > 65535)
            {
                config.ListenPort = ProtocolConstants.DefaultPcTlsPort;
                createdOrUpdated = true;
            }
            if (config.UdpPort is <= 0 or > 65535)
            {
                config.UdpPort = ProtocolConstants.DefaultUdpMediaPort;
                createdOrUpdated = true;
            }
            if (config.UsbInterfacePatterns is null || config.UsbInterfacePatterns.Count == 0)
            {
                config.UsbInterfacePatterns = ["RNDIS", "Remote NDIS", "Android", "USB Ethernet"];
                createdOrUpdated = true;
            }
            config.VirtualMicDeviceName = string.IsNullOrWhiteSpace(config.VirtualMicDeviceName)
                ? "CABLE Input"
                : config.VirtualMicDeviceName;
            config.WavSinkOutputPath ??= string.Empty;
            config.Settings ??= SettingsDocument.Default().ToStorageJsonObject();
            var normalizedSettings = SettingsDocument.FromStorageJsonObject(config.Settings);
            var normalizedSettingsJson = normalizedSettings.ToStorageJsonObject();
            if (!SettingsSync.JsonEquals(config.Settings, normalizedSettingsJson))
            {
                config.Settings = normalizedSettingsJson;
                createdOrUpdated = true;
            }

            if (createdOrUpdated)
            {
                await WriteConfigInternalAsync(config, ct).ConfigureAwait(false);
                _logger.LogInformation("Saved config.json at {Path} (deviceId={DeviceId}, deviceName={DeviceName})",
                    _paths.ConfigFilePath, config.DeviceId, config.DeviceName);
            }
            else
            {
                _logger.LogInformation("Loaded config.json from {Path} (deviceId={DeviceId}, deviceName={DeviceName}, settingsVersion={Version})",
                    _paths.ConfigFilePath, config.DeviceId, config.DeviceName, normalizedSettings.Version);
            }

            _cached = config;
            return config;
        }
        finally
        {
            _gate.Release();
        }
    }

    public async Task<SettingsSnapshot> GetSettingsAsync(CancellationToken ct = default)
    {
        var shared = await GetSharedSettingsAsync(ct).ConfigureAwait(false);
        return new SettingsSnapshot(shared.Version, shared.ContentDoc);
    }

    public async Task SaveSettingsAsync(long version, JsonObject doc, CancellationToken ct = default)
    {
        var config = await LoadOrCreateAsync(ct).ConfigureAwait(false);
        var shared = new SettingsDocument(version, config.DeviceId, SettingsDocument.NormalizeContentDoc(doc));
        await SaveSharedSettingsAsync(shared, ct).ConfigureAwait(false);
    }

    public async Task<SettingsDocument> GetSharedSettingsAsync(CancellationToken ct = default)
    {
        var config = await LoadOrCreateAsync(ct).ConfigureAwait(false);
        return SettingsDocument.FromStorageJsonObject(config.Settings);
    }

    public async Task SaveSharedSettingsAsync(SettingsDocument document, CancellationToken ct = default)
    {
        ArgumentNullException.ThrowIfNull(document);
        SettingsDocument normalized = new(
            document.Version,
            document.UpdatedBy,
            SettingsDocument.NormalizeContentDoc(document.ContentDoc));

        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            var config = _cached ?? new AgentConfigModel();
            config.Settings = normalized.ToStorageJsonObject();
            await WriteConfigInternalAsync(config, ct).ConfigureAwait(false);
            _cached = config;
            _logger.LogInformation("Updated settings in config.json (version={Version}, updatedBy={UpdatedBy})",
                normalized.Version, normalized.UpdatedBy);
        }
        finally
        {
            _gate.Release();
        }

        SharedSettingsChanged?.Invoke(normalized);
        SettingsChanged?.Invoke(new SettingsSnapshot(normalized.Version, normalized.ContentDoc));
    }

    public async Task SaveLastKnownEndpointAsync(
        string host,
        int port,
        string? deviceId,
        string? peerName = null,
        CancellationToken ct = default)
    {
        if (string.IsNullOrWhiteSpace(host) || port <= 0) return;

        AgentConfigModel? updatedSnapshot = null;
        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            var config = _cached ?? new AgentConfigModel();
            string normalizedHost = host.Trim();
            string normalizedDeviceId = deviceId?.Trim() ?? string.Empty;
            string normalizedPeerName = peerName?.Trim() ?? string.Empty;

            bool pairedChanged = !config.HasPairedPhone ||
                (!string.IsNullOrEmpty(normalizedPeerName) &&
                 !string.Equals(config.LastPairedDeviceName, normalizedPeerName, StringComparison.Ordinal));

            if (!pairedChanged &&
                string.Equals(config.LastKnownHost, normalizedHost, StringComparison.OrdinalIgnoreCase) &&
                config.LastKnownPort == port &&
                (string.IsNullOrEmpty(normalizedDeviceId) ||
                 string.Equals(config.LastKnownDeviceId, normalizedDeviceId, StringComparison.Ordinal)))
            {
                return;
            }

            config.LastKnownHost = normalizedHost;
            config.LastKnownPort = port;
            if (!string.IsNullOrEmpty(normalizedDeviceId))
            {
                config.LastKnownDeviceId = normalizedDeviceId;
            }
            config.HasPairedPhone = true;
            if (!string.IsNullOrEmpty(normalizedPeerName))
            {
                config.LastPairedDeviceName = normalizedPeerName;
            }

            await WriteConfigInternalAsync(config, ct).ConfigureAwait(false);
            _cached = config;
            updatedSnapshot = config;
            _logger.LogInformation("Saved last-known endpoint {Host}:{Port} (deviceId={DeviceId})",
                config.LastKnownHost, config.LastKnownPort,
                string.IsNullOrEmpty(config.LastKnownDeviceId) ? "<none>" : config.LastKnownDeviceId);
        }
        finally
        {
            _gate.Release();
        }

        if (updatedSnapshot is not null)
        {
            ConfigChanged?.Invoke(updatedSnapshot);
        }
    }

    public async Task SetVirtualMicSinkOptionsAsync(
        bool useWavFileSink,
        string virtualMicDeviceName,
        CancellationToken ct = default)
    {
        AgentConfigModel? updatedSnapshot = null;
        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            var config = _cached ?? new AgentConfigModel();
            string normalizedName = string.IsNullOrWhiteSpace(virtualMicDeviceName)
                ? "CABLE Input"
                : virtualMicDeviceName.Trim();
            if (config.UseWavFileSink == useWavFileSink &&
                string.Equals(config.VirtualMicDeviceName, normalizedName, StringComparison.Ordinal))
            {
                return;
            }

            config.UseWavFileSink = useWavFileSink;
            config.VirtualMicDeviceName = normalizedName;
            await WriteConfigInternalAsync(config, ct).ConfigureAwait(false);
            _cached = config;
            updatedSnapshot = config;
            _logger.LogInformation(
                "Updated virtual mic sink options: useWavFileSink={UseWav} device='{DeviceName}'",
                useWavFileSink,
                normalizedName);
        }
        finally
        {
            _gate.Release();
        }

        if (updatedSnapshot is not null)
        {
            ConfigChanged?.Invoke(updatedSnapshot);
        }
    }

    public async Task<AgentConfigModel> RegenerateSecretAsync(CancellationToken ct = default)
    {
        AgentConfigModel result;
        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            var config = _cached ?? new AgentConfigModel();
            config.Secret = Convert.ToBase64String(RandomNumberGenerator.GetBytes(32));
            config.HasPairedPhone = false;
            config.LastPairedDeviceName = string.Empty;
            config.LastKnownDeviceId = string.Empty;
            FirstRunSecret = null;
            await WriteConfigInternalAsync(config, ct).ConfigureAwait(false);
            _cached = config;
            result = config;
            _logger.LogInformation("Regenerated 32-byte base64 pairing secret");
        }
        finally
        {
            _gate.Release();
        }

        ConfigChanged?.Invoke(result);
        return result;
    }

    private async Task WriteConfigInternalAsync(AgentConfigModel config, CancellationToken ct)
    {
        Directory.CreateDirectory(_paths.AppDataDir);
        var json = JsonSerializer.Serialize(config, JsonOptions);
        var tempPath = _paths.ConfigFilePath + ".tmp";
        await File.WriteAllTextAsync(tempPath, json, ct).ConfigureAwait(false);
        File.Move(tempPath, _paths.ConfigFilePath, overwrite: true);
    }
}
