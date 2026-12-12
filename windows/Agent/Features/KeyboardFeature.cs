using Microsoft.Extensions.Logging;
using PhonePeriph.Agent.Input;
using PhonePeriph.Agent.Session;
using PhonePeriph.Protocol;

namespace PhonePeriph.Agent.Features;

/// <summary>
/// PC-side keyboard receiver feature (channel 5: Phone -> PC).
/// Dispatches UTF-16 <c>KEYEVENTF_UNICODE</c> text (with surrogate pairs for emoji) and
/// Windows Virtual-Key <c>keyDown</c>/<c>keyUp</c> events via Win32 <c>SendInput</c>,
/// logs UIPI elevation notices, and logs one-way delay estimates.
/// </summary>
public sealed class KeyboardFeature : IFeature
{
    public const string FeatureId = "keyboard";

    private readonly IInputInjector _inputInjector;
    private readonly IForegroundElevationChecker _elevationChecker;
    private readonly ILogger<KeyboardFeature> _logger;
    private readonly OneWayDelayTracker _delayTracker = new();

    private readonly object _gate = new();
    private readonly object _keysGate = new();
    private readonly HashSet<ushort> _heldKeys = new();

    private FeatureState _state = FeatureState.Off;
    private ISession? _session;
    private CancellationTokenSource? _runCts;
    private CancellationTokenSource? _sessionRxCts;
    private Task? _rxTask;
    private Task? _statsTask;

    private IntPtr _lastWarnedElevatedHwnd;
    private long _lastElevationCheckTickMs;

    private int _eventsThisSec;
    private int _textOpsThisSec;
    private int _keyOpsThisSec;

    public KeyboardFeature(
        IInputInjector inputInjector,
        IForegroundElevationChecker elevationChecker,
        ILogger<KeyboardFeature> logger)
    {
        _inputInjector = inputInjector;
        _elevationChecker = elevationChecker;
        _logger = logger;
    }

    public string Id => FeatureId;

    public FeatureState State
    {
        get { lock (_gate) return _state; }
    }

    public event Action<FeatureState>? StateChanged;

    public async Task StartAsync(ISession session, CancellationToken ct = default)
    {
        lock (_gate)
        {
            if (_state.Status == FeatureStatus.Active && ReferenceEquals(_session, session))
            {
                return;
            }
        }

        await StopAsync(ct).ConfigureAwait(false);

        Transition(FeatureState.Starting);
        _delayTracker.Reset();
        _lastWarnedElevatedHwnd = IntPtr.Zero;
        _lastElevationCheckTickMs = 0;
        lock (_keysGate) _heldKeys.Clear();
        ResetStatsCounters();

        var runCts = new CancellationTokenSource();
        var rxCts = new CancellationTokenSource();
        lock (_gate)
        {
            _session = session;
            _runCts = runCts;
            _sessionRxCts = rxCts;
        }

        Transition(FeatureState.Active);
        _logger.LogInformation("KeyboardFeature started (session={SessionId})", session.SessionId);

        _rxTask = Task.Run(() => ReceiveLoopAsync(session, rxCts.Token), CancellationToken.None);
        _statsTask = Task.Run(() => StatsLoopAsync(runCts.Token), CancellationToken.None);
    }

    public async Task MigrateSessionAsync(ISession session, CancellationToken ct = default)
    {
        CancellationTokenSource? oldRxCts;
        Task? oldRxTask;
        bool shouldStart = false;

        lock (_gate)
        {
            if (_state.Status != FeatureStatus.Active || _runCts is null)
            {
                shouldStart = true;
                oldRxCts = null;
                oldRxTask = null;
            }
            else
            {
                oldRxCts = _sessionRxCts;
                oldRxTask = _rxTask;
                _session = session;
                _sessionRxCts = new CancellationTokenSource();
            }
        }

        if (shouldStart)
        {
            await StartAsync(session, ct).ConfigureAwait(false);
            return;
        }

        if (oldRxCts is not null)
        {
            oldRxCts.Cancel();
            if (oldRxTask is not null)
            {
                try { await oldRxTask.WaitAsync(TimeSpan.FromMilliseconds(300), ct).ConfigureAwait(false); } catch { /* ignore */ }
            }
            oldRxCts.Dispose();
        }

        CancellationToken nextToken;
        lock (_gate)
        {
            if (_sessionRxCts is null || _runCts is null) return;
            nextToken = _sessionRxCts.Token;
            _rxTask = Task.Run(() => ReceiveLoopAsync(session, nextToken), CancellationToken.None);
        }

        _logger.LogInformation("KeyboardFeature migrated seamlessly to session={SessionId}", session.SessionId);
    }

    public async Task StopAsync(CancellationToken ct = default)
    {
        CancellationTokenSource? runCts;
        CancellationTokenSource? rxCts;
        Task? rxTask;
        Task? statsTask;

        lock (_gate)
        {
            if (_state.Status == FeatureStatus.Off && _runCts is null)
            {
                return;
            }
            runCts = _runCts;
            rxCts = _sessionRxCts;
            rxTask = _rxTask;
            statsTask = _statsTask;
            _runCts = null;
            _sessionRxCts = null;
            _rxTask = null;
            _statsTask = null;
            _session = null;
        }

        rxCts?.Cancel();
        runCts?.Cancel();

        if (rxTask is not null)
        {
            try { await rxTask.WaitAsync(TimeSpan.FromMilliseconds(300), ct).ConfigureAwait(false); } catch { /* ignore */ }
        }
        if (statsTask is not null)
        {
            try { await statsTask.WaitAsync(TimeSpan.FromMilliseconds(300), ct).ConfigureAwait(false); } catch { /* ignore */ }
        }

        rxCts?.Dispose();
        runCts?.Dispose();

        ReleaseAllHeldKeys();
        _lastWarnedElevatedHwnd = IntPtr.Zero;
        _delayTracker.Reset();
        ResetStatsCounters();
        Transition(FeatureState.Off);
        _logger.LogInformation("KeyboardFeature stopped");
    }

    private async Task ReceiveLoopAsync(ISession session, CancellationToken ct)
    {
        try
        {
            await foreach (var frame in session.IncomingFramesAsync(Channels.Keyboard, ct).ConfigureAwait(false))
            {
                if (frame.Kind != 0) continue;

                KeyboardEvent ev;
                try
                {
                    ev = KeyboardEvent.Decode(frame.Payload);
                }
                catch (ProtocolException ex)
                {
                    _logger.LogWarning("Invalid keyboard frame: {Message}", ex.Message);
                    continue;
                }

                double pcNowUs = OneWayDelayTracker.CurrentPcMonotonicUs();
                _delayTracker.Record(frame.TimestampUs, pcNowUs, session.RttStats);

                InputSendResult? sendResult = null;
                switch (ev)
                {
                    case KeyboardEvent.Text textEv:
                        sendResult = _inputInjector.SendUnicodeText(textEv.Value);
                        Interlocked.Increment(ref _textOpsThisSec);
                        Interlocked.Increment(ref _eventsThisSec);
                        break;

                    case KeyboardEvent.KeyDown kd:
                        lock (_keysGate) _heldKeys.Add(kd.VirtualKeyCode);
                        sendResult = _inputInjector.SendVirtualKey(kd.VirtualKeyCode, isKeyUp: false);
                        Interlocked.Increment(ref _keyOpsThisSec);
                        Interlocked.Increment(ref _eventsThisSec);
                        break;

                    case KeyboardEvent.KeyUp ku:
                        lock (_keysGate) _heldKeys.Remove(ku.VirtualKeyCode);
                        sendResult = _inputInjector.SendVirtualKey(ku.VirtualKeyCode, isKeyUp: true);
                        Interlocked.Increment(ref _keyOpsThisSec);
                        Interlocked.Increment(ref _eventsThisSec);
                        break;

                    case KeyboardEvent.Unknown:
                        break;
                }

                if (sendResult is InputSendResult sr)
                {
                    CheckElevationIfNeeded(force: sr.Sent < sr.Expected);
                }
            }
        }
        catch (OperationCanceledException)
        {
            // normal stop or migration
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "KeyboardFeature receive loop failed");
        }
    }

    private void ReleaseAllHeldKeys()
    {
        ushort[] keysToRelease;
        lock (_keysGate)
        {
            if (_heldKeys.Count == 0) return;
            keysToRelease = _heldKeys.ToArray();
            _heldKeys.Clear();
        }

        foreach (ushort vk in keysToRelease)
        {
            _inputInjector.SendVirtualKey(vk, isKeyUp: true);
        }
    }

    private void CheckElevationIfNeeded(bool force)
    {
        long nowTick = Environment.TickCount64;
        if (!force && (nowTick - _lastElevationCheckTickMs) < 250)
        {
            return;
        }
        _lastElevationCheckTickMs = nowTick;

        var info = _elevationChecker.CheckForegroundWindow();
        if (info is null) return;

        if (info.IsElevated)
        {
            if (_lastWarnedElevatedHwnd != info.Hwnd)
            {
                _lastWarnedElevatedHwnd = info.Hwnd;
                string title = string.IsNullOrWhiteSpace(info.WindowTitle) ? "<untitled>" : info.WindowTitle;
                _logger.LogWarning(
                    "UIPI note: foreground window '{Title}' (pid={Pid}) is elevated ({Reason}); Windows UIPI blocks keyboard input into elevated windows.",
                    title,
                    info.ProcessId,
                    info.Reason);
            }
        }
        else
        {
            _lastWarnedElevatedHwnd = IntPtr.Zero;
        }
    }

    private async Task StatsLoopAsync(CancellationToken ct)
    {
        try
        {
            using var timer = new PeriodicTimer(TimeSpan.FromSeconds(1));
            while (await timer.WaitForNextTickAsync(ct).ConfigureAwait(false))
            {
                int events = Interlocked.Exchange(ref _eventsThisSec, 0);
                int textOps = Interlocked.Exchange(ref _textOpsThisSec, 0);
                int keyOps = Interlocked.Exchange(ref _keyOpsThisSec, 0);
                if (events == 0) continue;

                ISession? session;
                lock (_gate) session = _session;
                var rtt = session?.RttStats ?? new RttStats();
                var delay = _delayTracker.DrainSnapshot(rtt);

                _logger.LogInformation(
                    "Keyboard(rx): events={Events} text={TextOps} keys={KeyOps} oneWay={Avg}/{P95}ms (rtt/2={RttHalf}ms)",
                    events,
                    textOps,
                    keyOps,
                    FormatMs(delay.AvgMs),
                    FormatMs(delay.P95Ms),
                    FormatMs(delay.RttHalfMs));
            }
        }
        catch (OperationCanceledException)
        {
            // normal stop
        }
    }

    private void ResetStatsCounters()
    {
        Interlocked.Exchange(ref _eventsThisSec, 0);
        Interlocked.Exchange(ref _textOpsThisSec, 0);
        Interlocked.Exchange(ref _keyOpsThisSec, 0);
    }

    private void Transition(FeatureState next)
    {
        FeatureState prev;
        lock (_gate)
        {
            prev = _state;
            _state = next;
        }
        _logger.LogInformation("Feature '{FeatureId}' state: {Previous} -> {Next}", Id, prev, next);
        StateChanged?.Invoke(next);
    }

    private static string FormatMs(double? value) =>
        value.HasValue ? $"{value.Value:F1}" : "--";
}
