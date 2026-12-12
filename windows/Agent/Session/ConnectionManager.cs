using System.Collections.Concurrent;
using System.Diagnostics;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;
using PhonePeriph.Agent.Config;
using PhonePeriph.Agent.Features;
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
    string? TransportId = null);

/// <summary>
/// Manages automatic endpoint discovery (parallel staggered <see cref="IEndpointResolver"/> race),
/// first-authenticated-wins selection, seamless higher-priority transport migration,
/// OS <see cref="INetworkChangeMonitor"/> re-resolution, and reconnect backoff.
/// </summary>
public sealed class ConnectionManager
{
    private readonly AgentConfigStore _configStore;
    private readonly IFeatureRegistry _featureRegistry;
    private readonly FeatureOrchestrator? _orchestrator;
    private readonly Func<ITransport> _transportFactory;
    private readonly IReadOnlyList<IEndpointResolver> _resolvers;
    private readonly INetworkChangeMonitor _networkChangeMonitor;
    private readonly ILoggerFactory _loggerFactory;
    private readonly ILogger<ConnectionManager> _logger;
    private readonly TimeSpan _higherPriorityProbeInterval;
    private readonly TimeSpan _resolutionAttemptTimeout;
    private readonly TimeSpan _readIdleTimeout;

    private readonly object _gate = new();
    private ConnectionStatus _status = new(ConnectionState.Idle);
    private CancellationTokenSource? _loopCts;
    private Task? _loopTask;
    private CancellationTokenSource? _backoffCts;
    private bool _networkChangePending;
    private readonly SemaphoreSlim _probeSignal = new(0, 1);

    [ActivatorUtilitiesConstructor]
    public ConnectionManager(
        AgentConfigStore configStore,
        IFeatureRegistry featureRegistry,
        FeatureOrchestrator orchestrator,
        Func<ITransport> transportFactory,
        IEnumerable<IEndpointResolver> resolvers,
        INetworkChangeMonitor networkChangeMonitor,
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
            orchestrator: orchestrator)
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
        FeatureOrchestrator? orchestrator = null)
    {
        _configStore = configStore;
        _featureRegistry = featureRegistry;
        _orchestrator = orchestrator;
        _transportFactory = transportFactory;
        _resolvers = resolvers.OrderBy(r => r.Priority).ThenBy(r => r.Id, StringComparer.Ordinal).ToList();
        _networkChangeMonitor = networkChangeMonitor;
        _loggerFactory = loggerFactory;
        _logger = loggerFactory.CreateLogger<ConnectionManager>();
        _higherPriorityProbeInterval = higherPriorityProbeInterval ?? TimeSpan.FromSeconds(3);
        _resolutionAttemptTimeout = resolutionAttemptTimeout ?? TimeSpan.FromSeconds(10);
        _readIdleTimeout = readIdleTimeout ?? TimeSpan.FromSeconds(4);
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

    public void Start()
    {
        lock (_gate)
        {
            if (_loopTask is not null) return;
            _networkChangeMonitor.NetworkChanged += OnNetworkChanged;
            _loopCts = new CancellationTokenSource();
            _loopTask = Task.Run(() => RunLoopAsync(_loopCts.Token));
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

        if (cts is not null)
        {
            cts.Cancel();
            if (task is not null)
            {
                try { await task.WaitAsync(ct).ConfigureAwait(false); } catch { /* ignore */ }
            }
            cts.Dispose();
        }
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

    private async Task RunLoopAsync(CancellationToken ct)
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
                    transportId: currentEndpoint.TransportId);

                // Stay connected, monitoring session completion + higher-priority endpoint migration.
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
                    catch { /* ignore old session cleanup errors */ }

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
                        newEndpoint.TransportId);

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
                    readIdleTimeout: _readIdleTimeout);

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
                        readIdleTimeout: _readIdleTimeout);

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
                    endpoint.TransportId);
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
        string? transportId = null)
    {
        Status = new ConnectionStatus(state, phoneHost, peerName, detail, rttStats, resolverId, priority, transportId);
    }
}
