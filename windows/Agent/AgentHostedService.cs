using Microsoft.Extensions.Hosting;
using Microsoft.Extensions.Logging;
using PhonePeriph.Agent.Config;
using PhonePeriph.Agent.Features;
using PhonePeriph.Agent.Session;

namespace PhonePeriph.Agent;

public sealed class AgentHostedService : IHostedService
{
    private readonly AgentConfigStore _configStore;
    private readonly IFeatureRegistry _featureRegistry;
    private readonly ISession _session;
    private readonly ILogger<AgentHostedService> _logger;

    public AgentHostedService(
        AgentConfigStore configStore,
        IFeatureRegistry featureRegistry,
        ISession session,
        ILogger<AgentHostedService> logger)
    {
        _configStore = configStore;
        _featureRegistry = featureRegistry;
        _session = session;
        _logger = logger;
    }

    public async Task StartAsync(CancellationToken cancellationToken)
    {
        var config = await _configStore.LoadOrCreateAsync(cancellationToken).ConfigureAwait(false);
        _logger.LogInformation(
            "PhonePeriph Agent started (Stage=2B, NoNetworking=true, DeviceId={DeviceId}, Name={DeviceName})",
            config.DeviceId, config.DeviceName);

        await _featureRegistry.StartAllAsync(_session, cancellationToken).ConfigureAwait(false);
    }

    public async Task StopAsync(CancellationToken cancellationToken)
    {
        await _featureRegistry.StopAllAsync(cancellationToken).ConfigureAwait(false);
        _logger.LogInformation("PhonePeriph Agent stopped");
    }
}
