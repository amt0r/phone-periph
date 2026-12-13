using System.Collections.Concurrent;
using System.Diagnostics;
using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography.X509Certificates;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;
using PhonePeriph.Agent.Config;
using PhonePeriph.Agent.Features;
using PhonePeriph.Agent.Security;
using PhonePeriph.Agent.Transport;
using PhonePeriph.Protocol;

namespace PhonePeriph.Agent.Session;

public enum ConnectionState
{
    Idle,
    Connecting,
    Authenticating,
    Connected,
    Reconnecting
}

public sealed record ConnectionStatus(
    ConnectionState State,
    string? PhoneHost = null,
    string? PeerName = null,
    string? Detail = null,
    RttStats? RttStats = null,
    string? ResolverId = null,
    int? Priority = null,
    string? TransportId = null,
    string? TlsProtocol = null,
    bool UdpActive = false);

public sealed record WaitingPeerInfo(
    string DeviceId,
    string DeviceName,
    string RemoteIp,
    DateTimeOffset LastSeenUtc);

/// <summary>
/// Manages phone connections:
/// - Stage 10 Reverse TLS mode (default): listens for inbound pinned TLS connections from the paired phone on `:47801`,
///   advertises `_phoneperiph-pc._tcp` via mDNS, sends signed USB-tether wake beacons on `:47803`,
///   and seamlessly hands over active sessions on Wi-Fi &lt;-&gt; USB transitions.
/// - Legacy outbound mode (when `allowLegacyPlaintextOutbound = true` or in migration tests):
///   races staggered `IEndpointResolver` endpoints.
/// </summary>
public sealed class ConnectionManager
{
    private sealed class IpAuthThrottle
    {
        public int Failures;
        public long WindowStartTickMs;
        public long BlockedUntilTickMs;
    }

    private readonly AgentConfigStore _configStore;
    private readonly IFeatureRegistry _featureRegistry;
    private readonly FeatureOrchestrator? _orchestrator;
    private readonly Func<ITransport> _transportFactory;
    private readonly IReadOnlyList<IEndpointResolver> _resolvers;
    private readonly INetworkChangeMonitor _networkChangeMonitor;
    private readonly TlsCertificateManager? _certManager;
    private readonly PcMdnsAdvertiser? _pcMdnsAdvertiser;
    private readonly PcBleAdvertiser? _pcBleAdvertiser;
    private readonly ILoggerFactory _loggerFactory;
    private readonly ILogger<ConnectionManager> _logger;
    private readonly TimeSpan _higherPriorityProbeInterval;
    private readonly TimeSpan _resolutionAttemptTimeout;
    private readonly TimeSpan _readIdleTimeout;
    private readonly bool _enableReverseListener;
    private readonly int? _listenPortOverride;
    private readonly bool _enableUdpMedia;
    private readonly int _preferredUdpPort;
    private readonly bool _enableWakeBeacon;

    private readonly object _gate = new();
    private readonly SemaphoreSlim _sessionTransitionGate = new(1, 1);
    private readonly ConcurrentDictionary<string, IpAuthThrottle> _authThrottles = new(StringComparer.Ordinal);
    private readonly SemaphoreSlim _probeSignal = new(0, 1);

    private ConnectionStatus _status = new(ConnectionState.Idle);
    private CancellationTokenSource? _loopCts;
    private Task? _loopTask;
    private CancellationTokenSource? _backoffCts;
    private bool _networkChangePending;

    private TcpListener? _reverseListener;
    private UsbWakeBeaconSender? _wakeSender;
    private ProtocolSession? _activeReverseSession;
    private Endpoint? _activeReverseEndpoint;
    private CancellationTokenSource? _activeMonitorCts;

    private static readonly TimeSpan WaitingPeerTtl = TimeSpan.FromSeconds(30);
    private static readonly TimeSpan SwitchReservationDuration = TimeSpan.FromSeconds(20);
    private string? _pendingPeerDeviceId;
    private string? _pendingPeerName;
    private string? _pendingReservationSessionId;
    private string? _switchTargetDeviceId;
    private string? _switchTargetDeviceName;
    private long _switchTargetExpiresTickMs;
    private readonly Dictionary<string, WaitingPeerInfo> _waitingPeers = new(StringComparer.Ordinal);

    public int? ActiveListenPort => (_reverseListener?.LocalEndpoint as IPEndPoint)?.Port;

    [ActivatorUtilitiesConstructor]
    public ConnectionManager(
        AgentConfigStore configStore,
        IFeatureRegistry featureRegistry,
        FeatureOrchestrator orchestrator,
        Func<ITransport> transportFactory,
        IEnumerable<IEndpointResolver> resolvers,
        INetworkChangeMonitor networkChangeMonitor,
        TlsCertificateManager certManager,
        PcMdnsAdvertiser pcMdnsAdvertiser,
        PcBleAdvertiser pcBleAdvertiser,
        ILoggerFactory loggerFactory)
        : this(
            configStore,
            featureRegistry,
            transportFactory,
            resolvers,
            networkChangeMonitor,
            loggerFactory,
            higherPriorityProbeInterval: TimeSpan.FromSeconds(3),
            resolutionAttemptTimeout: TimeSpan.FromSeconds(10),
            readIdleTimeout: TimeSpan.FromSeconds(4),
            orchestrator: orchestrator,
            certManager: certManager,
            pcMdnsAdvertiser: pcMdnsAdvertiser,
            pcBleAdvertiser: pcBleAdvertiser,
            enableReverseListener: true)
    {
    }

    internal ConnectionManager(
        AgentConfigStore configStore,
        IFeatureRegistry featureRegistry,
        Func<ITransport> transportFactory,
        IEnumerable<IEndpointResolver> resolvers,
        INetworkChangeMonitor networkChangeMonitor,
        ILoggerFactory loggerFactory,
        TimeSpan? higherPriorityProbeInterval = null,
        TimeSpan? resolutionAttemptTimeout = null,
        TimeSpan? readIdleTimeout = null,
        FeatureOrchestrator? orchestrator = null,
        TlsCertificateManager? certManager = null,
        PcMdnsAdvertiser? pcMdnsAdvertiser = null,
        PcBleAdvertiser? pcBleAdvertiser = null,
        bool enableReverseListener = false,
        int? listenPortOverride = null,
        bool enableUdpMedia = true,
        int preferredUdpPort = ProtocolConstants.DefaultUdpMediaPort,
        bool enableWakeBeacon = true)
    {
        _configStore = configStore;
        _featureRegistry = featureRegistry;
        _orchestrator = orchestrator;
        _transportFactory = transportFactory;
        _resolvers = resolvers.OrderBy(r => r.Priority).ThenBy(r => r.Id, StringComparer.Ordinal).ToList();
        _networkChangeMonitor = networkChangeMonitor;
        _certManager = certManager;
        _pcMdnsAdvertiser = pcMdnsAdvertiser;
        _pcBleAdvertiser = pcBleAdvertiser;
        _loggerFactory = loggerFactory;
        _logger = loggerFactory.CreateLogger<ConnectionManager>();
        _higherPriorityProbeInterval = higherPriorityProbeInterval ?? TimeSpan.FromSeconds(3);
        _resolutionAttemptTimeout = resolutionAttemptTimeout ?? TimeSpan.FromSeconds(10);
        _readIdleTimeout = readIdleTimeout ?? TimeSpan.FromSeconds(4);
        _enableReverseListener = enableReverseListener;
        _listenPortOverride = listenPortOverride;
        _enableUdpMedia = enableUdpMedia;
        _preferredUdpPort = preferredUdpPort;
        _enableWakeBeacon = enableWakeBeacon;
    }

    public ConnectionStatus Status
    {
        get { lock (_gate) return _status; }
        private set
        {
            lock (_gate) _status = value;
            StatusChanged?.Invoke(value);
        }
    }

    public event Action<ConnectionStatus>? StatusChanged;
    public event Action? WaitingPeersChanged;

    public IReadOnlyList<WaitingPeerInfo> WaitingPeers
    {
        get
        {
            var now = DateTimeOffset.UtcNow;
            lock (_gate)
            {
                PruneExpiredWaitingPeersLocked(now);
                string? activeDeviceId = _activeReverseSession?.State.PeerDeviceId;
                return _waitingPeers.Values
                    .Where(p => string.IsNullOrEmpty(activeDeviceId) || !string.Equals(p.DeviceId, activeDeviceId, StringComparison.Ordinal))
                    .OrderByDescending(p => p.LastSeenUtc)
                    .ToList();
            }
        }
    }

    public async Task<bool> SwitchToPeerAsync(string targetDeviceId, CancellationToken ct = default)
    {
        if (string.IsNullOrWhiteSpace(targetDeviceId)) return false;

        WaitingPeerInfo? info;
        lock (_gate)
        {
            PruneExpiredWaitingPeersLocked(DateTimeOffset.UtcNow);
            if (!_waitingPeers.TryGetValue(targetDeviceId, out info))
            {
                return false;
            }
            _switchTargetDeviceId = targetDeviceId;
            _switchTargetDeviceName = info.DeviceName;
            _switchTargetExpiresTickMs = Environment.TickCount64 + (long)SwitchReservationDuration.TotalMilliseconds;
        }

        _logger.LogInformation("Switching active phone to {TargetName} ({TargetId})", info.DeviceName, targetDeviceId);
        await CloseActiveReverseSessionAsync(ProtocolConstants.ByeReasonSwitchedToOtherDevice).ConfigureAwait(false);
        SetStatus(ConnectionState.Idle, detail: $"Switching to {info.DeviceName}...");
        WaitingPeersChanged?.Invoke();
        return true;
    }

    public void Start()
    {
        lock (_gate)
        {
            if (_loopTask is not null) return;
            _networkChangeMonitor.NetworkChanged += OnNetworkChanged;
            _loopCts = new CancellationTokenSource();
            _loopTask = Task.Run(() => RunMainAsync(_loopCts.Token));
        }
    }

    public async Task StopAsync(CancellationToken ct = default)
    {
        CancellationTokenSource? cts;
        Task? task;
        lock (_gate)
        {
            _networkChangeMonitor.NetworkChanged -= OnNetworkChanged;
            cts = _loopCts;
            task = _loopTask;
            _loopCts = null;
            _loopTask = null;
        }

        try { _reverseListener?.Stop(); } catch { /* ignore */ }
        _pcMdnsAdvertiser?.Stop();
        _pcBleAdvertiser?.Stop();
        await CloseActiveReverseSessionAsync(ProtocolConstants.ByeReasonPcShutdown).ConfigureAwait(false);

        if (_wakeSender is not null)
        {
            try { await _wakeSender.DisposeAsync().ConfigureAwait(false); } catch { /* ignore */ }
            _wakeSender = null;
        }

        if (cts is not null)
        {
            cts.Cancel();
            if (task is not null)
            {
                try { await task.WaitAsync(ct).ConfigureAwait(false); } catch { /* ignore */ }
            }
            cts.Dispose();
        }

        await CloseActiveReverseSessionAsync(ProtocolConstants.ByeReasonPcShutdown).ConfigureAwait(false);
        SetStatus(ConnectionState.Idle, detail: "Stopped");
    }

    private void OnNetworkChanged()
    {
        _logger.LogInformation("NetworkChange event received; signalling discovery/migration check");
        try { _probeSignal.Release(); } catch (SemaphoreFullException) { /* already signaled */ }

        CancellationTokenSource? backoffCts;
        lock (_gate)
        {
            _networkChangePending = true;
            backoffCts = _backoffCts;
        }
        try { backoffCts?.Cancel(); } catch (ObjectDisposedException) { /* ignore */ }
    }

    private async Task RunMainAsync(CancellationToken ct)
    {
        var config = await _configStore.LoadOrCreateAsync(ct).ConfigureAwait(false);
        var tasks = new List<Task>();

        if (_enableReverseListener && _certManager is not null)
        {
            tasks.Add(RunReverseTlsListenerLoopAsync(config, ct));
        }

        if (!_enableReverseListener || config.AllowLegacyPlaintextOutbound)
        {
            tasks.Add(RunLegacyOutboundLoopAsync(ct));
        }

        if (tasks.Count == 0)
        {
            return;
        }

        await Task.WhenAll(tasks).ConfigureAwait(false);
    }

    private async Task RunReverseTlsListenerLoopAsync(AgentConfigModel initialConfig, CancellationToken ct)
    {
        var cert = _certManager!.GetOrCreateCertificate(initialConfig.DeviceId);
        int port = _listenPortOverride ?? initialConfig.ListenPort;

        var listener = new TcpListener(IPAddress.Any, port);
        listener.Server.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
        listener.Start();
        _reverseListener = listener;

        int boundPort = ((IPEndPoint)listener.LocalEndpoint).Port;
        _logger.LogInformation(
            "Reverse TLS listener bound on 0.0.0.0:{Port} (fp={Fp})",
            boundPort,
            TlsCertificateManager.ComputeFingerprintSha256Hex(cert)[..16]);

        SetStatus(ConnectionState.Idle, detail: $"Listening TLS :{boundPort} (waiting for phone)");

        if (_pcMdnsAdvertiser is not null)
        {
            await _pcMdnsAdvertiser.StartAsync(ct).ConfigureAwait(false);
        }

        if (_pcBleAdvertiser is not null)
        {
            await _pcBleAdvertiser.StartAsync(initialConfig.DeviceName, ct).ConfigureAwait(false);
        }

        if (_enableWakeBeacon)
        {
            _wakeSender = new UsbWakeBeaconSender(
                _configStore,
                _networkChangeMonitor,
                isUsbSessionActive: () =>
                {
                    lock (_gate) return _activeReverseEndpoint?.ResolverId == "tls-usb";
                },
                logger: _loggerFactory.CreateLogger<UsbWakeBeaconSender>());
            _wakeSender.Start();
        }

        var activeAcceptTasks = new ConcurrentDictionary<Task, byte>();
        try
        {
            while (!ct.IsCancellationRequested)
            {
                TcpClient client;
                try
                {
                    client = await listener.AcceptTcpClientAsync(ct).ConfigureAwait(false);
                }
                catch (OperationCanceledException)
                {
                    break;
                }
                catch (SocketException) when (ct.IsCancellationRequested)
                {
                    break;
                }
                catch (ObjectDisposedException)
                {
                    break;
                }

                string remoteIp = (client.Client.RemoteEndPoint as IPEndPoint)?.Address.MapToIPv4IfMapped().ToString() ?? "unknown";
                if (IsIpBlocked(remoteIp))
                {
                    _logger.LogWarning("Rate-limited inbound TLS connection from {RemoteIp}", remoteIp);
                    try { client.Dispose(); } catch { /* ignore */ }
                    continue;
                }

                var task = Task.Run(() => HandleInboundReverseClientAsync(client, cert, remoteIp, ct), CancellationToken.None);
                activeAcceptTasks[task] = 0;
                _ = task.ContinueWith(t => activeAcceptTasks.TryRemove(t, out _), TaskScheduler.Default);
            }
        }
        finally
        {
            _pcBleAdvertiser?.Stop();
            try { listener.Stop(); } catch { /* ignore */ }
            _reverseListener = null;
            if (!activeAcceptTasks.IsEmpty)
            {
                try { await Task.WhenAll(activeAcceptTasks.Keys).WaitAsync(TimeSpan.FromSeconds(2)).ConfigureAwait(false); } catch { /* ignore */ }
            }
        }
    }

    private async Task HandleInboundReverseClientAsync(
        TcpClient client,
        X509Certificate2 serverCert,
        string remoteIp,
        CancellationToken serviceCt)
    {
        var transport = new TlsTcpTransport();
        ProtocolSession? candidateSession = null;
        string candidateSessionId = Guid.NewGuid().ToString("D");

        try
        {
            await transport.AcceptServerAsync(client, serverCert, serviceCt).ConfigureAwait(false);

            var config = await _configStore.LoadOrCreateAsync(serviceCt).ConfigureAwait(false);
            byte[] secretBytes = AuthHelper.DecodeSecretBase64(config.Secret.Trim());

            candidateSession = new ProtocolSession(
                transport: transport,
                role: SessionRole.Responder,
                localDeviceId: config.DeviceId,
                localDeviceName: config.DeviceName,
                secretBytes: secretBytes,
                logger: _loggerFactory.CreateLogger<ProtocolSession>(),
                sessionId: candidateSessionId,
                readIdleTimeout: _readIdleTimeout,
                enableUdpMedia: _enableUdpMedia && config.PreferUdpMedia,
                preferredUdpPort: _preferredUdpPort,
                peerAdmissionValidator: (peerId, peerName) =>
                    ValidateAndReserveReversePeer(candidateSessionId, peerId, peerName, remoteIp));

            bool authed = await candidateSession.StartAndAuthenticateAsync(serviceCt).ConfigureAwait(false);
            if (!authed)
            {
                if (candidateSession.LocalAuthRejectReason is not null)
                {
                    _logger.LogInformation(
                        "Rejected inbound phone {RemoteIp} during handshake ({Reason})",
                        remoteIp,
                        candidateSession.LocalAuthRejectReason);
                }
                else
                {
                    RecordAuthFailure(remoteIp);
                }
                await candidateSession.DisposeAsync().ConfigureAwait(false);
                return;
            }

            ClearAuthFailures(remoteIp);

            string localIp = transport.LocalIp ?? "unknown";
            var usbAdapterIps = GetUsbAdapterIpv4Set(config.UsbInterfacePatterns);
            bool isUsb = usbAdapterIps.Contains(localIp);
            string resolverId = isUsb ? "tls-usb" : "tls-lan";
            int priority = isUsb ? 1 : 3;

            var endpoint = new Endpoint(
                Host: remoteIp,
                Port: ((IPEndPoint?)client.Client.RemoteEndPoint)?.Port ?? 0,
                TransportId: TlsTcpTransport.TransportIdValue,
                ResolverId: resolverId,
                Priority: priority,
                DeviceId: candidateSession.State.PeerDeviceId);

            await ActivateReverseSessionAsync(endpoint, candidateSession, transport.TlsProtocol, serviceCt).ConfigureAwait(false);
        }
        catch (OperationCanceledException)
        {
            if (candidateSession is not null) await candidateSession.DisposeAsync().ConfigureAwait(false);
            else transport.Dispose();
        }
        catch (Exception ex)
        {
            if (candidateSession?.LocalAuthRejectReason is null)
            {
                RecordAuthFailure(remoteIp);
                _logger.LogWarning("Inbound TLS handshake failed from {RemoteIp}: {Message}", remoteIp, ex.Message);
            }
            if (candidateSession is not null) await candidateSession.DisposeAsync().ConfigureAwait(false);
            else transport.Dispose();
        }
        finally
        {
            ReleasePendingReservation(candidateSessionId);
        }
    }

    private string? ValidateAndReserveReversePeer(
        string reservationSessionId,
        string peerDeviceId,
        string peerDeviceName,
        string remoteIp)
    {
        bool waitingChanged = false;
        var now = DateTimeOffset.UtcNow;
        long nowTick = Environment.TickCount64;
        string displayName = string.IsNullOrWhiteSpace(peerDeviceName) ? peerDeviceId : peerDeviceName;

        try
        {
            lock (_gate)
            {
                waitingChanged |= PruneExpiredWaitingPeersLocked(now);

                if (_switchTargetDeviceId is not null && nowTick >= _switchTargetExpiresTickMs)
                {
                    _switchTargetDeviceId = null;
                    _switchTargetDeviceName = null;
                    _switchTargetExpiresTickMs = 0;
                }

                bool hasLiveActive = _activeReverseSession is not null &&
                    _activeReverseSession.State.Status == SessionStatus.Authenticated &&
                    !_activeReverseSession.Completion.IsCompleted;

                if (_switchTargetDeviceId is not null &&
                    !string.Equals(_switchTargetDeviceId, peerDeviceId, StringComparison.Ordinal))
                {
                    RecordWaitingPeerLocked(peerDeviceId, displayName, remoteIp, now, ref waitingChanged);
                    return ProtocolConstants.FormatBusyAuthFailReason(_switchTargetDeviceName);
                }

                if (_switchTargetDeviceId is null)
                {
                    string? activeDeviceId = _activeReverseSession?.State.PeerDeviceId;
                    if (hasLiveActive &&
                        !string.IsNullOrEmpty(activeDeviceId) &&
                        !string.Equals(activeDeviceId, peerDeviceId, StringComparison.Ordinal))
                    {
                        RecordWaitingPeerLocked(peerDeviceId, displayName, remoteIp, now, ref waitingChanged);
                        return ProtocolConstants.FormatBusyAuthFailReason(_activeReverseSession?.State.PeerName);
                    }

                    if (_pendingPeerDeviceId is not null &&
                        !string.Equals(_pendingPeerDeviceId, peerDeviceId, StringComparison.Ordinal))
                    {
                        RecordWaitingPeerLocked(peerDeviceId, displayName, remoteIp, now, ref waitingChanged);
                        return ProtocolConstants.FormatBusyAuthFailReason(_pendingPeerName);
                    }
                }

                _pendingPeerDeviceId = peerDeviceId;
                _pendingPeerName = displayName;
                _pendingReservationSessionId = reservationSessionId;
                if (_waitingPeers.Remove(peerDeviceId))
                {
                    waitingChanged = true;
                }
                return null;
            }
        }
        finally
        {
            if (waitingChanged)
            {
                WaitingPeersChanged?.Invoke();
            }
        }
    }

    private void ReleasePendingReservation(string reservationSessionId)
    {
        lock (_gate)
        {
            if (string.Equals(_pendingReservationSessionId, reservationSessionId, StringComparison.Ordinal))
            {
                _pendingPeerDeviceId = null;
                _pendingPeerName = null;
                _pendingReservationSessionId = null;
            }
        }
    }

    private void RecordWaitingPeerLocked(
        string deviceId,
        string deviceName,
        string remoteIp,
        DateTimeOffset now,
        ref bool waitingChanged)
    {
        if (!_waitingPeers.TryGetValue(deviceId, out var existing) ||
            !string.Equals(existing.DeviceName, deviceName, StringComparison.Ordinal) ||
            !string.Equals(existing.RemoteIp, remoteIp, StringComparison.Ordinal))
        {
            waitingChanged = true;
        }
        _waitingPeers[deviceId] = new WaitingPeerInfo(deviceId, deviceName, remoteIp, now);
    }

    private bool PruneExpiredWaitingPeersLocked(DateTimeOffset now)
    {
        if (_waitingPeers.Count == 0) return false;
        List<string>? expired = null;
        foreach (var kvp in _waitingPeers)
        {
            if (now - kvp.Value.LastSeenUtc > WaitingPeerTtl)
            {
                expired ??= new List<string>();
                expired.Add(kvp.Key);
            }
        }
        if (expired is null) return false;
        foreach (string key in expired)
        {
            _waitingPeers.Remove(key);
        }
        return true;
    }

    private async Task ActivateReverseSessionAsync(
        Endpoint newEndpoint,
        ProtocolSession newSession,
        string? tlsProtocol,
        CancellationToken ct)
    {
        await _sessionTransitionGate.WaitAsync(ct).ConfigureAwait(false);
        string? rejectedByName = null;
        bool waitingChanged = false;
        try
        {
            ProtocolSession? oldSession;
            Endpoint? oldEndpoint;
            CancellationTokenSource? oldMonitorCts;

            lock (_gate)
            {
                string? newDeviceId = newSession.State.PeerDeviceId;
                bool hasLiveActive = _activeReverseSession is not null &&
                    _activeReverseSession.State.Status == SessionStatus.Authenticated &&
                    !_activeReverseSession.Completion.IsCompleted;
                string? activeDeviceId = _activeReverseSession?.State.PeerDeviceId;

                if (hasLiveActive &&
                    !string.IsNullOrEmpty(activeDeviceId) &&
                    !string.Equals(activeDeviceId, newDeviceId, StringComparison.Ordinal))
                {
                    rejectedByName = _activeReverseSession?.State.PeerName ?? "another device";
                    if (!string.IsNullOrEmpty(newDeviceId))
                    {
                        string displayName = string.IsNullOrWhiteSpace(newSession.State.PeerName)
                            ? newDeviceId
                            : newSession.State.PeerName!;
                        RecordWaitingPeerLocked(newDeviceId, displayName, newEndpoint.Host, DateTimeOffset.UtcNow, ref waitingChanged);
                    }
                    oldSession = null;
                    oldEndpoint = null;
                    oldMonitorCts = null;
                }
                else
                {
                    oldSession = _activeReverseSession;
                    oldEndpoint = _activeReverseEndpoint;
                    oldMonitorCts = _activeMonitorCts;
                    _activeReverseSession = newSession;
                    _activeReverseEndpoint = newEndpoint;
                    _activeMonitorCts = new CancellationTokenSource();

                    if (_switchTargetDeviceId is not null &&
                        string.Equals(_switchTargetDeviceId, newDeviceId, StringComparison.Ordinal))
                    {
                        _switchTargetDeviceId = null;
                        _switchTargetDeviceName = null;
                        _switchTargetExpiresTickMs = 0;
                    }
                    if (!string.IsNullOrEmpty(newDeviceId) && _waitingPeers.Remove(newDeviceId))
                    {
                        waitingChanged = true;
                    }
                }
            }

            if (rejectedByName is not null)
            {
                _logger.LogInformation(
                    "Rejecting concurrent reverse session {SessionId} ({PeerName}); active phone is {ActivePeer}",
                    newSession.SessionId,
                    newSession.State.PeerName ?? newEndpoint.Host,
                    rejectedByName);
                try
                {
                    await newSession.SendByeAndCloseAsync(
                        ProtocolConstants.FormatBusyAuthFailReason(rejectedByName),
                        CancellationToken.None).ConfigureAwait(false);
                    await newSession.DisposeAsync().ConfigureAwait(false);
                }
                catch { /* ignore */ }
                return;
            }

            oldMonitorCts?.Cancel();
            oldMonitorCts?.Dispose();

            if (oldSession is not null)
            {
                if (_orchestrator is not null)
                {
                    await _orchestrator.OnSessionMigratedAsync(newSession, ct).ConfigureAwait(false);
                }
                else
                {
                    await _featureRegistry.MigrateAllAsync(newSession, ct).ConfigureAwait(false);
                }
                try
                {
                    await oldSession.SendByeAndCloseAsync("replaced_by_new_session", CancellationToken.None).ConfigureAwait(false);
                    await oldSession.DisposeAsync().ConfigureAwait(false);
                }
                catch { /* ignore */ }
                _logger.LogInformation(
                    "Reverse TLS handover: {OldTransport}({OldHost}) -> {NewTransport}({NewHost}) [{Tls}]",
                    oldEndpoint?.ResolverId ?? "tls",
                    oldEndpoint?.Host ?? "?",
                    newEndpoint.ResolverId ?? "tls",
                    newEndpoint.Host,
                    tlsProtocol ?? "TLS");
            }
            else
            {
                if (_orchestrator is not null)
                {
                    await _orchestrator.OnSessionConnectedAsync(newSession, ct).ConfigureAwait(false);
                }
                else
                {
                    await _featureRegistry.StartAllAsync(newSession, ct).ConfigureAwait(false);
                }
                _logger.LogInformation(
                    "Phone connected via reverse {Resolver} ({Host}, tls={Tls}, peer={PeerName})",
                    newEndpoint.ResolverId ?? "tls",
                    newEndpoint.Host,
                    tlsProtocol ?? "TLS",
                    newSession.State.PeerName ?? "Phone");
            }

            await SaveLastKnownSafelyAsync(newEndpoint, newSession.State.PeerDeviceId, ct).ConfigureAwait(false);

            string peerName = newSession.State.PeerName ?? "Phone";
            string label = $"{newEndpoint.ResolverId ?? "tls"} ({newEndpoint.Host})";
            AttachStatusTracking(newSession, newEndpoint, peerName, $"Connected via {label}");
            SetStatus(
                ConnectionState.Connected,
                newEndpoint.Host,
                peerName,
                $"Connected via {label}",
                newSession.RttStats,
                newEndpoint.ResolverId,
                newEndpoint.Priority,
                newEndpoint.TransportId,
                tlsProtocol,
                newSession.IsUdpActive);

            CancellationToken monitorToken;
            lock (_gate) monitorToken = _activeMonitorCts!.Token;
            _ = Task.Run(() => MonitorReverseSessionCompletionAsync(newSession, monitorToken), CancellationToken.None);
        }
        finally
        {
            _sessionTransitionGate.Release();
            if (waitingChanged)
            {
                WaitingPeersChanged?.Invoke();
            }
        }
    }

    private async Task MonitorReverseSessionCompletionAsync(ProtocolSession session, CancellationToken ct)
    {
        try
        {
            await session.Completion.WaitAsync(ct).ConfigureAwait(false);
        }
        catch (OperationCanceledException)
        {
            return;
        }
        catch { /* ignore */ }

        bool notifyWaiting = false;
        await _sessionTransitionGate.WaitAsync(CancellationToken.None).ConfigureAwait(false);
        try
        {
            bool isStillActive;
            lock (_gate)
            {
                isStillActive = ReferenceEquals(_activeReverseSession, session);
                if (isStillActive)
                {
                    _activeReverseSession = null;
                    _activeReverseEndpoint = null;
                    _activeMonitorCts?.Dispose();
                    _activeMonitorCts = null;
                    notifyWaiting = _waitingPeers.Count > 0;
                }
            }

            if (!isStillActive) return;

            if (_orchestrator is not null)
            {
                await _orchestrator.OnSessionDisconnectedAsync(CancellationToken.None).ConfigureAwait(false);
            }
            else
            {
                await _featureRegistry.StopAllAsync(CancellationToken.None).ConfigureAwait(false);
            }
            await session.DisposeAsync().ConfigureAwait(false);

            int? listenPort = ActiveListenPort;
            SetStatus(ConnectionState.Idle, detail: listenPort is int p ? $"Listening TLS :{p} (waiting for phone)" : "Disconnected");
        }
        finally
        {
            _sessionTransitionGate.Release();
            if (notifyWaiting)
            {
                WaitingPeersChanged?.Invoke();
            }
        }
    }

    private async Task CloseActiveReverseSessionAsync(string reason)
    {
        await _sessionTransitionGate.WaitAsync(CancellationToken.None).ConfigureAwait(false);
        try
        {
            ProtocolSession? session;
            CancellationTokenSource? monCts;
            lock (_gate)
            {
                session = _activeReverseSession;
                _activeReverseSession = null;
                _activeReverseEndpoint = null;
                monCts = _activeMonitorCts;
                _activeMonitorCts = null;
            }
            monCts?.Cancel();
            monCts?.Dispose();

            if (session is not null)
            {
                if (_orchestrator is not null)
                {
                    await _orchestrator.OnSessionDisconnectedAsync(CancellationToken.None).ConfigureAwait(false);
                }
                else
                {
                    await _featureRegistry.StopAllAsync(CancellationToken.None).ConfigureAwait(false);
                }
                await session.SendByeAndCloseAsync(reason, CancellationToken.None).ConfigureAwait(false);
                await session.DisposeAsync().ConfigureAwait(false);
            }
        }
        finally
        {
            _sessionTransitionGate.Release();
        }
    }

    private bool IsIpBlocked(string ip)
    {
        if (!_authThrottles.TryGetValue(ip, out var entry)) return false;
        long now = Environment.TickCount64;
        return entry.BlockedUntilTickMs > now;
    }

    private void RecordAuthFailure(string ip)
    {
        long now = Environment.TickCount64;
        var entry = _authThrottles.GetOrAdd(ip, _ => new IpAuthThrottle { WindowStartTickMs = now });
        lock (entry)
        {
            if (now - entry.WindowStartTickMs > 60_000)
            {
                entry.WindowStartTickMs = now;
                entry.Failures = 0;
            }
            entry.Failures++;
            if (entry.Failures >= 5)
            {
                entry.BlockedUntilTickMs = now + 15_000;
                entry.Failures = 0;
                _logger.LogWarning("Rate-limiting IP {Ip} for 15s after repeated TLS/auth failures", ip);
            }
        }
    }

    private void ClearAuthFailures(string ip) => _authThrottles.TryRemove(ip, out _);

    private static HashSet<string> GetUsbAdapterIpv4Set(IReadOnlyList<string> patterns)
    {
        var result = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        foreach (var nic in UsbTetherResolver.EnumerateSystemInterfaces())
        {
            if (!nic.IsUp || nic.IsLoopback) continue;
            bool matches = patterns.Any(p =>
                !string.IsNullOrWhiteSpace(p) &&
                (nic.Description.Contains(p, StringComparison.OrdinalIgnoreCase) ||
                 nic.Name.Contains(p, StringComparison.OrdinalIgnoreCase)));
            if (!matches || nic.Ipv4Addresses is null) continue;
            foreach (string ip in nic.Ipv4Addresses)
            {
                result.Add(ip);
            }
        }
        return result;
    }

    private async Task RunLegacyOutboundLoopAsync(CancellationToken ct)
    {
        TimeSpan backoff = TimeSpan.FromSeconds(1);
        TimeSpan maxBackoff = TimeSpan.FromSeconds(5);
        long? lastDisconnectTicks = null;
        var resumeFeatures = new HashSet<string>(StringComparer.Ordinal);

        while (!ct.IsCancellationRequested)
        {
            AgentConfigModel config;
            try
            {
                config = await _configStore.LoadOrCreateAsync(ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException) { break; }
            catch (Exception ex)
            {
                _logger.LogError(ex, "Failed loading config.json");
                await WaitBackoffOrNetworkChangeAsync(TimeSpan.FromSeconds(2), ct).ConfigureAwait(false);
                continue;
            }

            byte[] secretBytes;
            try
            {
                secretBytes = AuthHelper.DecodeSecretBase64(config.Secret.Trim());
            }
            catch (Exception ex)
            {
                _logger.LogError("Invalid secret in config.json: {Message}", ex.Message);
                SetStatus(ConnectionState.Idle, detail: "Invalid secret");
                await WaitBackoffOrNetworkChangeAsync(TimeSpan.FromSeconds(5), ct).ConfigureAwait(false);
                continue;
            }

            if (_resolvers.Count == 0)
            {
                _logger.LogWarning("No IEndpointResolver registered; staying Idle");
                SetStatus(ConnectionState.Idle, detail: "No endpoint resolvers");
                await WaitBackoffOrNetworkChangeAsync(TimeSpan.FromSeconds(5), ct).ConfigureAwait(false);
                continue;
            }

            Endpoint? currentEndpoint = null;
            ProtocolSession? currentSession = null;
            var connectSw = Stopwatch.StartNew();

            try
            {
                lock (_gate) _networkChangePending = false;
                SetStatus(ConnectionState.Connecting, detail: "Discovering phone endpoint...");
                var winner = await ResolveAndConnectFirstAuthWinsAsync(config, secretBytes, ct).ConfigureAwait(false);
                if (winner is null)
                {
                    throw new InvalidOperationException("No reachable/authenticated endpoint found");
                }

                (currentEndpoint, currentSession) = winner.Value;
                backoff = TimeSpan.FromSeconds(1);
                string peerName = currentSession.State.PeerName ?? "Phone";
                string label = $"{currentEndpoint.ResolverId ?? currentEndpoint.TransportId} ({currentEndpoint.Host}:{currentEndpoint.Port})";

                _logger.LogInformation(
                    "Connected via {Resolver} ({Host}:{Port}, transport={Transport}, priority={Priority}) in {ElapsedMs}ms (peer={PeerName})",
                    currentEndpoint.ResolverId ?? "unknown",
                    currentEndpoint.Host,
                    currentEndpoint.Port,
                    currentEndpoint.TransportId,
                    currentEndpoint.Priority,
                    connectSw.ElapsedMilliseconds,
                    peerName);

                if (lastDisconnectTicks is long discTicks)
                {
                    double fallbackMs = (Stopwatch.GetTimestamp() - discTicks) * 1000.0 / Stopwatch.Frequency;
                    _logger.LogInformation(
                        "Reconnection/fallback completed in {FallbackMs:F0}ms via {Resolver} ({Host})",
                        fallbackMs,
                        currentEndpoint.ResolverId ?? currentEndpoint.TransportId,
                        currentEndpoint.Host);
                    lastDisconnectTicks = null;
                }

                await SaveLastKnownSafelyAsync(currentEndpoint, currentSession.State.PeerDeviceId, ct).ConfigureAwait(false);
                if (_orchestrator is not null)
                {
                    await _orchestrator.OnSessionConnectedAsync(currentSession, ct).ConfigureAwait(false);
                }
                else
                {
                    await _featureRegistry.StartAllAsync(currentSession, ct).ConfigureAwait(false);
                    if (resumeFeatures.Count > 0)
                    {
                        var toResume = resumeFeatures.ToList();
                        resumeFeatures.Clear();
                        await ResumeStreamingFeaturesAsync(toResume, ct).ConfigureAwait(false);
                    }
                }

                AttachStatusTracking(currentSession, currentEndpoint, peerName, $"Connected via {label}");
                SetStatus(
                    ConnectionState.Connected,
                    currentEndpoint.Host,
                    peerName,
                    $"Connected via {label}",
                    resolverId: currentEndpoint.ResolverId,
                    priority: currentEndpoint.Priority,
                    transportId: currentEndpoint.TransportId,
                    tlsProtocol: currentSession.TlsProtocol,
                    udpActive: currentSession.IsUdpActive);

                int minResolverPriority = _resolvers[0].Priority;
                while (!ct.IsCancellationRequested)
                {
                    Task completionTask = currentSession.Completion;
                    Task triggerTask = WaitForProbeTriggerAsync(ct);

                    await Task.WhenAny(completionTask, triggerTask).ConfigureAwait(false);

                    if (completionTask.IsCompleted)
                    {
                        break;
                    }

                    if (currentEndpoint.Priority <= minResolverPriority)
                    {
                        continue;
                    }

                    var migrated = await TryMigrateToHigherPriorityAsync(
                        currentEndpoint, config, secretBytes, ct).ConfigureAwait(false);
                    if (migrated is null)
                    {
                        continue;
                    }

                    var (newEndpoint, newSession) = migrated.Value;
                    var oldSession = currentSession;
                    var oldEndpoint = currentEndpoint;

                    var migSw = Stopwatch.StartNew();
                    if (_orchestrator is not null)
                    {
                        await _orchestrator.OnSessionMigratedAsync(newSession, ct).ConfigureAwait(false);
                    }
                    else
                    {
                        await _featureRegistry.MigrateAllAsync(newSession, ct).ConfigureAwait(false);
                    }

                    currentEndpoint = newEndpoint;
                    currentSession = newSession;

                    await SaveLastKnownSafelyAsync(newEndpoint, newSession.State.PeerDeviceId, ct).ConfigureAwait(false);

                    try
                    {
                        await oldSession.SendByeAndCloseAsync("migrated_to_higher_priority", CancellationToken.None)
                            .ConfigureAwait(false);
                        await oldSession.DisposeAsync().ConfigureAwait(false);
                    }
                    catch { /* ignore */ }

                    string newPeerName = newSession.State.PeerName ?? "Phone";
                    string newLabel = $"{newEndpoint.ResolverId ?? newEndpoint.TransportId} ({newEndpoint.Host}:{newEndpoint.Port})";
                    AttachStatusTracking(newSession, newEndpoint, newPeerName, $"Connected via {newLabel}");
                    SetStatus(
                        ConnectionState.Connected,
                        newEndpoint.Host,
                        newPeerName,
                        $"Connected via {newLabel}",
                        newSession.RttStats,
                        newEndpoint.ResolverId,
                        newEndpoint.Priority,
                        newEndpoint.TransportId,
                        newSession.TlsProtocol,
                        newSession.IsUdpActive);

                    _logger.LogInformation(
                        "Migrated session {OldTransport}({OldHost}) -> {NewTransport}({NewHost}) in {ElapsedMs}ms",
                        oldEndpoint.ResolverId ?? oldEndpoint.TransportId,
                        oldEndpoint.Host,
                        newEndpoint.ResolverId ?? newEndpoint.TransportId,
                        newEndpoint.Host,
                        migSw.ElapsedMilliseconds);
                }

                if (!ct.IsCancellationRequested)
                {
                    lastDisconnectTicks = Stopwatch.GetTimestamp();
                    CaptureActiveStreamingFeatures(resumeFeatures);
                }
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                break;
            }
            catch (Exception ex)
            {
                _logger.LogWarning("Connection cycle ended: {Message}", ex.Message);
                if (currentSession is not null && !ct.IsCancellationRequested)
                {
                    lastDisconnectTicks ??= Stopwatch.GetTimestamp();
                    CaptureActiveStreamingFeatures(resumeFeatures);
                }
            }
            finally
            {
                try
                {
                    if (_orchestrator is not null)
                    {
                        await _orchestrator.OnSessionDisconnectedAsync(CancellationToken.None).ConfigureAwait(false);
                    }
                    else
                    {
                        await _featureRegistry.StopAllAsync(CancellationToken.None).ConfigureAwait(false);
                    }
                }
                catch { /* ignore */ }
                if (currentSession is not null)
                {
                    await currentSession.DisposeAsync().ConfigureAwait(false);
                }
            }

            if (ct.IsCancellationRequested) break;

            SetStatus(
                ConnectionState.Reconnecting,
                currentEndpoint?.Host,
                detail: $"Retry in {backoff.TotalSeconds:0.#}s");
            _logger.LogInformation("Reconnecting in {Seconds:0.#}s (or immediately on NetworkChange)...", backoff.TotalSeconds);
            bool interruptedByNetChange = await WaitBackoffOrNetworkChangeAsync(backoff, ct).ConfigureAwait(false);
            if (interruptedByNetChange)
            {
                backoff = TimeSpan.FromSeconds(1);
            }
            else
            {
                backoff = TimeSpan.FromSeconds(Math.Min(maxBackoff.TotalSeconds, backoff.TotalSeconds * 2));
            }
        }
    }

    private async Task<(Endpoint Endpoint, ProtocolSession Session)?> ResolveAndConnectFirstAuthWinsAsync(
        AgentConfigModel config,
        byte[] secretBytes,
        CancellationToken ct)
    {
        using var raceCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        raceCts.CancelAfter(_resolutionAttemptTimeout);

        var winnerTcs = new TaskCompletionSource<(Endpoint, ProtocolSession)>(TaskCreationOptions.RunContinuationsAsynchronously);
        var inFlightEndpoints = new ConcurrentDictionary<string, byte>(StringComparer.OrdinalIgnoreCase);
        var dialTasks = new ConcurrentBag<Task>();

        async Task TryDialEndpointAsync(Endpoint endpoint)
        {
            if (raceCts.IsCancellationRequested) return;
            ITransport transport = _transportFactory();
            ProtocolSession? session = null;
            try
            {
                await transport.OpenAsync(endpoint, raceCts.Token).ConfigureAwait(false);

                SetStatus(
                    ConnectionState.Authenticating,
                    endpoint.Host,
                    detail: $"Authenticating via {endpoint.ResolverId ?? endpoint.TransportId}",
                    resolverId: endpoint.ResolverId,
                    priority: endpoint.Priority,
                    transportId: endpoint.TransportId);

                session = new ProtocolSession(
                    transport: transport,
                    role: SessionRole.Initiator,
                    localDeviceId: config.DeviceId,
                    localDeviceName: config.DeviceName,
                    secretBytes: secretBytes,
                    logger: _loggerFactory.CreateLogger<ProtocolSession>(),
                    readIdleTimeout: _readIdleTimeout,
                    enableUdpMedia: _enableUdpMedia && config.PreferUdpMedia,
                    preferredUdpPort: _preferredUdpPort);

                bool authed = await session.StartAndAuthenticateAsync(raceCts.Token).ConfigureAwait(false);
                if (!authed)
                {
                    await session.DisposeAsync().ConfigureAwait(false);
                    return;
                }

                if (winnerTcs.TrySetResult((endpoint, session)))
                {
                    raceCts.Cancel();
                }
                else
                {
                    await session.SendByeAndCloseAsync("lost_connection_race", CancellationToken.None).ConfigureAwait(false);
                    await session.DisposeAsync().ConfigureAwait(false);
                }
            }
            catch
            {
                if (session is not null)
                {
                    await session.DisposeAsync().ConfigureAwait(false);
                }
                else
                {
                    try { await transport.CloseAsync(CancellationToken.None).ConfigureAwait(false); } catch { /* ignore */ }
                }
            }
        }

        var resolverTasks = _resolvers.Select(async resolver =>
        {
            try
            {
                if (resolver.StartDelay > TimeSpan.Zero)
                {
                    await Task.Delay(resolver.StartDelay, raceCts.Token).ConfigureAwait(false);
                }

                var endpoints = await resolver.ResolveAsync(config.PhoneHost, raceCts.Token).ConfigureAwait(false);
                foreach (var ep in endpoints)
                {
                    if (raceCts.IsCancellationRequested) break;
                    string key = $"{ep.Host}:{ep.Port}";
                    if (inFlightEndpoints.TryAdd(key, 0))
                    {
                        var normalized = ep with
                        {
                            ResolverId = ep.ResolverId ?? resolver.Id,
                            Priority = ep.Priority == int.MaxValue ? resolver.Priority : ep.Priority
                        };
                        dialTasks.Add(TryDialEndpointAsync(normalized));
                    }
                }
            }
            catch (OperationCanceledException)
            {
                // Winner found or cancelled.
            }
            catch (Exception ex)
            {
                _logger.LogDebug(ex, "Resolver '{ResolverId}' failed", resolver.Id);
            }
        }).ToArray();

        _ = Task.Run(async () =>
        {
            try
            {
                await Task.WhenAll(resolverTasks).ConfigureAwait(false);
                await Task.WhenAll(dialTasks.ToArray()).ConfigureAwait(false);
            }
            catch { /* ignore */ }
            finally
            {
                winnerTcs.TrySetResult(default);
            }
        }, CancellationToken.None);

        try
        {
            var result = await winnerTcs.Task.WaitAsync(ct).ConfigureAwait(false);
            if (result.Item2 is null)
            {
                return null;
            }
            return result;
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            raceCts.Cancel();
            throw;
        }
    }

    private async Task<(Endpoint Endpoint, ProtocolSession Session)?> TryMigrateToHigherPriorityAsync(
        Endpoint currentEndpoint,
        AgentConfigModel config,
        byte[] secretBytes,
        CancellationToken ct)
    {
        var higherResolvers = _resolvers
            .Where(r => r.Priority < currentEndpoint.Priority &&
                        !string.Equals(r.Id, LastKnownResolver.ResolverId, StringComparison.Ordinal))
            .ToList();
        if (higherResolvers.Count == 0) return null;

        foreach (var resolver in higherResolvers)
        {
            IReadOnlyList<Endpoint> candidates;
            try
            {
                candidates = await resolver.ResolveAsync(config.PhoneHost, ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                throw;
            }
            catch (Exception ex)
            {
                _logger.LogDebug(ex, "Higher-priority probe failed for resolver '{ResolverId}'", resolver.Id);
                continue;
            }

            foreach (var candidate in candidates)
            {
                if (string.Equals(candidate.Host, currentEndpoint.Host, StringComparison.OrdinalIgnoreCase) &&
                    candidate.Port == currentEndpoint.Port)
                {
                    continue;
                }

                var normalized = candidate with
                {
                    ResolverId = candidate.ResolverId ?? resolver.Id,
                    Priority = candidate.Priority == int.MaxValue ? resolver.Priority : candidate.Priority
                };

                _logger.LogInformation(
                    "Detected higher-priority endpoint {Host}:{Port} via {Resolver} (priority {NewPrio} < {OldPrio}); migrating...",
                    normalized.Host, normalized.Port, normalized.ResolverId, normalized.Priority, currentEndpoint.Priority);

                ITransport transport = _transportFactory();
                ProtocolSession? session = null;
                try
                {
                    await transport.OpenAsync(normalized, ct).ConfigureAwait(false);
                    session = new ProtocolSession(
                        transport: transport,
                        role: SessionRole.Initiator,
                        localDeviceId: config.DeviceId,
                        localDeviceName: config.DeviceName,
                        secretBytes: secretBytes,
                        logger: _loggerFactory.CreateLogger<ProtocolSession>(),
                        readIdleTimeout: _readIdleTimeout,
                        enableUdpMedia: _enableUdpMedia && config.PreferUdpMedia,
                        preferredUdpPort: _preferredUdpPort);

                    bool authed = await session.StartAndAuthenticateAsync(ct).ConfigureAwait(false);
                    if (!authed)
                    {
                        await session.DisposeAsync().ConfigureAwait(false);
                        continue;
                    }

                    return (normalized, session);
                }
                catch (OperationCanceledException) when (ct.IsCancellationRequested)
                {
                    if (session is not null) await session.DisposeAsync().ConfigureAwait(false);
                    else try { await transport.CloseAsync(CancellationToken.None).ConfigureAwait(false); } catch { /* ignore */ }
                    throw;
                }
                catch (Exception ex)
                {
                    _logger.LogWarning("Higher-priority migration attempt to {Host}:{Port} failed: {Message}",
                        normalized.Host, normalized.Port, ex.Message);
                    if (session is not null) await session.DisposeAsync().ConfigureAwait(false);
                    else try { await transport.CloseAsync(CancellationToken.None).ConfigureAwait(false); } catch { /* ignore */ }
                }
            }
        }

        return null;
    }

    private void AttachStatusTracking(ProtocolSession session, Endpoint endpoint, string peerName, string detail)
    {
        session.RttStatsChanged += stats =>
        {
            if (Status.State == ConnectionState.Connected &&
                string.Equals(Status.PhoneHost, endpoint.Host, StringComparison.OrdinalIgnoreCase))
            {
                SetStatus(
                    ConnectionState.Connected,
                    endpoint.Host,
                    peerName,
                    detail,
                    stats,
                    endpoint.ResolverId,
                    endpoint.Priority,
                    endpoint.TransportId,
                    session.TlsProtocol,
                    session.IsUdpActive);
            }
        };
    }

    private void CaptureActiveStreamingFeatures(HashSet<string> target)
    {
        target.Clear();
        if (_featureRegistry.Get(MicFeature.FeatureId) is MicFeature { IsStreaming: true })
        {
            target.Add(MicFeature.FeatureId);
        }
        if (_featureRegistry.Get(PcAudioFeature.FeatureId) is PcAudioFeature { IsStreaming: true })
        {
            target.Add(PcAudioFeature.FeatureId);
        }
        if (_featureRegistry.Get(PhoneAudioFeature.FeatureId) is PhoneAudioFeature { IsStreaming: true })
        {
            target.Add(PhoneAudioFeature.FeatureId);
        }
    }

    private Task ResumeStreamingFeaturesAsync(IReadOnlyList<string> features, CancellationToken ct) =>
        Task.CompletedTask;

    private async Task SaveLastKnownSafelyAsync(Endpoint endpoint, string? peerDeviceId, CancellationToken ct)
    {
        try
        {
            await _configStore.SaveLastKnownEndpointAsync(endpoint.Host, endpoint.Port, peerDeviceId, ct)
                .ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "Failed saving last-known endpoint");
        }
    }

    private async Task WaitForProbeTriggerAsync(CancellationToken ct)
    {
        await _probeSignal.WaitAsync(_higherPriorityProbeInterval, ct).ConfigureAwait(false);
    }

    private async Task<bool> WaitBackoffOrNetworkChangeAsync(TimeSpan delay, CancellationToken ct)
    {
        using var localCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        lock (_gate)
        {
            if (_networkChangePending)
            {
                _networkChangePending = false;
                return true;
            }
            _backoffCts = localCts;
        }
        try
        {
            await Task.Delay(delay, localCts.Token).ConfigureAwait(false);
            return false;
        }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested)
        {
            lock (_gate) _networkChangePending = false;
            return true;
        }
        catch (OperationCanceledException)
        {
            return false;
        }
        finally
        {
            lock (_gate)
            {
                if (ReferenceEquals(_backoffCts, localCts))
                {
                    _backoffCts = null;
                }
            }
        }
    }

    private void SetStatus(
        ConnectionState state,
        string? phoneHost = null,
        string? peerName = null,
        string? detail = null,
        RttStats? rttStats = null,
        string? resolverId = null,
        int? priority = null,
        string? transportId = null,
        string? tlsProtocol = null,
        bool udpActive = false)
    {
        Status = new ConnectionStatus(
            state, phoneHost, peerName, detail, rttStats,
            resolverId, priority, transportId, tlsProtocol, udpActive);
    }
}
