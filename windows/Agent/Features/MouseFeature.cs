using Microsoft.Extensions.Logging;
using PhonePeriph.Agent.Input;
using PhonePeriph.Agent.Session;
using PhonePeriph.Protocol;

namespace PhonePeriph.Agent.Features;

/// <summary>
/// PC-side air-mouse receiver feature (channel 4: Phone -> PC).
/// Injects relative pointer motion, button transitions, and wheel deltas via Win32 <c>SendInput</c>,
/// logs UIPI notices when the foreground window is elevated, and logs one-way delay estimates.
/// </summary>
public sealed class MouseFeature : IFeature
{
    public const string FeatureId = "mouse";

    private readonly IInputInjector _inputInjector;
    private readonly IForegroundElevationChecker _elevationChecker;
    private readonly ILogger<MouseFeature> _logger;
    private readonly OneWayDelayTracker _delayTracker = new();

    private readonly object _gate = new();
    private FeatureState _state = FeatureState.Off;
    private ISession? _session;
    private CancellationTokenSource? _runCts;
    private CancellationTokenSource? _sessionRxCts;
    private Task? _rxTask;
    private Task? _statsTask;

    private byte _pressedButtonsMask;
    private IntPtr _lastWarnedElevatedHwnd;
    private long _lastElevationCheckTickMs;

    private int _packetsThisSec;
    private int _sumDxThisSec;
    private int _sumDyThisSec;
    private int _sumWheelThisSec;

    public MouseFeature(
        IInputInjector inputInjector,
        IForegroundElevationChecker elevationChecker,
        ILogger<MouseFeature> logger)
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
        _pressedButtonsMask = 0;
        _lastWarnedElevatedHwnd = IntPtr.Zero;
        _lastElevationCheckTickMs = 0;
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
        _logger.LogInformation("MouseFeature started (session={SessionId})", session.SessionId);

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

        _logger.LogInformation("MouseFeature migrated seamlessly to session={SessionId}", session.SessionId);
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

        byte held = _pressedButtonsMask;
        _pressedButtonsMask = 0;
        if (held != 0)
        {
            _inputInjector.SendMouse(0, 0, 0, held, 0);
        }

        _lastWarnedElevatedHwnd = IntPtr.Zero;
        _delayTracker.Reset();
        ResetStatsCounters();
        Transition(FeatureState.Off);
        _logger.LogInformation("MouseFeature stopped");
    }

    private async Task ReceiveLoopAsync(ISession session, CancellationToken ct)
    {
        try
        {
            await foreach (var frame in session.IncomingFramesAsync(Channels.Mouse, ct).ConfigureAwait(false))
            {
                if (frame.Kind != 0) continue;

                MouseEvent ev;
                try
                {
                    ev = MouseEvent.Decode(frame.Payload);
                }
                catch (ProtocolException ex)
                {
                    _logger.LogWarning("Invalid mouse frame: {Message}", ex.Message);
                    continue;
                }

                double pcNowUs = OneWayDelayTracker.CurrentPcMonotonicUs();
                _delayTracker.Record(frame.TimestampUs, pcNowUs, session.RttStats);

                byte prevMask = _pressedButtonsMask;
                _pressedButtonsMask = ev.ButtonsMask;

                var sendResult = _inputInjector.SendMouse(ev.Dx, ev.Dy, ev.Wheel, prevMask, ev.ButtonsMask);
                CheckElevationIfNeeded(force: sendResult.Sent < sendResult.Expected);

                Interlocked.Increment(ref _packetsThisSec);
                Interlocked.Add(ref _sumDxThisSec, ev.Dx);
                Interlocked.Add(ref _sumDyThisSec, ev.Dy);
                Interlocked.Add(ref _sumWheelThisSec, ev.Wheel);
            }
        }
        catch (OperationCanceledException)
        {
            // normal stop or migration
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "MouseFeature receive loop failed");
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
                    "UIPI note: foreground window '{Title}' (pid={Pid}) is elevated ({Reason}); Windows UIPI blocks mouse input into elevated windows.",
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
        int idleSeconds = 0;
        try
        {
            using var timer = new PeriodicTimer(TimeSpan.FromSeconds(1));
            while (await timer.WaitForNextTickAsync(ct).ConfigureAwait(false))
            {
                int pps = Interlocked.Exchange(ref _packetsThisSec, 0);
                int sumDx = Interlocked.Exchange(ref _sumDxThisSec, 0);
                int sumDy = Interlocked.Exchange(ref _sumDyThisSec, 0);
                int sumWheel = Interlocked.Exchange(ref _sumWheelThisSec, 0);

                ISession? session;
                lock (_gate) session = _session;
                var rtt = session?.RttStats ?? new RttStats();
                var delay = _delayTracker.DrainSnapshot(rtt);

                if (pps > 0)
                {
                    idleSeconds = 0;
                    string xport = session?.IsUdpActive == true ? "udp" : "tcp";
                    _logger.LogInformation(
                        "Mouse(rx {Xport}): pps={Pps} dx={Dx} dy={Dy} wheel={Wheel} buttons=0x{Mask:X2} oneWay={Avg}/{P95}ms (rtt/2={RttHalf}ms)",
                        xport,
                        pps,
                        sumDx,
                        sumDy,
                        sumWheel,
                        _pressedButtonsMask,
                        FormatMs(delay.AvgMs),
                        FormatMs(delay.P95Ms),
                        FormatMs(delay.RttHalfMs));
                }
                else
                {
                    idleSeconds++;
                    if (idleSeconds >= 5)
                    {
                        idleSeconds = 0;
                        _logger.LogDebug(
                            "Mouse(rx): idle buttons=0x{Mask:X2} rtt/2={RttHalf}ms",
                            _pressedButtonsMask,
                            FormatMs(delay.RttHalfMs));
                    }
                }
            }
        }
        catch (OperationCanceledException)
        {
            // normal stop
        }
    }

    private void ResetStatsCounters()
    {
        Interlocked.Exchange(ref _packetsThisSec, 0);
        Interlocked.Exchange(ref _sumDxThisSec, 0);
        Interlocked.Exchange(ref _sumDyThisSec, 0);
        Interlocked.Exchange(ref _sumWheelThisSec, 0);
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
