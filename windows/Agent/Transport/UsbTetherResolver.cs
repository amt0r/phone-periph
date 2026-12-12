using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;
using PhonePeriph.Agent.Config;

namespace PhonePeriph.Agent.Transport;

public sealed record NetworkInterfaceSnapshot(
    string Name,
    string Description,
    bool IsUp,
    bool IsLoopback,
    IReadOnlyList<string> Ipv4Gateways,
    IReadOnlyList<string>? Ipv4Addresses = null);

/// <summary>
/// Priority 1 resolver: enumerates UP network adapters whose description or name matches
/// configurable USB tethering patterns (RNDIS / Remote NDIS / Android / USB Ethernet),
/// extracts their IPv4 gateway address, and probes port 47800 with a 300 ms timeout.
/// </summary>
public sealed class UsbTetherResolver : IEndpointResolver
{
    public const string ResolverId = "usb-tether";
    public const string TransportId = "tcp-usb";
    public const int ProbeTimeoutMs = 300;

    private readonly AgentConfigStore _configStore;
    private readonly ILogger<UsbTetherResolver> _logger;
    private readonly Func<IReadOnlyList<NetworkInterfaceSnapshot>> _interfaceProvider;
    private readonly Func<string, int, int, CancellationToken, Task<bool>> _tcpProbe;

    [ActivatorUtilitiesConstructor]
    public UsbTetherResolver(AgentConfigStore configStore, ILogger<UsbTetherResolver> logger)
        : this(configStore, logger, null, null)
    {
    }

    internal UsbTetherResolver(
        AgentConfigStore configStore,
        ILogger<UsbTetherResolver> logger,
        Func<IReadOnlyList<NetworkInterfaceSnapshot>>? interfaceProvider = null,
        Func<string, int, int, CancellationToken, Task<bool>>? tcpProbe = null)
    {
        _configStore = configStore;
        _logger = logger;
        _interfaceProvider = interfaceProvider ?? EnumerateSystemInterfaces;
        _tcpProbe = tcpProbe ?? ProbeTcpPortAsync;
    }

    public string Id => ResolverId;
    public int Priority => 1;
    public TimeSpan StartDelay => TimeSpan.Zero;

    public async Task<IReadOnlyList<Endpoint>> ResolveAsync(string? preferredHost, CancellationToken ct = default)
    {
        var config = await _configStore.LoadOrCreateAsync(ct).ConfigureAwait(false);
        var patterns = config.UsbInterfacePatterns;
        if (patterns.Count == 0)
        {
            return [];
        }

        IReadOnlyList<NetworkInterfaceSnapshot> snapshots;
        try
        {
            snapshots = _interfaceProvider();
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "UsbTetherResolver failed enumerating network interfaces");
            return [];
        }

        var candidateGateways = new List<(string GatewayIp, string AdapterName)>();
        var seenIps = new HashSet<string>(StringComparer.OrdinalIgnoreCase);

        foreach (var nic in snapshots)
        {
            if (!nic.IsUp || nic.IsLoopback) continue;
            if (!MatchesPattern(nic.Description, patterns) && !MatchesPattern(nic.Name, patterns))
            {
                continue;
            }

            foreach (var gw in nic.Ipv4Gateways)
            {
                if (string.IsNullOrWhiteSpace(gw)) continue;
                if (seenIps.Add(gw))
                {
                    candidateGateways.Add((gw, nic.Name));
                }
            }
        }

        if (candidateGateways.Count == 0)
        {
            return [];
        }

        var probeTasks = candidateGateways.Select(async candidate =>
        {
            bool reachable = await _tcpProbe(candidate.GatewayIp, TcpTransport.DefaultPort, ProbeTimeoutMs, ct)
                .ConfigureAwait(false);
            if (!reachable)
            {
                _logger.LogDebug(
                    "UsbTetherResolver probe timed out/refused on {Adapter} gateway {Gateway}:{Port}",
                    candidate.AdapterName, candidate.GatewayIp, TcpTransport.DefaultPort);
                return null;
            }

            _logger.LogInformation(
                "UsbTetherResolver found reachable phone endpoint {Gateway}:{Port} via '{Adapter}'",
                candidate.GatewayIp, TcpTransport.DefaultPort, candidate.AdapterName);
            return new Endpoint(
                Host: candidate.GatewayIp,
                Port: TcpTransport.DefaultPort,
                TransportId: TransportId,
                ResolverId: Id,
                Priority: Priority);
        });

        var results = await Task.WhenAll(probeTasks).ConfigureAwait(false);
        return results.Where(e => e is not null).Cast<Endpoint>().ToList();
    }

    private static bool MatchesPattern(string text, IReadOnlyList<string> patterns)
    {
        if (string.IsNullOrWhiteSpace(text)) return false;
        foreach (var pattern in patterns)
        {
            if (!string.IsNullOrWhiteSpace(pattern) &&
                text.Contains(pattern, StringComparison.OrdinalIgnoreCase))
            {
                return true;
            }
        }
        return false;
    }

    internal static IReadOnlyList<NetworkInterfaceSnapshot> EnumerateSystemInterfaces()
    {
        var list = new List<NetworkInterfaceSnapshot>();
        foreach (var nic in NetworkInterface.GetAllNetworkInterfaces())
        {
            bool isUp = nic.OperationalStatus == OperationalStatus.Up;
            bool isLoopback = nic.NetworkInterfaceType == NetworkInterfaceType.Loopback;
            if (!isUp || isLoopback) continue;

            var gateways = new List<string>();
            var unicasts = new List<string>();
            try
            {
                var ipProps = nic.GetIPProperties();
                foreach (var gw in ipProps.GatewayAddresses)
                {
                    var addr = gw.Address;
                    if (addr.AddressFamily == AddressFamily.InterNetwork &&
                        !IPAddress.Any.Equals(addr) &&
                        !IPAddress.Loopback.Equals(addr))
                    {
                        gateways.Add(addr.ToString());
                    }
                }
                foreach (var uni in ipProps.UnicastAddresses)
                {
                    var addr = uni.Address;
                    if (addr.AddressFamily == AddressFamily.InterNetwork &&
                        !IPAddress.Any.Equals(addr) &&
                        !IPAddress.Loopback.Equals(addr))
                    {
                        unicasts.Add(addr.ToString());
                    }
                }
            }
            catch
            {
                // Ignore interfaces that reject IP property queries during transitions.
            }

            list.Add(new NetworkInterfaceSnapshot(
                Name: nic.Name,
                Description: nic.Description,
                IsUp: isUp,
                IsLoopback: isLoopback,
                Ipv4Gateways: gateways,
                Ipv4Addresses: unicasts));
        }
        return list;
    }

    internal static async Task<bool> ProbeTcpPortAsync(string host, int port, int timeoutMs, CancellationToken ct)
    {
        using var client = new TcpClient();
        using var timeoutCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        timeoutCts.CancelAfter(timeoutMs);
        try
        {
            await client.ConnectAsync(host, port, timeoutCts.Token).ConfigureAwait(false);
            return client.Connected;
        }
        catch
        {
            return false;
        }
    }
}
