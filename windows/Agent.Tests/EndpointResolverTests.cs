using System.Net;
using System.Net.Sockets;
using Microsoft.Extensions.Logging.Abstractions;
using PhonePeriph.Agent.Config;
using PhonePeriph.Agent.Transport;
using Xunit;

namespace PhonePeriph.Agent.Tests;

public sealed class EndpointResolverTests : IDisposable
{
    private readonly string _tempDir;

    public EndpointResolverTests()
    {
        _tempDir = Path.Combine(Path.GetTempPath(), "PhonePeriph.ResolverTests", Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(_tempDir);
    }

    public void Dispose()
    {
        if (Directory.Exists(_tempDir))
        {
            Directory.Delete(_tempDir, recursive: true);
        }
    }

    [Fact]
    public async Task UsbTetherResolver_MatchesConfigurablePatterns_SkipsDownAndUnreachable()
    {
        var paths = new AgentPaths(_tempDir);
        var store = new AgentConfigStore(paths, NullLogger<AgentConfigStore>.Instance);
        var cfg = await store.LoadOrCreateAsync();
        cfg.UsbInterfacePatterns.Add("CustomPixelTether");

        var snapshots = new List<NetworkInterfaceSnapshot>
        {
            new("Ethernet", "Intel(R) Ethernet Controller", IsUp: true, IsLoopback: false, ["192.168.1.1"]),
            new("Ethernet 2", "Remote NDIS based Internet Sharing Device", IsUp: true, IsLoopback: false, ["10.245.127.5"]),
            new("Ethernet 3", "Android USB Ethernet/RNDIS", IsUp: false, IsLoopback: false, ["10.99.0.1"]),
            new("Ethernet 4", "CustomPixelTether Adapter", IsUp: true, IsLoopback: false, ["10.245.128.9"]),
            new("Loopback", "Loopback Pseudo-Interface 1", IsUp: true, IsLoopback: true, ["127.0.0.1"])
        };

        var probed = new List<(string Host, int Port, int TimeoutMs)>();
        var resolver = new UsbTetherResolver(
            store,
            NullLogger<UsbTetherResolver>.Instance,
            interfaceProvider: () => snapshots,
            tcpProbe: (host, port, timeoutMs, _) =>
            {
                lock (probed) probed.Add((host, port, timeoutMs));
                return Task.FromResult(host == "10.245.127.5");
            });

        var endpoints = await resolver.ResolveAsync(preferredHost: null);

        Assert.Single(endpoints);
        Assert.Equal("10.245.127.5", endpoints[0].Host);
        Assert.Equal(TcpTransport.DefaultPort, endpoints[0].Port);
        Assert.Equal(UsbTetherResolver.TransportId, endpoints[0].TransportId);
        Assert.Equal(1, endpoints[0].Priority);

        Assert.Equal(2, probed.Count);
        Assert.All(probed, p =>
        {
            Assert.Equal(TcpTransport.DefaultPort, p.Port);
            Assert.Equal(UsbTetherResolver.ProbeTimeoutMs, p.TimeoutMs);
        });
    }

    [Fact]
    public async Task UsbTetherResolver_ProbeTcpPortAsync_RespectsTimeoutOnUnreachablePort()
    {
        using var listener = new TcpListener(IPAddress.Loopback, 0);
        listener.Start();
        int openPort = ((IPEndPoint)listener.LocalEndpoint).Port;

        bool openOk = await UsbTetherResolver.ProbeTcpPortAsync("127.0.0.1", openPort, 300, CancellationToken.None);
        Assert.True(openOk);

        listener.Stop();
        bool closedOk = await UsbTetherResolver.ProbeTcpPortAsync("127.0.0.1", openPort, 300, CancellationToken.None);
        Assert.False(closedOk);
    }

    [Fact]
    public async Task LastKnownResolver_ReturnsSavedEndpointAndPhoneHost_Deduplicated()
    {
        var paths = new AgentPaths(_tempDir);
        var store = new AgentConfigStore(paths, NullLogger<AgentConfigStore>.Instance);
        await store.LoadOrCreateAsync();
        await store.SaveLastKnownEndpointAsync("192.168.0.104", 47800, "phone-op11-01");

        var resolver = new LastKnownResolver(store, NullLogger<LastKnownResolver>.Instance);
        var endpoints = await resolver.ResolveAsync(preferredHost: "192.168.0.104");

        Assert.Single(endpoints);
        Assert.Equal("192.168.0.104", endpoints[0].Host);
        Assert.Equal(47800, endpoints[0].Port);
        Assert.Equal("phone-op11-01", endpoints[0].DeviceId);
        Assert.Equal(2, resolver.Priority);
        Assert.Equal(TimeSpan.FromMilliseconds(500), resolver.StartDelay);
    }

    [Fact]
    public void MdnsResolver_ExtractTxtValue_ReadsDeviceIdCaseInsensitively()
    {
        var props = new List<IReadOnlyDictionary<string, string>>
        {
            new Dictionary<string, string> { ["v"] = "1" },
            new Dictionary<string, string> { ["DeviceId"] = "op11-uuid-123" }
        };

        string? deviceId = MdnsResolver.ExtractTxtValue(props, "deviceId");
        Assert.Equal("op11-uuid-123", deviceId);
        Assert.Null(MdnsResolver.ExtractTxtValue(props, "missing"));
    }
}
