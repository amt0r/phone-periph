using System.Security.Cryptography;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.Json.Serialization;
using Microsoft.Extensions.Logging;

namespace PhonePeriph.Agent.Config;

public sealed class AgentPaths
{
    public string AppDataDir { get; }
    public string ConfigFilePath { get; }
    public string LogsDir { get; }

    public AgentPaths(string? appDataDir = null)
    {
        AppDataDir = appDataDir ?? Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData),
            "PhonePeriph");
        ConfigFilePath = Path.Combine(AppDataDir, "config.json");
        LogsDir = Path.Combine(AppDataDir, "logs");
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

    [JsonPropertyName("virtualMicDeviceName")]
    public string VirtualMicDeviceName { get; set; } = "CABLE Input";

    [JsonPropertyName("useWavFileSink")]
    public bool UseWavFileSink { get; set; }

    [JsonPropertyName("wavSinkOutputPath")]
    public string WavSinkOutputPath { get; set; } = string.Empty;

    [JsonPropertyName("settings")]
    public SettingsSection Settings { get; set; } = new();
}

public sealed class SettingsSection
{
    [JsonPropertyName("version")]
    public long Version { get; set; } = 1;

    [JsonPropertyName("doc")]
    public JsonObject Doc { get; set; } = new();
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
            config.VirtualMicDeviceName = string.IsNullOrWhiteSpace(config.VirtualMicDeviceName)
                ? "CABLE Input"
                : config.VirtualMicDeviceName;
            config.WavSinkOutputPath ??= string.Empty;
            config.Settings ??= new SettingsSection();
            config.Settings.Doc ??= new JsonObject();
            if (config.Settings.Version < 1)
            {
                config.Settings.Version = 1;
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
                    _paths.ConfigFilePath, config.DeviceId, config.DeviceName, config.Settings.Version);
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
        var config = await LoadOrCreateAsync(ct).ConfigureAwait(false);
        return new SettingsSnapshot(config.Settings.Version, (JsonObject)config.Settings.Doc.DeepClone());
    }

    public async Task SaveSettingsAsync(long version, JsonObject doc, CancellationToken ct = default)
    {
        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            var config = _cached ?? new AgentConfigModel();
            config.Settings = new SettingsSection
            {
                Version = version,
                Doc = (JsonObject)doc.DeepClone()
            };
            await WriteConfigInternalAsync(config, ct).ConfigureAwait(false);
            _cached = config;
            _logger.LogInformation("Updated settings in config.json (version={Version})", version);
        }
        finally
        {
            _gate.Release();
        }

        SettingsChanged?.Invoke(new SettingsSnapshot(version, (JsonObject)doc.DeepClone()));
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
