using Microsoft.Extensions.Logging;
using PhonePeriph.Agent.Config;

namespace PhonePeriph.Agent.Transport;

/// <summary>
/// Priority 2 resolver: returns the last successful endpoint stored in config.json
/// (plus any manually configured phoneHost fallback).
/// </summary>
public sealed class LastKnownResolver : IEndpointResolver
{
    public const string ResolverId = "last-known";

    private readonly AgentConfigStore _configStore;
    private readonly ILogger<LastKnownResolver> _logger;

    public LastKnownResolver(AgentConfigStore configStore, ILogger<LastKnownResolver> logger)
    {
        _configStore = configStore;
        _logger = logger;
    }

    public string Id => ResolverId;
    public int Priority => 2;
    public TimeSpan StartDelay => TimeSpan.FromMilliseconds(500);

    public async Task<IReadOnlyList<Endpoint>> ResolveAsync(string? preferredHost, CancellationToken ct = default)
    {
        var config = await _configStore.LoadOrCreateAsync(ct).ConfigureAwait(false);
        var endpoints = new List<Endpoint>();
        var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);

        void TryAdd(string? host, int port, string? deviceId)
        {
            string trimmed = host?.Trim() ?? string.Empty;
            if (string.IsNullOrEmpty(trimmed) || port <= 0) return;
            string key = $"{trimmed}:{port}";
            if (!seen.Add(key)) return;

            endpoints.Add(new Endpoint(
                Host: trimmed,
                Port: port,
                TransportId: TcpTransport.TransportId,
                ResolverId: Id,
                Priority: Priority,
                DeviceId: string.IsNullOrWhiteSpace(deviceId) ? null : deviceId));
        }

        TryAdd(config.LastKnownHost, config.LastKnownPort, config.LastKnownDeviceId);
        TryAdd(preferredHost, TcpTransport.DefaultPort, null);
        TryAdd(config.PhoneHost, TcpTransport.DefaultPort, null);

        if (endpoints.Count > 0)
        {
            _logger.LogDebug("LastKnownResolver candidate(s): {Endpoints}",
                string.Join(", ", endpoints.Select(e => $"{e.Host}:{e.Port}")));
        }

        return endpoints;
    }
}
