using System.Collections.Concurrent;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;
using PhonePeriph.Agent.Config;
using PhonePeriph.Agent.Session;
using PhonePeriph.Protocol;

namespace PhonePeriph.Agent.Features;

/// <summary>
/// Coordinates shared settings synchronization and feature lifecycle (<c>desired = enabled &amp;&amp; connected</c>) on Windows.
/// Reports every local feature state transition to the peer via <see cref="ControlMessage.FeatureState"/>
/// and tracks remote feature states.
/// </summary>
public sealed class FeatureOrchestrator : IAsyncDisposable
{
    public static readonly IReadOnlyList<string> ManagedFeatures =
    [
        MicFeature.FeatureId,
        PcAudioFeature.FeatureId,
        PhoneAudioFeature.FeatureId
    ];

    public static readonly IReadOnlyList<string> OnDemandFeatures =
    [
        MouseFeature.FeatureId,
        KeyboardFeature.FeatureId
    ];

    public static readonly IReadOnlyList<string> ReportedFeatures =
    [
        ..ManagedFeatures,
        ..OnDemandFeatures
    ];

    private readonly IFeatureRegistry _featureRegistry;
    private readonly ISettingsStore _settingsStore;
    private readonly Func<CancellationToken, Task<string>> _deviceIdProvider;
    private readonly ILogger<FeatureOrchestrator> _logger;

    private readonly SemaphoreSlim _gate = new(1, 1);
    private readonly object _stateReportGate = new();
    private readonly ConcurrentDictionary<string, FeatureState> _remoteStates = new(StringComparer.Ordinal);
    private readonly Dictionary<string, FeatureState> _lastReportedStates = new(StringComparer.Ordinal);

    private SettingsDocument _currentSettings = SettingsDocument.Default();
    private bool _initialized;
    private string _localDeviceId = string.Empty;
    private ISession? _activeSession;
    private CancellationTokenSource? _controlRxCts;
    private Task? _controlRxTask;
    private volatile bool _isConnected;

    [ActivatorUtilitiesConstructor]
    public FeatureOrchestrator(
        IFeatureRegistry featureRegistry,
        AgentConfigStore configStore,
        ILogger<FeatureOrchestrator> logger)
        : this(
            featureRegistry,
            configStore,
            async ct => (await configStore.LoadOrCreateAsync(ct).ConfigureAwait(false)).DeviceId,
            logger)
    {
    }

    public FeatureOrchestrator(
        IFeatureRegistry featureRegistry,
        ISettingsStore settingsStore,
        Func<CancellationToken, Task<string>> deviceIdProvider,
        ILogger<FeatureOrchestrator> logger)
    {
        _featureRegistry = featureRegistry;
        _settingsStore = settingsStore;
        _deviceIdProvider = deviceIdProvider;
        _logger = logger;

        foreach (string id in ReportedFeatures)
        {
            _remoteStates[id] = FeatureState.Off;
        }

        _featureRegistry.FeatureStateChanged += OnLocalFeatureStateChanged;
    }

    public SettingsDocument CurrentSettings
    {
        get { lock (_stateReportGate) return _currentSettings; }
    }

    public bool IsConnected => _isConnected;

    public IReadOnlyDictionary<string, FeatureState> LocalStates => _featureRegistry.States;

    public IReadOnlyDictionary<string, FeatureState> RemoteStates => _remoteStates;

    public event Action<SettingsDocument>? SettingsChanged;
    public event Action? StatesChanged;

    public async Task InitializeAsync(CancellationToken ct = default)
    {
        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            await EnsureInitializedLockedAsync(ct).ConfigureAwait(false);
        }
        finally
        {
            _gate.Release();
        }
    }

    public async Task UpdateSettingsAsync(Action<SettingsDocumentBuilder> transform, CancellationToken ct = default)
    {
        ArgumentNullException.ThrowIfNull(transform);
        SettingsDocument updated;
        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            await EnsureInitializedLockedAsync(ct).ConfigureAwait(false);
            updated = CurrentSettings.LocalEdit(_localDeviceId, transform);
            await _settingsStore.SaveSharedSettingsAsync(updated, ct).ConfigureAwait(false);
            lock (_stateReportGate) _currentSettings = updated;

            _logger.LogInformation("Local settings updated: v={Version} by={UpdatedBy}", updated.Version, updated.UpdatedBy);
            if (_activeSession is not null)
            {
                await SendControlSafeAsync(_activeSession, updated.ToControlMessage(), ct).ConfigureAwait(false);
            }

            await ReconcileLockedAsync(ct).ConfigureAwait(false);
        }
        finally
        {
            _gate.Release();
        }

        SettingsChanged?.Invoke(updated);
        StatesChanged?.Invoke();
    }

    public Task SetFeatureEnabledAsync(string featureId, bool enabled, CancellationToken ct = default) =>
        UpdateSettingsAsync(b => b.SetFeatureEnabled(featureId, enabled), ct);

    public Task SetAllAudioEnabledAsync(bool enabled, CancellationToken ct = default) =>
        UpdateSettingsAsync(b =>
        {
            b.MicEnabled = enabled;
            b.PcAudioEnabled = enabled;
            b.PhoneAudioEnabled = enabled;
        }, ct);

    public Task SetMicSourceAsync(string source, CancellationToken ct = default) =>
        UpdateSettingsAsync(b => b.MicSource = source, ct);

    public Task SetMicGainAsync(double gain, CancellationToken ct = default) =>
        UpdateSettingsAsync(b => b.MicGain = Math.Clamp(gain, 0.0, 4.0), ct);

    public Task SetMouseSensitivityAsync(double sensitivity, CancellationToken ct = default) =>
        UpdateSettingsAsync(b => b.MouseSensitivity = Math.Clamp(sensitivity, 0.05, 20.0), ct);

    public Task SetMouseDeadzoneAsync(double deadzone, CancellationToken ct = default) =>
        UpdateSettingsAsync(b => b.MouseDeadzone = Math.Clamp(deadzone, 0.0, 1.0), ct);

    public Task SetAudioCodecAsync(string codec, CancellationToken ct = default) =>
        UpdateSettingsAsync(b => b.AudioCodec = SettingsDocument.NormalizeAudioCodec(codec), ct);

    public Task SetAudioFrameDurationMsAsync(int frameDurationMs, CancellationToken ct = default) =>
        UpdateSettingsAsync(b => b.AudioFrameDurationMs = SettingsDocument.NormalizeFrameDurationMs(frameDurationMs), ct);

    public Task SetMicBitrateKbpsAsync(int bitrateKbps, CancellationToken ct = default) =>
        UpdateSettingsAsync(b => b.MicBitrateKbps = Math.Clamp(bitrateKbps, SettingsDocument.MinMicBitrateKbps, SettingsDocument.MaxMicBitrateKbps), ct);

    public Task SetAudioBitrateKbpsAsync(int bitrateKbps, CancellationToken ct = default) =>
        UpdateSettingsAsync(b => b.AudioBitrateKbps = Math.Clamp(bitrateKbps, SettingsDocument.MinAudioBitrateKbps, SettingsDocument.MaxAudioBitrateKbps), ct);

    public Task SetOpusComplexityAsync(int complexity, CancellationToken ct = default) =>
        UpdateSettingsAsync(b => b.OpusComplexity = Math.Clamp(complexity, SettingsDocument.MinOpusComplexity, SettingsDocument.MaxOpusComplexity), ct);

    public Task SetOpusFecAsync(bool enabled, CancellationToken ct = default) =>
        UpdateSettingsAsync(b => b.OpusFec = enabled, ct);

    public Task SetJitterTargetMsAsync(int targetMs, CancellationToken ct = default) =>
        UpdateSettingsAsync(b => b.JitterTargetMs = Math.Clamp(targetMs, SettingsDocument.MinJitterTargetMs, SettingsDocument.MaxJitterTargetMs), ct);

    public Task SetPreferUdpMediaAsync(bool preferUdp, CancellationToken ct = default) =>
        UpdateSettingsAsync(b => b.TransportPreferUdpMedia = preferUdp, ct);

    public Task SetMousePollIntervalMsAsync(int pollIntervalMs, CancellationToken ct = default) =>
        UpdateSettingsAsync(b => b.MousePollIntervalMs = Math.Clamp(pollIntervalMs, SettingsDocument.MinMousePollIntervalMs, SettingsDocument.MaxMousePollIntervalMs), ct);

    public Task ApplyPresetAsync(SettingsPreset preset, CancellationToken ct = default) =>
        UpdateSettingsAsync(b => b.ApplyPreset(preset), ct);

    public async Task OnSessionConnectedAsync(ISession session, CancellationToken ct = default)
    {
        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            await EnsureInitializedLockedAsync(ct).ConfigureAwait(false);
            await DetachControlLoopLockedAsync().ConfigureAwait(false);

            lock (_stateReportGate)
            {
                _activeSession = session;
                _lastReportedStates.Clear();
            }
            session.PreferUdpMedia = CurrentSettings.TransportPreferUdpMedia;
            _isConnected = true;

            StartControlLoopLocked(session);

            await SendControlSafeAsync(session, CurrentSettings.ToControlMessage(), ct).ConfigureAwait(false);

            foreach (var kvp in _featureRegistry.Features)
            {
                if (!ManagedFeatures.Contains(kvp.Key, StringComparer.Ordinal) &&
                    !OnDemandFeatures.Contains(kvp.Key, StringComparer.Ordinal))
                {
                    await kvp.Value.StartAsync(session, ct).ConfigureAwait(false);
                }
            }

            await ReconcileLockedAsync(ct).ConfigureAwait(false);
        }
        finally
        {
            _gate.Release();
        }

        await ReportChangedFeatureStatesAsync(session).ConfigureAwait(false);
        StatesChanged?.Invoke();
    }

    public async Task OnSessionMigratedAsync(ISession newSession, CancellationToken ct = default)
    {
        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            await EnsureInitializedLockedAsync(ct).ConfigureAwait(false);
            await DetachControlLoopLockedAsync().ConfigureAwait(false);

            lock (_stateReportGate)
            {
                _activeSession = newSession;
                _lastReportedStates.Clear();
            }
            newSession.PreferUdpMedia = CurrentSettings.TransportPreferUdpMedia;
            _isConnected = true;

            StartControlLoopLocked(newSession);
            await SendControlSafeAsync(newSession, CurrentSettings.ToControlMessage(), ct).ConfigureAwait(false);

            var doc = CurrentSettings;
            foreach (var kvp in _featureRegistry.Features)
            {
                if (!ManagedFeatures.Contains(kvp.Key, StringComparer.Ordinal) &&
                    !OnDemandFeatures.Contains(kvp.Key, StringComparer.Ordinal))
                {
                    await kvp.Value.MigrateSessionAsync(newSession, ct).ConfigureAwait(false);
                }
                else if (ManagedFeatures.Contains(kvp.Key, StringComparer.Ordinal) &&
                         doc.IsFeatureEnabled(kvp.Key) &&
                         kvp.Value.State.Status != FeatureStatus.Off)
                {
                    await kvp.Value.MigrateSessionAsync(newSession, ct).ConfigureAwait(false);
                }
                else if (OnDemandFeatures.Contains(kvp.Key, StringComparer.Ordinal) &&
                         kvp.Value.State.Status != FeatureStatus.Off)
                {
                    await kvp.Value.MigrateSessionAsync(newSession, ct).ConfigureAwait(false);
                }
            }

            await ReconcileLockedAsync(ct).ConfigureAwait(false);
        }
        finally
        {
            _gate.Release();
        }

        await ReportChangedFeatureStatesAsync(newSession).ConfigureAwait(false);
        StatesChanged?.Invoke();
    }

    public async Task OnSessionDisconnectedAsync(CancellationToken ct = default)
    {
        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            await DetachControlLoopLockedAsync().ConfigureAwait(false);

            lock (_stateReportGate)
            {
                _activeSession = null;
                _lastReportedStates.Clear();
            }
            _isConnected = false;

            foreach (string id in ReportedFeatures)
            {
                _remoteStates[id] = FeatureState.Off;
            }

            await _featureRegistry.StopAllAsync(ct).ConfigureAwait(false);
        }
        finally
        {
            _gate.Release();
        }

        StatesChanged?.Invoke();
    }

    public async ValueTask DisposeAsync()
    {
        _featureRegistry.FeatureStateChanged -= OnLocalFeatureStateChanged;
        await DetachControlLoopLockedAsync().ConfigureAwait(false);
        _gate.Dispose();
    }

    private async Task EnsureInitializedLockedAsync(CancellationToken ct)
    {
        if (_initialized) return;
        _localDeviceId = await _deviceIdProvider(ct).ConfigureAwait(false);
        if (string.IsNullOrWhiteSpace(_localDeviceId))
        {
            _localDeviceId = "pc-unknown";
        }
        var loaded = await _settingsStore.GetSharedSettingsAsync(ct).ConfigureAwait(false);
        lock (_stateReportGate) _currentSettings = loaded;
        await ApplyNonLifecycleSettingsLockedAsync(loaded, ct).ConfigureAwait(false);
        _initialized = true;
        _logger.LogInformation(
            "Initialized FeatureOrchestrator deviceId={DeviceId} settings=v{Version} updatedBy={UpdatedBy}",
            _localDeviceId,
            loaded.Version,
            loaded.UpdatedBy);
        SettingsChanged?.Invoke(loaded);
    }

    private void StartControlLoopLocked(ISession session)
    {
        var cts = new CancellationTokenSource();
        _controlRxCts = cts;
        _controlRxTask = Task.Run(() => ListenControlLoopAsync(session, cts.Token), CancellationToken.None);
    }

    private async Task DetachControlLoopLockedAsync()
    {
        var cts = _controlRxCts;
        var task = _controlRxTask;
        _controlRxCts = null;
        _controlRxTask = null;

        if (cts is not null)
        {
            cts.Cancel();
            if (task is not null)
            {
                try { await task.WaitAsync(TimeSpan.FromSeconds(1)).ConfigureAwait(false); } catch { /* ignore */ }
            }
            cts.Dispose();
        }
    }

    private async Task ListenControlLoopAsync(ISession session, CancellationToken ct)
    {
        try
        {
            await foreach (var frame in session.IncomingFramesAsync(Channels.Control, ct).ConfigureAwait(false))
            {
                if (frame.Kind != 0) continue;
                ControlMessage msg;
                try { msg = ControlJson.Decode(frame.Payload); }
                catch { continue; }

                switch (msg)
                {
                    case ControlMessage.Settings settingsMsg:
                        await HandleRemoteSettingsAsync(session, settingsMsg, ct).ConfigureAwait(false);
                        break;
                    case ControlMessage.FeatureState fsMsg:
                        HandleRemoteFeatureState(fsMsg);
                        break;
                    case ControlMessage.StartFeature startMsg:
                        await HandleRemoteStartFeatureAsync(session, startMsg, ct).ConfigureAwait(false);
                        break;
                    case ControlMessage.StopFeature stopMsg:
                        await HandleRemoteStopFeatureAsync(session, stopMsg, ct).ConfigureAwait(false);
                        break;
                }
            }
        }
        catch (OperationCanceledException) { /* normal shutdown */ }
        catch (Exception ex)
        {
            _logger.LogError(ex, "FeatureOrchestrator control loop failed");
        }
    }

    private async Task HandleRemoteSettingsAsync(ISession session, ControlMessage.Settings msg, CancellationToken ct)
    {
        SettingsDocument? adopted = null;
        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            if (!ReferenceEquals(_activeSession, session)) return;
            await EnsureInitializedLockedAsync(ct).ConfigureAwait(false);

            var remote = SettingsDocument.FromControlMessage(msg);
            var merge = SettingsSync.Merge(CurrentSettings, remote);
            switch (merge.Decision)
            {
                case SettingsMergeDecision.AdoptRemote:
                    await _settingsStore.SaveSharedSettingsAsync(merge.Winning, ct).ConfigureAwait(false);
                    lock (_stateReportGate) _currentSettings = merge.Winning;
                    adopted = merge.Winning;
                    _logger.LogInformation(
                        "Adopted remote Settings v={Version} updatedBy={UpdatedBy}",
                        merge.Winning.Version,
                        merge.Winning.UpdatedBy);
                    await ReconcileLockedAsync(ct).ConfigureAwait(false);
                    break;

                case SettingsMergeDecision.KeepLocal:
                    _logger.LogInformation(
                        "Kept local Settings v={LocalVersion} (by={LocalBy}) over remote v={RemoteVersion} (by={RemoteBy})",
                        CurrentSettings.Version,
                        CurrentSettings.UpdatedBy,
                        remote.Version,
                        remote.UpdatedBy);
                    break;

                case SettingsMergeDecision.NoChange:
                    _logger.LogDebug("Remote Settings v={Version} matches local content", remote.Version);
                    break;
            }
        }
        finally
        {
            _gate.Release();
        }

        if (adopted is not null)
        {
            SettingsChanged?.Invoke(adopted);
            StatesChanged?.Invoke();
        }
    }

    private async Task HandleRemoteStartFeatureAsync(ISession session, ControlMessage.StartFeature msg, CancellationToken ct)
    {
        if (!OnDemandFeatures.Contains(msg.Feature, StringComparer.Ordinal)) return;

        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            if (!ReferenceEquals(_activeSession, session)) return;
            var feature = _featureRegistry.Get(msg.Feature);
            if (feature is null) return;
            _logger.LogInformation("Remote StartFeature({Feature}) received", msg.Feature);
            await feature.StartAsync(session, ct).ConfigureAwait(false);
        }
        finally
        {
            _gate.Release();
        }
    }

    private async Task HandleRemoteStopFeatureAsync(ISession session, ControlMessage.StopFeature msg, CancellationToken ct)
    {
        if (!OnDemandFeatures.Contains(msg.Feature, StringComparer.Ordinal)) return;

        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            if (!ReferenceEquals(_activeSession, session)) return;
            var feature = _featureRegistry.Get(msg.Feature);
            if (feature is null) return;
            _logger.LogInformation("Remote StopFeature({Feature}) received", msg.Feature);
            await feature.StopAsync(ct).ConfigureAwait(false);
        }
        finally
        {
            _gate.Release();
        }
    }

    private void HandleRemoteFeatureState(ControlMessage.FeatureState msg)
    {
        if (!ReportedFeatures.Contains(msg.Feature, StringComparer.Ordinal)) return;
        var parsed = FeatureStateWireCodec.FromWire(msg.State, msg.Detail);
        _remoteStates[msg.Feature] = parsed;
        _logger.LogInformation("Remote feature state: {Feature}={State}", msg.Feature, parsed);
        StatesChanged?.Invoke();
    }

    private async Task ReconcileLockedAsync(CancellationToken ct)
    {
        var doc = CurrentSettings;
        await ApplyNonLifecycleSettingsLockedAsync(doc, ct).ConfigureAwait(false);
        var session = _activeSession;
        bool connected = session is not null;

        foreach (string featureId in ManagedFeatures)
        {
            var feature = _featureRegistry.Get(featureId);
            if (feature is null) continue;

            bool enabled = doc.IsFeatureEnabled(featureId);
            bool desired = enabled && connected;
            var current = feature.State;

            if (desired && session is not null)
            {
                if (current.Status is FeatureStatus.Off or FeatureStatus.Error)
                {
                    _logger.LogInformation("Reconcile '{FeatureId}': desired=true -> StartAsync", featureId);
                    await feature.StartAsync(session, ct).ConfigureAwait(false);
                }
            }
            else
            {
                if (current.Status != FeatureStatus.Off)
                {
                    _logger.LogInformation("Reconcile '{FeatureId}': desired=false -> StopAsync", featureId);
                    await feature.StopAsync(ct).ConfigureAwait(false);
                }
            }
        }
    }

    private void OnLocalFeatureStateChanged(string featureId, FeatureState nextState)
    {
        ISession? session;
        lock (_stateReportGate) session = _activeSession;
        if (session is not null && ReportedFeatures.Contains(featureId, StringComparer.Ordinal))
        {
            _ = Task.Run(() => ReportChangedFeatureStatesAsync(session));
        }
        StatesChanged?.Invoke();
    }

    private async Task ReportChangedFeatureStatesAsync(ISession session)
    {
        var toSend = new List<(string FeatureId, FeatureState State)>();
        lock (_stateReportGate)
        {
            if (!ReferenceEquals(_activeSession, session)) return;
            foreach (string featureId in ReportedFeatures)
            {
                var state = _featureRegistry.States.TryGetValue(featureId, out var st) ? st : FeatureState.Off;
                if (!_lastReportedStates.TryGetValue(featureId, out var prev) || prev != state)
                {
                    _lastReportedStates[featureId] = state;
                    toSend.Add((featureId, state));
                }
            }
        }

        foreach (var (featureId, state) in toSend)
        {
            var (wireState, detail) = FeatureStateWireCodec.ToWire(state);
            await SendControlSafeAsync(session, new ControlMessage.FeatureState(featureId, wireState, detail), CancellationToken.None)
                .ConfigureAwait(false);
        }
    }

    private async Task ApplyNonLifecycleSettingsLockedAsync(SettingsDocument doc, CancellationToken ct)
    {
        ISession? session;
        lock (_stateReportGate) session = _activeSession;
        if (session is not null)
        {
            session.PreferUdpMedia = doc.TransportPreferUdpMedia;
        }

        if (_featureRegistry.Get(MicFeature.FeatureId) is MicFeature mic)
        {
            await mic.UpdateAudioSettingsAsync(doc.AudioFrameDurationMs, doc.JitterTargetMs, ct).ConfigureAwait(false);
        }
        if (_featureRegistry.Get(PcAudioFeature.FeatureId) is PcAudioFeature pcAudio)
        {
            await pcAudio.UpdateAudioSettingsAsync(
                doc.AudioCodec,
                doc.AudioFrameDurationMs,
                doc.AudioBitrateKbps,
                doc.OpusComplexity,
                doc.OpusFec,
                ct).ConfigureAwait(false);
        }
        if (_featureRegistry.Get(PhoneAudioFeature.FeatureId) is PhoneAudioFeature phoneAudio)
        {
            await phoneAudio.UpdateAudioSettingsAsync(doc.AudioFrameDurationMs, doc.JitterTargetMs, ct).ConfigureAwait(false);
        }
    }

    private async Task SendControlSafeAsync(ISession session, ControlMessage msg, CancellationToken ct)
    {
        try
        {
            byte[] payload = ControlJson.Encode(msg);
            ulong tsUs = (ulong)(DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() * 1000L);
            await session.SendFrameAsync(new Frame(Channels.Control, 0, 0, tsUs, payload), ct).ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            _logger.LogDebug(ex, "Failed sending control message {Type}", msg.GetType().Name);
        }
    }
}
