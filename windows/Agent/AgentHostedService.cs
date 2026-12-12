using Microsoft.Extensions.Hosting;
using Microsoft.Extensions.Logging;
using PhonePeriph.Agent.Config;
using PhonePeriph.Agent.Features;
using PhonePeriph.Agent.Session;

namespace PhonePeriph.Agent;

public sealed class AgentHostedService : IHostedService
{
    private readonly AgentConfigStore _configStore;
    private readonly FeatureOrchestrator _orchestrator;
    private readonly ConnectionManager _connectionManager;
    private readonly ILogger<AgentHostedService> _logger;

    public AgentHostedService(
        AgentConfigStore configStore,
        FeatureOrchestrator orchestrator,
        ConnectionManager connectionManager,
        ILogger<AgentHostedService> logger)
    {
        _configStore = configStore;
        _orchestrator = orchestrator;
        _connectionManager = connectionManager;
        _logger = logger;
    }

    public async Task StartAsync(CancellationToken cancellationToken)
    {
        var config = await _configStore.LoadOrCreateAsync(cancellationToken).ConfigureAwait(false);
        await _orchestrator.InitializeAsync(cancellationToken).ConfigureAwait(false);
        _logger.LogInformation(
            "PhonePeriph Agent started (Stage=8, DeviceId={DeviceId}, Name={DeviceName}, PhoneHost={PhoneHost}, LastKnown={LastKnown})",
            config.DeviceId,
            config.DeviceName,
            string.IsNullOrWhiteSpace(config.PhoneHost) ? "<unset>" : config.PhoneHost,
            string.IsNullOrWhiteSpace(config.LastKnownHost) ? "<unset>" : $"{config.LastKnownHost}:{config.LastKnownPort}");

        _connectionManager.Start();
    }

    public async Task StopAsync(CancellationToken cancellationToken)
    {
        await _connectionManager.StopAsync(cancellationToken).ConfigureAwait(false);
        _logger.LogInformation("PhonePeriph Agent stopped");
    }
}
