using System.Collections.Concurrent;
using Microsoft.Extensions.Logging;
using PhonePeriph.Agent.Session;

namespace PhonePeriph.Agent.Features;

public enum UserActionReason
{
    PERMISSION,
    MEDIA_PROJECTION_CONSENT,
    START_FROM_FOREGROUND
}

public enum FeatureStatus
{
    Off,
    Starting,
    Active,
    NeedsUserAction,
    Error
}

public sealed record FeatureState(FeatureStatus Status, string? Detail = null)
{
    public static FeatureState Off { get; } = new(FeatureStatus.Off);
    public static FeatureState Starting { get; } = new(FeatureStatus.Starting);
    public static FeatureState Active { get; } = new(FeatureStatus.Active);
    public static FeatureState NeedsUserAction(string reason) => new(FeatureStatus.NeedsUserAction, reason);
    public static FeatureState NeedsUserAction(UserActionReason reason) => new(FeatureStatus.NeedsUserAction, reason.ToString());
    public static FeatureState Error(string message) => new(FeatureStatus.Error, message);

    public override string ToString() => Detail is null ? Status.ToString() : $"{Status}({Detail})";
}

public static class FeatureStateWireCodec
{
    public static (string State, string? Detail) ToWire(FeatureState state) => state.Status switch
    {
        FeatureStatus.Off => ("stopped", null),
        FeatureStatus.Starting => ("starting", null),
        FeatureStatus.Active => ("running", null),
        FeatureStatus.NeedsUserAction => ("needs_user_action", state.Detail),
        FeatureStatus.Error => ("error", state.Detail),
        _ => ("error", "unknown_state"),
    };

    public static FeatureState FromWire(string state, string? detail) =>
        (state ?? string.Empty).ToLowerInvariant() switch
        {
            "stopped" or "off" => FeatureState.Off,
            "starting" => FeatureState.Starting,
            "running" or "active" => FeatureState.Active,
            "needs_user_action" => FeatureState.NeedsUserAction(
                string.IsNullOrWhiteSpace(detail) ? "MEDIA_PROJECTION_CONSENT" : detail),
            "error" => FeatureState.Error(string.IsNullOrWhiteSpace(detail) ? "unknown_error" : detail),
            _ => FeatureState.Error($"unknown_state:{state}"),
        };
}

public interface IFeature
{
    string Id { get; }
    FeatureState State { get; }
    event Action<FeatureState>? StateChanged;

    Task StartAsync(ISession session, CancellationToken ct = default);
    Task MigrateSessionAsync(ISession session, CancellationToken ct = default) => StartAsync(session, ct);
    Task StopAsync(CancellationToken ct = default);
}

public interface IFeatureRegistry
{
    IReadOnlyDictionary<string, IFeature> Features { get; }
    IReadOnlyDictionary<string, FeatureState> States { get; }
    event Action<string, FeatureState>? FeatureStateChanged;

    IFeature? Get(string id);
    Task StartAllAsync(ISession session, CancellationToken ct = default);
    Task MigrateAllAsync(ISession session, CancellationToken ct = default);
    Task StopAllAsync(CancellationToken ct = default);
}

public sealed class FeatureRegistry : IFeatureRegistry
{
    private readonly ILogger<FeatureRegistry> _logger;
    private readonly Dictionary<string, IFeature> _features;
    private readonly ConcurrentDictionary<string, FeatureState> _states = new(StringComparer.Ordinal);

    public FeatureRegistry(IEnumerable<IFeature> features, ILogger<FeatureRegistry> logger)
    {
        _logger = logger;
        _features = new Dictionary<string, IFeature>(StringComparer.Ordinal);

        foreach (var feature in features)
        {
            if (!_features.TryAdd(feature.Id, feature))
            {
                throw new InvalidOperationException($"Duplicate feature id '{feature.Id}' registered in DI.");
            }

            _states[feature.Id] = feature.State;
            feature.StateChanged += nextState =>
            {
                _states[feature.Id] = nextState;
                FeatureStateChanged?.Invoke(feature.Id, nextState);
            };
        }

        var keys = string.Join(", ", _features.Keys.OrderBy(k => k, StringComparer.Ordinal));
        _logger.LogInformation("Registered {Count} feature(s) via DI: [{Features}]", _features.Count, keys);
    }

    public IReadOnlyDictionary<string, IFeature> Features => _features;
    public IReadOnlyDictionary<string, FeatureState> States => _states;
    public event Action<string, FeatureState>? FeatureStateChanged;

    public IFeature? Get(string id) => _features.GetValueOrDefault(id);

    public async Task StartAllAsync(ISession session, CancellationToken ct = default)
    {
        foreach (var feature in _features.Values)
        {
            _logger.LogInformation("Starting feature '{FeatureId}' (session={SessionId})", feature.Id, session.SessionId);
            await feature.StartAsync(session, ct).ConfigureAwait(false);
        }
    }

    public async Task MigrateAllAsync(ISession session, CancellationToken ct = default)
    {
        foreach (var feature in _features.Values)
        {
            _logger.LogInformation("Migrating feature '{FeatureId}' to session={SessionId}", feature.Id, session.SessionId);
            await feature.MigrateSessionAsync(session, ct).ConfigureAwait(false);
        }
    }

    public async Task StopAllAsync(CancellationToken ct = default)
    {
        foreach (var feature in _features.Values)
        {
            _logger.LogInformation("Stopping feature '{FeatureId}'", feature.Id);
            await feature.StopAsync(ct).ConfigureAwait(false);
        }
    }
}
