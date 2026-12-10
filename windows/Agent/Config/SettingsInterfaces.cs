using System.Text.Json.Nodes;

namespace PhonePeriph.Agent.Config;

public sealed record SettingsSnapshot(long Version, JsonObject Doc);

/// <summary>
/// Extension seam for shared/local application settings synchronized with protocol `Settings` messages.
/// </summary>
public interface ISettingsStore
{
    event Action<SettingsSnapshot>? SettingsChanged;

    Task<SettingsSnapshot> GetSettingsAsync(CancellationToken ct = default);
    Task SaveSettingsAsync(long version, JsonObject doc, CancellationToken ct = default);
}
