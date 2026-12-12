using System.Net;
using System.Net.Sockets;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;
using Zeroconf;

namespace PhonePeriph.Agent.Transport;

/// <summary>
/// Priority 3 resolver: discovers PhonePeriph peers advertised on mDNS (`_phoneperiph._tcp.local.`)
/// and extracts `deviceId` from the DNS-SD TXT record.
/// </summary>
public sealed class MdnsResolver : IEndpointResolver
{
    public const string ResolverId = "mdns";
    public const string TransportId = "tcp-mdns";
    public const string ServiceType = "_phoneperiph._tcp.local.";
    private static readonly TimeSpan DefaultScanTime = TimeSpan.FromSeconds(2);

    private readonly ILogger<MdnsResolver> _logger;
    private readonly Func<TimeSpan, CancellationToken, Task<IReadOnlyList<Endpoint>>>? _queryOverride;

    [ActivatorUtilitiesConstructor]
    public MdnsResolver(ILogger<MdnsResolver> logger)
        : this(logger, null)
    {
    }

    internal MdnsResolver(
        ILogger<MdnsResolver> logger,
        Func<TimeSpan, CancellationToken, Task<IReadOnlyList<Endpoint>>>? queryOverride)
    {
        _logger = logger;
        _queryOverride = queryOverride;
    }

    public string Id => ResolverId;
    public int Priority => 3;
    public TimeSpan StartDelay => TimeSpan.FromMilliseconds(500);

    public async Task<IReadOnlyList<Endpoint>> ResolveAsync(string? preferredHost, CancellationToken ct = default)
    {
        if (_queryOverride is not null)
        {
            return await _queryOverride(DefaultScanTime, ct).ConfigureAwait(false);
        }

        try
        {
            IReadOnlyList<IZeroconfHost> hosts = await ZeroconfResolver.ResolveAsync(
                ServiceType,
                scanTime: DefaultScanTime,
                retries: 1,
                retryDelayMilliseconds: 500,
                cancellationToken: ct).ConfigureAwait(false);

            var endpoints = new List<Endpoint>();
            var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);

            foreach (var host in hosts)
            {
                var matchingServices = host.Services
                    .Where(kvp =>
                        kvp.Key.Contains("_phoneperiph._tcp", StringComparison.OrdinalIgnoreCase) ||
                        kvp.Value.Name.Contains("_phoneperiph._tcp", StringComparison.OrdinalIgnoreCase))
                    .Select(kvp => kvp.Value)
                    .ToList();

                if (matchingServices.Count == 0 && host.Services.Count > 0)
                {
                    matchingServices.AddRange(host.Services.Values);
                }

                var ipv4Addresses = host.IPAddresses
                    .Where(IsUsableIpv4)
                    .ToList();
                if (ipv4Addresses.Count == 0 && IsUsableIpv4(host.IPAddress))
                {
                    ipv4Addresses.Add(host.IPAddress);
                }

                foreach (var service in matchingServices)
                {
                    int port = service.Port > 0 ? service.Port : TcpTransport.DefaultPort;
                    string? deviceId = ExtractTxtValue(service.Properties, "deviceId");

                    foreach (var ip in ipv4Addresses)
                    {
                        string key = $"{ip}:{port}";
                        if (!seen.Add(key)) continue;

                        endpoints.Add(new Endpoint(
                            Host: ip,
                            Port: port,
                            TransportId: TransportId,
                            ResolverId: Id,
                            Priority: Priority,
                            DeviceId: deviceId));
                    }
                }
            }

            if (endpoints.Count > 0)
            {
                _logger.LogInformation("MdnsResolver discovered {Count} endpoint(s): {Endpoints}",
                    endpoints.Count,
                    string.Join(", ", endpoints.Select(e => $"{e.Host}:{e.Port}(deviceId={e.DeviceId ?? "?"})")));
            }
            return endpoints;
        }
        catch (OperationCanceledException)
        {
            return [];
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "MdnsResolver scan failed");
            return [];
        }
    }

    internal static string? ExtractTxtValue(IReadOnlyList<IReadOnlyDictionary<string, string>> properties, string key)
    {
        if (properties is null) return null;
        foreach (var dict in properties)
        {
            if (dict is null) continue;
            foreach (var kvp in dict)
            {
                if (string.Equals(kvp.Key, key, StringComparison.OrdinalIgnoreCase) &&
                    !string.IsNullOrWhiteSpace(kvp.Value))
                {
                    return kvp.Value.Trim();
                }
            }
        }
        return null;
    }

    private static bool IsUsableIpv4(string? ip)
    {
        if (string.IsNullOrWhiteSpace(ip)) return false;
        if (!IPAddress.TryParse(ip, out var parsed)) return false;
        return parsed.AddressFamily == AddressFamily.InterNetwork &&
               !IPAddress.IsLoopback(parsed) &&
               !IPAddress.Any.Equals(parsed);
    }
}
