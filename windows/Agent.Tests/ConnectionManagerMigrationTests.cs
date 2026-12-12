using System.Collections.Concurrent;
using System.Threading.Channels;
using Microsoft.Extensions.Logging.Abstractions;
using PhonePeriph.Agent.Config;
using PhonePeriph.Agent.Features;
using PhonePeriph.Agent.Session;
using PhonePeriph.Agent.Transport;
using PhonePeriph.Protocol;
using Xunit;

namespace PhonePeriph.Agent.Tests;

public sealed class ConnectionManagerMigrationTests : IDisposable
{
    private readonly string _tempDir;

    public ConnectionManagerMigrationTests()
    {
        _tempDir = Path.Combine(Path.GetTempPath(), "PhonePeriph.MigTests", Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(_tempDir);
    }

    public void Dispose()
    {
        if (Directory.Exists(_tempDir))
        {
            Directory.Delete(_tempDir, recursive: true);
        }
    }

    private sealed class FakeNetworkChangeMonitor : INetworkChangeMonitor
    {
        public event Action? NetworkChanged;
        public void Trigger() => NetworkChanged?.Invoke();
        public void Dispose() { }
    }

    private sealed class FakeResolver : IEndpointResolver
    {
        private readonly Func<CancellationToken, Task<IReadOnlyList<Endpoint>>> _impl;

        public FakeResolver(string id, int priority, TimeSpan startDelay, Func<CancellationToken, Task<IReadOnlyList<Endpoint>>> impl)
        {
            Id = id;
            Priority = priority;
            StartDelay = startDelay;
            _impl = impl;
        }

        public string Id { get; }
        public int Priority { get; }
        public TimeSpan StartDelay { get; }
        public Task<IReadOnlyList<Endpoint>> ResolveAsync(string? preferredHost, CancellationToken ct = default) => _impl(ct);
    }

    private sealed class PipeTransport : ITransport
    {
        private readonly Channel<byte[]> _inbound;
        private readonly Channel<byte[]> _outbound;
        private int _closed;
        private byte[]? _chunk;
        private int _offset;
        private TransportState _state = TransportState.Disconnected;

        public PipeTransport(Channel<byte[]> inbound, Channel<byte[]> outbound, string id = "pipe")
        {
            _inbound = inbound;
            _outbound = outbound;
            Id = id;
        }

        public string Id { get; }
        public TransportState State => _state;
        public event Action<TransportState>? StateChanged;

        public Task OpenAsync(Endpoint endpoint, CancellationToken ct = default)
        {
            _state = TransportState.Connected(endpoint);
            StateChanged?.Invoke(_state);
            return Task.CompletedTask;
        }

        public async Task<int> ReadAsync(Memory<byte> buffer, CancellationToken ct = default)
        {
            if (Volatile.Read(ref _closed) != 0) return 0;
            if (_chunk is null || _offset >= _chunk.Length)
            {
                if (!await _inbound.Reader.WaitToReadAsync(ct).ConfigureAwait(false)) return 0;
                if (!_inbound.Reader.TryRead(out _chunk)) return 0;
                _offset = 0;
            }
            int toCopy = Math.Min(_chunk.Length - _offset, buffer.Length);
            _chunk.AsSpan(_offset, toCopy).CopyTo(buffer.Span);
            _offset += toCopy;
            if (_offset >= _chunk.Length)
            {
                _chunk = null;
                _offset = 0;
            }
            return toCopy;
        }

        public async Task WriteAsync(ReadOnlyMemory<byte> data, CancellationToken ct = default)
        {
            if (Volatile.Read(ref _closed) != 0) throw new IOException("Closed");
            await _outbound.Writer.WriteAsync(data.ToArray(), ct).ConfigureAwait(false);
        }

        public Task CloseAsync(CancellationToken ct = default)
        {
            if (Interlocked.Exchange(ref _closed, 1) == 0)
            {
                _inbound.Writer.TryComplete();
                _outbound.Writer.TryComplete();
                _state = TransportState.Disconnected;
                StateChanged?.Invoke(_state);
            }
            return Task.CompletedTask;
        }
    }

    private sealed class RoutingTransport : ITransport
    {
        private readonly Func<Endpoint, ITransport> _onOpen;
        private ITransport? _inner;

        public RoutingTransport(Func<Endpoint, ITransport> onOpen)
        {
            _onOpen = onOpen;
        }

        public string Id => _inner?.Id ?? "routing";
        public TransportState State => _inner?.State ?? TransportState.Disconnected;
        public event Action<TransportState>? StateChanged;

        public async Task OpenAsync(Endpoint endpoint, CancellationToken ct = default)
        {
            _inner = _onOpen(endpoint);
            _inner.StateChanged += s => StateChanged?.Invoke(s);
            await _inner.OpenAsync(endpoint, ct).ConfigureAwait(false);
        }

        public Task<int> ReadAsync(Memory<byte> buffer, CancellationToken ct = default) =>
            _inner!.ReadAsync(buffer, ct);

        public Task WriteAsync(ReadOnlyMemory<byte> data, CancellationToken ct = default) =>
            _inner!.WriteAsync(data, ct);

        public Task CloseAsync(CancellationToken ct = default) =>
            _inner?.CloseAsync(ct) ?? Task.CompletedTask;
    }

    private sealed class MigrationTrackingFeature : IFeature
    {
        public string Id => "tracker";
        public FeatureState State { get; private set; } = FeatureState.Off;
        public event Action<FeatureState>? StateChanged;
        public int StartCount { get; private set; }
        public int MigrateCount { get; private set; }
        public int StopCount { get; private set; }
        public ISession? CurrentSession { get; private set; }

        public Task StartAsync(ISession session, CancellationToken ct = default)
        {
            StartCount++;
            CurrentSession = session;
            State = FeatureState.Active;
            StateChanged?.Invoke(State);
            return Task.CompletedTask;
        }

        public Task MigrateSessionAsync(ISession session, CancellationToken ct = default)
        {
            MigrateCount++;
            CurrentSession = session;
            return Task.CompletedTask;
        }

        public Task StopAsync(CancellationToken ct = default)
        {
            StopCount++;
            CurrentSession = null;
            State = FeatureState.Off;
            StateChanged?.Invoke(State);
            return Task.CompletedTask;
        }
    }

    private static (PipeTransport Client, PipeTransport Server) CreatePair()
    {
        var cToS = Channel.CreateUnbounded<byte[]>();
        var sToC = Channel.CreateUnbounded<byte[]>();
        return (new PipeTransport(sToC, cToS, "client"), new PipeTransport(cToS, sToC, "server"));
    }

    [Fact]
    public async Task StaggeredResolvers_FirstAuthWins_And_MigratesToHigherPriorityOnNetworkChange()
    {
        var paths = new AgentPaths(_tempDir);
        var store = new AgentConfigStore(paths, NullLogger<AgentConfigStore>.Instance);
        var cfg = await store.LoadOrCreateAsync();
        byte[] secret = AuthHelper.DecodeSecretBase64(cfg.Secret);

        var tracker = new MigrationTrackingFeature();
        var registry = new FeatureRegistry([tracker], NullLogger<FeatureRegistry>.Instance);
        var netMonitor = new FakeNetworkChangeMonitor();

        var serverSessions = new ConcurrentBag<ProtocolSession>();
        bool usbAvailable = false;

        var usbResolver = new FakeResolver("usb-tether", priority: 1, TimeSpan.Zero, _ =>
        {
            if (!usbAvailable) return Task.FromResult<IReadOnlyList<Endpoint>>([]);
            return Task.FromResult<IReadOnlyList<Endpoint>>(
                [new Endpoint("10.245.127.5", 47800, "tcp-usb", "usb-tether", 1)]);
        });
        var mdnsResolver = new FakeResolver("mdns", priority: 3, TimeSpan.FromMilliseconds(120), _ =>
            Task.FromResult<IReadOnlyList<Endpoint>>(
                [new Endpoint("192.168.0.104", 47800, "tcp-mdns", "mdns", 3, "phone-op11")]));

        ITransport TransportFactory() => new RoutingTransport(ep =>
        {
            var (client, server) = CreatePair();
            var responder = new ProtocolSession(
                server, SessionRole.Responder, "phone-op11", "OnePlus11", secret, NullLogger.Instance);
            serverSessions.Add(responder);
            _ = responder.StartAndAuthenticateAsync();
            return client;
        });

        var cm = new ConnectionManager(
            store,
            registry,
            TransportFactory,
            [mdnsResolver, usbResolver],
            netMonitor,
            NullLoggerFactory.Instance,
            higherPriorityProbeInterval: TimeSpan.FromSeconds(10),
            resolutionAttemptTimeout: TimeSpan.FromSeconds(5),
            readIdleTimeout: TimeSpan.FromSeconds(10));

        var connectedWifi = new TaskCompletionSource<ConnectionStatus>(TaskCreationOptions.RunContinuationsAsynchronously);
        var migratedUsb = new TaskCompletionSource<ConnectionStatus>(TaskCreationOptions.RunContinuationsAsynchronously);
        cm.StatusChanged += status =>
        {
            if (status.State == ConnectionState.Connected && status.HostOrResolverMatches("mdns"))
            {
                connectedWifi.TrySetResult(status);
            }
            else if (status.State == ConnectionState.Connected && status.HostOrResolverMatches("usb-tether"))
            {
                migratedUsb.TrySetResult(status);
            }
        };

        cm.Start();
        try
        {
            var wifiStatus = await connectedWifi.Task.WaitAsync(TimeSpan.FromSeconds(5));
            Assert.Equal("192.168.0.104", wifiStatus.PhoneHost);
            Assert.Equal("mdns", wifiStatus.ResolverId);
            Assert.Equal(1, tracker.StartCount);
            Assert.Equal(0, tracker.MigrateCount);
            Assert.Equal(0, tracker.StopCount);

            var wifiSession = tracker.CurrentSession!;
            usbAvailable = true;
            netMonitor.Trigger();

            var usbStatus = await migratedUsb.Task.WaitAsync(TimeSpan.FromSeconds(5));
            Assert.Equal("10.245.127.5", usbStatus.PhoneHost);
            Assert.Equal("usb-tether", usbStatus.ResolverId);
            Assert.Equal(1, tracker.StartCount);
            Assert.Equal(1, tracker.MigrateCount);
            Assert.Equal(0, tracker.StopCount);
            Assert.NotSame(wifiSession, tracker.CurrentSession);
            Assert.Equal(SessionStatus.Closed, wifiSession.State.Status);
        }
        finally
        {
            await cm.StopAsync();
            foreach (var s in serverSessions)
            {
                await s.DisposeAsync();
            }
        }
    }

    [Fact]
    public async Task NetworkChange_InterruptsReconnectBackoff_Immediately()
    {
        var paths = new AgentPaths(_tempDir);
        var store = new AgentConfigStore(paths, NullLogger<AgentConfigStore>.Instance);
        var cfg = await store.LoadOrCreateAsync();
        byte[] secret = AuthHelper.DecodeSecretBase64(cfg.Secret);

        var tracker = new MigrationTrackingFeature();
        var registry = new FeatureRegistry([tracker], NullLogger<FeatureRegistry>.Instance);
        var netMonitor = new FakeNetworkChangeMonitor();
        var serverSessions = new ConcurrentBag<ProtocolSession>();

        int attempts = 0;
        bool reachable = false;
        var resolver = new FakeResolver("mdns", priority: 3, TimeSpan.Zero, _ =>
        {
            Interlocked.Increment(ref attempts);
            if (!reachable) return Task.FromResult<IReadOnlyList<Endpoint>>([]);
            return Task.FromResult<IReadOnlyList<Endpoint>>(
                [new Endpoint("192.168.0.104", 47800, "tcp-mdns", "mdns", 3)]);
        });

        ITransport TransportFactory() => new RoutingTransport(ep =>
        {
            var (client, server) = CreatePair();
            var responder = new ProtocolSession(
                server, SessionRole.Responder, "phone-op11", "OnePlus11", secret, NullLogger.Instance);
            serverSessions.Add(responder);
            _ = responder.StartAndAuthenticateAsync();
            return client;
        });

        var cm = new ConnectionManager(
            store,
            registry,
            TransportFactory,
            [resolver],
            netMonitor,
            NullLoggerFactory.Instance,
            higherPriorityProbeInterval: TimeSpan.FromSeconds(10),
            resolutionAttemptTimeout: TimeSpan.FromSeconds(2),
            readIdleTimeout: TimeSpan.FromSeconds(10));

        var reconnectingTcs = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var connectedTcs = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        cm.StatusChanged += st =>
        {
            if (st.State == ConnectionState.Reconnecting) reconnectingTcs.TrySetResult();
            if (st.State == ConnectionState.Connected) connectedTcs.TrySetResult();
        };

        cm.Start();
        try
        {
            await reconnectingTcs.Task.WaitAsync(TimeSpan.FromSeconds(5));
            reachable = true;
            var sw = System.Diagnostics.Stopwatch.StartNew();
            netMonitor.Trigger();
            await connectedTcs.Task.WaitAsync(TimeSpan.FromMilliseconds(900));
            Assert.True(sw.ElapsedMilliseconds < 900);
            Assert.True(Volatile.Read(ref attempts) >= 2);
        }
        finally
        {
            await cm.StopAsync();
            foreach (var s in serverSessions)
            {
                await s.DisposeAsync();
            }
        }
    }
}

internal static class ConnectionStatusTestExtensions
{
    public static bool HostOrResolverMatches(this ConnectionStatus status, string resolverId) =>
        string.Equals(status.ResolverId, resolverId, StringComparison.Ordinal);
}
