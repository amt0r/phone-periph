using System.Net;
using System.Net.Sockets;
using Microsoft.Extensions.Logging.Abstractions;
using PhonePeriph.Agent.Config;
using PhonePeriph.Agent.Features;
using PhonePeriph.Agent.Security;
using PhonePeriph.Agent.Session;
using PhonePeriph.Agent.Transport;
using PhonePeriph.Protocol;
using Xunit;

namespace PhonePeriph.Agent.Tests;

public sealed class TlsAndReverseConnectionTests : IDisposable
{
    private readonly string _tempDir;

    public TlsAndReverseConnectionTests()
    {
        _tempDir = Path.Combine(Path.GetTempPath(), "PhonePeriph.TlsTests", Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(_tempDir);
    }

    public void Dispose()
    {
        if (Directory.Exists(_tempDir))
        {
            Directory.Delete(_tempDir, recursive: true);
        }
    }

    private sealed class NoopNetworkChangeMonitor : INetworkChangeMonitor
    {
        public event Action? NetworkChanged { add { } remove { } }
        public void Dispose() { }
    }

    private sealed class TrackingFeature : IFeature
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

    [Fact]
    public async Task TlsCertificateManager_PersistsAndReloadsWithStableFingerprint_AndBuildsPairingPayload()
    {
        var paths = new AgentPaths(_tempDir);
        var store = new AgentConfigStore(paths, NullLogger<AgentConfigStore>.Instance);
        var cfg = await store.LoadOrCreateAsync();

        string fp1;
        using (var mgr1 = new TlsCertificateManager(paths, NullLogger<TlsCertificateManager>.Instance))
        {
            var cert1 = mgr1.GetOrCreateCertificate(cfg.DeviceId);
            Assert.True(cert1.HasPrivateKey);
            fp1 = mgr1.GetFingerprintSha256Hex(cfg.DeviceId);
            Assert.Equal(64, fp1.Length);
        }

        using var mgr2 = new TlsCertificateManager(paths, NullLogger<TlsCertificateManager>.Instance);
        var cert2 = mgr2.GetOrCreateCertificate(cfg.DeviceId);
        Assert.True(cert2.HasPrivateKey);
        string fp2 = mgr2.GetFingerprintSha256Hex(cfg.DeviceId);
        Assert.Equal(fp1, fp2);

        var payload = mgr2.BuildPairingPayload(cfg);
        var reparsed = PairingPayload.Parse(payload.ToUriString());
        Assert.Equal(cfg.DeviceId, reparsed.DeviceId);
        Assert.Equal(fp1, reparsed.CertFingerprintSha256);
        Assert.Equal(cfg.Secret, reparsed.SecretBase64);
    }

    [Fact]
    public async Task TlsTcpTransport_MatchingPinSucceeds_WrongPinAndPlaintextFail()
    {
        var paths = new AgentPaths(_tempDir);
        using var certMgr = new TlsCertificateManager(paths, NullLogger<TlsCertificateManager>.Instance);
        var serverCert = certMgr.GetOrCreateCertificate("pc-test-1");
        string validFp = certMgr.GetFingerprintSha256Hex("pc-test-1");
        string wrongFp = (validFp[0] == 'a' ? "b" : "a") + validFp[1..];

        var listener = new TcpListener(IPAddress.Loopback, 0);
        listener.Start();
        int port = ((IPEndPoint)listener.LocalEndpoint).Port;

        try
        {
            // 1. Matching fingerprint succeeds
            using (var serverTransport = new TlsTcpTransport())
            using (var clientTransport = new TlsTcpTransport())
            {
                var acceptTask = Task.Run(async () =>
                {
                    var tcp = await listener.AcceptTcpClientAsync();
                    await serverTransport.AcceptServerAsync(tcp, serverCert);
                });

                await clientTransport.OpenClientPinnedAsync(new Endpoint("127.0.0.1", port, "tls"), validFp);
                await acceptTask;

                Assert.NotNull(clientTransport.TlsProtocol);
                byte[] msg = "hello-tls"u8.ToArray();
                await clientTransport.WriteAsync(msg);
                byte[] buf = new byte[32];
                int read = await serverTransport.ReadAsync(buf);
                Assert.Equal(msg, buf[..read]);
            }

            // 2. Wrong fingerprint is rejected
            using (var clientWrong = new TlsTcpTransport())
            {
                var serverAccept = Task.Run(async () =>
                {
                    using var tcp = await listener.AcceptTcpClientAsync();
                    using var srv = new TlsTcpTransport();
                    try { await srv.AcceptServerAsync(tcp, serverCert); } catch { /* expected */ }
                });

                await Assert.ThrowsAnyAsync<Exception>(() =>
                    clientWrong.OpenClientPinnedAsync(new Endpoint("127.0.0.1", port, "tls"), wrongFp));
                await serverAccept;
            }

            // 3. Plaintext TcpTransport fails against TLS listener
            using (var plainClient = new TcpTransport())
            {
                var serverAccept = Task.Run(async () =>
                {
                    using var tcp = await listener.AcceptTcpClientAsync();
                    using var srv = new TlsTcpTransport();
                    using var cts = new CancellationTokenSource(TimeSpan.FromMilliseconds(500));
                    try { await srv.AcceptServerAsync(tcp, serverCert, cts.Token); } catch { /* expected */ }
                });

                await plainClient.OpenAsync(new Endpoint("127.0.0.1", port, "tcp"));
                await plainClient.WriteAsync("NOT_TLS_HELLO"u8.ToArray());
                await serverAccept;
            }
        }
        finally
        {
            listener.Stop();
        }
    }

    [Fact]
    public async Task ConnectionManager_ReverseTlsListener_AcceptsPhoneAndMigratesSeamlessly()
    {
        var paths = new AgentPaths(_tempDir);
        var store = new AgentConfigStore(paths, NullLogger<AgentConfigStore>.Instance);
        var cfg = await store.LoadOrCreateAsync();
        byte[] secret = AuthHelper.DecodeSecretBase64(cfg.Secret);

        using var certMgr = new TlsCertificateManager(paths, NullLogger<TlsCertificateManager>.Instance);
        string fp = certMgr.GetFingerprintSha256Hex(cfg.DeviceId);

        var tracker = new TrackingFeature();
        var registry = new FeatureRegistry([tracker], NullLogger<FeatureRegistry>.Instance);
        using var netMonitor = new NoopNetworkChangeMonitor();

        var cm = new ConnectionManager(
            store,
            registry,
            () => new TcpTransport(),
            [],
            netMonitor,
            NullLoggerFactory.Instance,
            enableReverseListener: true,
            listenPortOverride: 0,
            enableUdpMedia: false,
            enableWakeBeacon: false,
            certManager: certMgr);

        var firstConnected = new TaskCompletionSource<ConnectionStatus>(TaskCreationOptions.RunContinuationsAsynchronously);
        var secondConnected = new TaskCompletionSource<ConnectionStatus>(TaskCreationOptions.RunContinuationsAsynchronously);
        int connectedEvents = 0;
        cm.StatusChanged += st =>
        {
            if (st.State == ConnectionState.Connected)
            {
                int count = Interlocked.Increment(ref connectedEvents);
                if (count == 1) firstConnected.TrySetResult(st);
                else if (count >= 2) secondConnected.TrySetResult(st);
            }
        };

        cm.Start();
        try
        {
            int port = 0;
            for (int i = 0; i < 50 && (port = cm.ActiveListenPort ?? 0) == 0; i++)
            {
                await Task.Delay(20);
            }
            Assert.True(port > 0, "Reverse TLS listener should bind ephemeral port");

            // Phone connection 1
            using var phoneTransport1 = new TlsTcpTransport(fp);
            await phoneTransport1.OpenAsync(new Endpoint("127.0.0.1", port, "tls"));
            await using var phoneSession1 = new ProtocolSession(
                phoneTransport1, SessionRole.Initiator, "phone-op11", "OnePlus11", secret, NullLogger.Instance, enableUdpMedia: false);
            Assert.True(await phoneSession1.StartAndAuthenticateAsync());

            var st1 = await firstConnected.Task.WaitAsync(TimeSpan.FromSeconds(5));
            Assert.Equal("OnePlus11", st1.PeerName);
            Assert.NotNull(st1.TlsProtocol);
            Assert.Equal(1, tracker.StartCount);
            Assert.Equal(0, tracker.MigrateCount);
            Assert.Equal(0, tracker.StopCount);

            // Phone connection 2 (e.g., Wi-Fi -> USB handover) replaces connection 1 seamlessly
            using var phoneTransport2 = new TlsTcpTransport(fp);
            await phoneTransport2.OpenAsync(new Endpoint("127.0.0.1", port, "tls"));
            await using var phoneSession2 = new ProtocolSession(
                phoneTransport2, SessionRole.Initiator, "phone-op11", "OnePlus11", secret, NullLogger.Instance, enableUdpMedia: false);
            Assert.True(await phoneSession2.StartAndAuthenticateAsync());

            await secondConnected.Task.WaitAsync(TimeSpan.FromSeconds(5));
            Assert.Equal(1, tracker.StartCount);
            Assert.Equal(1, tracker.MigrateCount);
            Assert.Equal(0, tracker.StopCount);

            // Session 1 should have been closed cleanly by handover
            await phoneSession1.Completion.WaitAsync(TimeSpan.FromSeconds(5));
            Assert.Equal(SessionStatus.Closed, phoneSession1.State.Status);
        }
        finally
        {
            await cm.StopAsync();
        }
    }

    [Fact]
    public async Task ConnectionManager_ReverseTlsListener_RejectsSecondPhoneWhileFirstConnected_WithoutRateLimiting_AndAcceptsAfterDisconnect()
    {
        var paths = new AgentPaths(_tempDir);
        var store = new AgentConfigStore(paths, NullLogger<AgentConfigStore>.Instance);
        var cfg = await store.LoadOrCreateAsync();
        byte[] secret = AuthHelper.DecodeSecretBase64(cfg.Secret);

        using var certMgr = new TlsCertificateManager(paths, NullLogger<TlsCertificateManager>.Instance);
        string fp = certMgr.GetFingerprintSha256Hex(cfg.DeviceId);

        var tracker = new TrackingFeature();
        var registry = new FeatureRegistry([tracker], NullLogger<FeatureRegistry>.Instance);
        using var netMonitor = new NoopNetworkChangeMonitor();

        var cm = new ConnectionManager(
            store,
            registry,
            () => new TcpTransport(),
            [],
            netMonitor,
            NullLoggerFactory.Instance,
            enableReverseListener: true,
            listenPortOverride: 0,
            enableUdpMedia: false,
            enableWakeBeacon: false,
            certManager: certMgr);

        var firstConnected = new TaskCompletionSource<ConnectionStatus>(TaskCreationOptions.RunContinuationsAsynchronously);
        var secondConnected = new TaskCompletionSource<ConnectionStatus>(TaskCreationOptions.RunContinuationsAsynchronously);
        int connectedCount = 0;
        cm.StatusChanged += st =>
        {
            if (st.State == ConnectionState.Connected)
            {
                int n = Interlocked.Increment(ref connectedCount);
                if (n == 1) firstConnected.TrySetResult(st);
                else if (n == 2) secondConnected.TrySetResult(st);
            }
        };

        cm.Start();
        try
        {
            int port = 0;
            for (int i = 0; i < 50 && (port = cm.ActiveListenPort ?? 0) == 0; i++)
            {
                await Task.Delay(20);
            }
            Assert.True(port > 0);

            // Phone 1 connects and stays active
            using var phoneTransport1 = new TlsTcpTransport(fp);
            await phoneTransport1.OpenAsync(new Endpoint("127.0.0.1", port, "tls"));
            await using var phoneSession1 = new ProtocolSession(
                phoneTransport1, SessionRole.Initiator, "phone-1", "OnePlus11", secret, NullLogger.Instance, enableUdpMedia: false);
            Assert.True(await phoneSession1.StartAndAuthenticateAsync());
            await firstConnected.Task.WaitAsync(TimeSpan.FromSeconds(5));

            // Phone 2 tries 6 times (more than the 5-failure IP rate limit threshold):
            // all 6 must receive AuthFail("busy:OnePlus11") instead of IP ban, and Phone 1 must stay connected.
            for (int attempt = 0; attempt < 6; attempt++)
            {
                using var phoneTransport2 = new TlsTcpTransport(fp);
                await phoneTransport2.OpenAsync(new Endpoint("127.0.0.1", port, "tls"));
                await using var phoneSession2 = new ProtocolSession(
                    phoneTransport2, SessionRole.Initiator, "phone-2", "Pixel8", secret, NullLogger.Instance, enableUdpMedia: false);
                Assert.False(await phoneSession2.StartAndAuthenticateAsync());
                Assert.Equal("busy:OnePlus11", phoneSession2.PeerAuthFailReason);
            }

            Assert.Equal(SessionStatus.Authenticated, phoneSession1.State.Status);
            Assert.Equal(1, tracker.StartCount);
            Assert.Equal(0, tracker.StopCount);
            Assert.Single(cm.WaitingPeers);
            Assert.Equal("phone-2", cm.WaitingPeers[0].DeviceId);

            // Disconnect Phone 1 cleanly; Phone 2 should now be admitted immediately (no IP block)
            await phoneSession1.SendByeAndCloseAsync("user_disconnect");
            for (int i = 0; i < 50 && cm.Status.State != ConnectionState.Idle; i++)
            {
                await Task.Delay(20);
            }

            using var phoneTransport2After = new TlsTcpTransport(fp);
            await phoneTransport2After.OpenAsync(new Endpoint("127.0.0.1", port, "tls"));
            await using var phoneSession2After = new ProtocolSession(
                phoneTransport2After, SessionRole.Initiator, "phone-2", "Pixel8", secret, NullLogger.Instance, enableUdpMedia: false);
            Assert.True(await phoneSession2After.StartAndAuthenticateAsync());

            var st2 = await secondConnected.Task.WaitAsync(TimeSpan.FromSeconds(5));
            Assert.Equal("Pixel8", st2.PeerName);
            Assert.Empty(cm.WaitingPeers);
        }
        finally
        {
            await cm.StopAsync();
        }
    }

    [Fact]
    public async Task ConnectionManager_ReverseTlsListener_SwitchToWaitingPhone_DisconnectsFirstAndAcceptsTarget()
    {
        var paths = new AgentPaths(_tempDir);
        var store = new AgentConfigStore(paths, NullLogger<AgentConfigStore>.Instance);
        var cfg = await store.LoadOrCreateAsync();
        byte[] secret = AuthHelper.DecodeSecretBase64(cfg.Secret);

        using var certMgr = new TlsCertificateManager(paths, NullLogger<TlsCertificateManager>.Instance);
        string fp = certMgr.GetFingerprintSha256Hex(cfg.DeviceId);

        var tracker = new TrackingFeature();
        var registry = new FeatureRegistry([tracker], NullLogger<FeatureRegistry>.Instance);
        using var netMonitor = new NoopNetworkChangeMonitor();

        var cm = new ConnectionManager(
            store,
            registry,
            () => new TcpTransport(),
            [],
            netMonitor,
            NullLoggerFactory.Instance,
            enableReverseListener: true,
            listenPortOverride: 0,
            enableUdpMedia: false,
            enableWakeBeacon: false,
            certManager: certMgr);

        var firstConnected = new TaskCompletionSource<ConnectionStatus>(TaskCreationOptions.RunContinuationsAsynchronously);
        var secondConnected = new TaskCompletionSource<ConnectionStatus>(TaskCreationOptions.RunContinuationsAsynchronously);
        int connectedCount = 0;
        cm.StatusChanged += st =>
        {
            if (st.State == ConnectionState.Connected)
            {
                int n = Interlocked.Increment(ref connectedCount);
                if (n == 1) firstConnected.TrySetResult(st);
                else if (n == 2) secondConnected.TrySetResult(st);
            }
        };

        cm.Start();
        try
        {
            int port = 0;
            for (int i = 0; i < 50 && (port = cm.ActiveListenPort ?? 0) == 0; i++)
            {
                await Task.Delay(20);
            }
            Assert.True(port > 0);

            // Phone 1 connects
            using var phoneTransport1 = new TlsTcpTransport(fp);
            await phoneTransport1.OpenAsync(new Endpoint("127.0.0.1", port, "tls"));
            await using var phoneSession1 = new ProtocolSession(
                phoneTransport1, SessionRole.Initiator, "phone-1", "OnePlus11", secret, NullLogger.Instance, enableUdpMedia: false);
            Assert.True(await phoneSession1.StartAndAuthenticateAsync());
            await firstConnected.Task.WaitAsync(TimeSpan.FromSeconds(5));

            // Phone 2 tries and is recorded as waiting
            using var phoneTransport2 = new TlsTcpTransport(fp);
            await phoneTransport2.OpenAsync(new Endpoint("127.0.0.1", port, "tls"));
            await using var phoneSession2 = new ProtocolSession(
                phoneTransport2, SessionRole.Initiator, "phone-2", "Pixel8", secret, NullLogger.Instance, enableUdpMedia: false);
            Assert.False(await phoneSession2.StartAndAuthenticateAsync());
            Assert.Single(cm.WaitingPeers);

            // PC initiates switch to Phone 2
            Assert.True(await cm.SwitchToPeerAsync("phone-2"));
            await phoneSession1.Completion.WaitAsync(TimeSpan.FromSeconds(5));
            Assert.Equal("peer_bye:switched_to_other_device", phoneSession1.State.Reason);

            // While reservation is active, Phone 1 racing back MUST be rejected with busy:Pixel8
            using var phone1RetryTransport = new TlsTcpTransport(fp);
            await phone1RetryTransport.OpenAsync(new Endpoint("127.0.0.1", port, "tls"));
            await using var phone1RetrySession = new ProtocolSession(
                phone1RetryTransport, SessionRole.Initiator, "phone-1", "OnePlus11", secret, NullLogger.Instance, enableUdpMedia: false);
            Assert.False(await phone1RetrySession.StartAndAuthenticateAsync());
            Assert.Equal("busy:Pixel8", phone1RetrySession.PeerAuthFailReason);

            // Target Phone 2 connects and takes over cleanly
            using var phone2TakeoverTransport = new TlsTcpTransport(fp);
            await phone2TakeoverTransport.OpenAsync(new Endpoint("127.0.0.1", port, "tls"));
            await using var phone2TakeoverSession = new ProtocolSession(
                phone2TakeoverTransport, SessionRole.Initiator, "phone-2", "Pixel8", secret, NullLogger.Instance, enableUdpMedia: false);
            Assert.True(await phone2TakeoverSession.StartAndAuthenticateAsync());

            var st2 = await secondConnected.Task.WaitAsync(TimeSpan.FromSeconds(5));
            Assert.Equal("Pixel8", st2.PeerName);
            var waiting = Assert.Single(cm.WaitingPeers);
            Assert.Equal("phone-1", waiting.DeviceId);
        }
        finally
        {
            await cm.StopAsync();
        }
    }

    [Fact]
    public async Task ConnectionManager_StopAsync_SendsPcShutdownByeToConnectedPhone()
    {
        var paths = new AgentPaths(_tempDir);
        var store = new AgentConfigStore(paths, NullLogger<AgentConfigStore>.Instance);
        var cfg = await store.LoadOrCreateAsync();
        byte[] secret = AuthHelper.DecodeSecretBase64(cfg.Secret);

        using var certMgr = new TlsCertificateManager(paths, NullLogger<TlsCertificateManager>.Instance);
        string fp = certMgr.GetFingerprintSha256Hex(cfg.DeviceId);

        var tracker = new TrackingFeature();
        var registry = new FeatureRegistry([tracker], NullLogger<FeatureRegistry>.Instance);
        using var netMonitor = new NoopNetworkChangeMonitor();

        var cm = new ConnectionManager(
            store,
            registry,
            () => new TcpTransport(),
            [],
            netMonitor,
            NullLoggerFactory.Instance,
            enableReverseListener: true,
            listenPortOverride: 0,
            enableUdpMedia: false,
            enableWakeBeacon: false,
            certManager: certMgr);

        var connectedTcs = new TaskCompletionSource<ConnectionStatus>(TaskCreationOptions.RunContinuationsAsynchronously);
        cm.StatusChanged += st =>
        {
            if (st.State == ConnectionState.Connected)
                connectedTcs.TrySetResult(st);
        };

        cm.Start();
        try
        {
            int port = 0;
            for (int i = 0; i < 50 && (port = cm.ActiveListenPort ?? 0) == 0; i++)
            {
                await Task.Delay(20);
            }
            Assert.True(port > 0);

            using var phoneTransport = new TlsTcpTransport(fp);
            await phoneTransport.OpenAsync(new Endpoint("127.0.0.1", port, "tls"));
            await using var phoneSession = new ProtocolSession(
                phoneTransport, SessionRole.Initiator, "phone-1", "OnePlus11", secret, NullLogger.Instance, enableUdpMedia: false);
            Assert.True(await phoneSession.StartAndAuthenticateAsync());
            await connectedTcs.Task.WaitAsync(TimeSpan.FromSeconds(5));

            await cm.StopAsync();

            await phoneSession.Completion.WaitAsync(TimeSpan.FromSeconds(5));
            Assert.Equal(SessionStatus.Closed, phoneSession.State.Status);
            Assert.Equal("peer_bye:pc_shutdown", phoneSession.State.Reason);
        }
        finally
        {
            await cm.StopAsync();
        }
    }
}
