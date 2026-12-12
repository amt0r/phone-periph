using Microsoft.Extensions.Logging;
using PhonePeriph.Agent.Session;

namespace PhonePeriph.Agent.Features;

/// <summary>
/// Dummy 'echo' feature proving DI collection registration works in Stage 2B without networking or audio.
/// </summary>
public sealed class EchoFeature : IFeature
{
    public const string FeatureId = "echo";

    private readonly ILogger<EchoFeature> _logger;
    private FeatureState _state = FeatureState.Off;

    public EchoFeature(ILogger<EchoFeature> logger)
    {
        _logger = logger;
    }

    public string Id => FeatureId;
    public FeatureState State => _state;
    public event Action<FeatureState>? StateChanged;

    public Task StartAsync(ISession session, CancellationToken ct = default)
    {
        if (_state.Status == FeatureStatus.Active)
        {
            return Task.CompletedTask;
        }

        Transition(FeatureState.Starting);
        _logger.LogInformation("EchoFeature started with session={SessionId}", session.SessionId);
        Transition(FeatureState.Active);
        return Task.CompletedTask;
    }

    public Task MigrateSessionAsync(ISession session, CancellationToken ct = default)
    {
        if (_state.Status != FeatureStatus.Active)
        {
            return StartAsync(session, ct);
        }

        _logger.LogInformation("EchoFeature migrated to session={SessionId}", session.SessionId);
        return Task.CompletedTask;
    }

    public Task StopAsync(CancellationToken ct = default)
    {
        if (_state.Status == FeatureStatus.Off)
        {
            return Task.CompletedTask;
        }

        _logger.LogInformation("EchoFeature stopping");
        Transition(FeatureState.Off);
        return Task.CompletedTask;
    }

    private void Transition(FeatureState next)
    {
        var prev = _state;
        _state = next;
        _logger.LogInformation("Feature '{FeatureId}' state: {Previous} -> {Next}", Id, prev, next);
        StateChanged?.Invoke(next);
    }
}
