using System.Runtime.InteropServices;
using Microsoft.Extensions.Logging;
using PhonePeriph.Agent.Audio;
using PhonePeriph.Agent.Config;
using PhonePeriph.Agent.Session;
using PhonePeriph.Protocol;

namespace PhonePeriph.Agent.Features;

/// <summary>
/// PC-side microphone receiver feature (channel 1: Phone -> PC virtual mic).
/// Buffers incoming 20 ms 48 kHz mono PCM16 frames in a 60 ms target / 200 ms max jitter buffer,
/// feeds the configured <see cref="IVirtualMicSink"/> (VB-Cable or WAV file), and logs 1 s stats + RMS meter.
/// </summary>
public sealed class MicFeature : IFeature
{
    public const string FeatureId = "mic";
    public const int SampleRate = 48000;
    public const int ChannelsCount = 1;
    public const int FrameDurationMs = ProtocolConstants.AudioFrameDurationMs;
    public const int FrameBytes = (SampleRate * FrameDurationMs / 1000) * ChannelsCount * 2; // 1920 bytes

    private readonly Dictionary<string, IVirtualMicSink> _sinks;
    private readonly AgentConfigStore _configStore;
    private readonly ILogger<MicFeature> _logger;
    private readonly AudioJitterBuffer _jitterBuffer = new(
        frameBytes: FrameBytes,
        frameDurationMs: FrameDurationMs,
        targetMs: 60,
        maxMs: 200);

    private readonly object _gate = new();
    private FeatureState _state = FeatureState.Off;
    private ISession? _session;
    private IVirtualMicSink? _activeSink;
    private CancellationTokenSource? _runCts;
    private CancellationTokenSource? _sessionRxCts;
    private Task? _rxTask;
    private Task? _controlRxTask;
    private Task? _pumpTask;
    private Task? _statsTask;
    private volatile bool _streamActive;
    private volatile bool _sinkOpened;
    private long _suppressIncomingUntilTicks;
    private double _lastInputDbfs = AudioLevelMeter.MinDbfs;

    [DllImport("winmm.dll", ExactSpelling = true)]
    private static extern uint timeBeginPeriod(uint periodMs);

    [DllImport("winmm.dll", ExactSpelling = true)]
    private static extern uint timeEndPeriod(uint periodMs);

    public MicFeature(
        IEnumerable<IVirtualMicSink> sinks,
        AgentConfigStore configStore,
        ILogger<MicFeature> logger)
    {
        _sinks = sinks.ToDictionary(s => s.Id, StringComparer.OrdinalIgnoreCase);
        _configStore = configStore;
        _logger = logger;
    }

    public string Id => FeatureId;

    public FeatureState State
    {
        get { lock (_gate) return _state; }
    }

    public bool IsStreaming => _streamActive;

    public event Action<FeatureState>? StateChanged;

    public async Task StartAsync(ISession session, CancellationToken ct = default)
    {
        await StopAsync(ct).ConfigureAwait(false);

        Transition(FeatureState.Starting);
        var config = await _configStore.LoadOrCreateAsync(ct).ConfigureAwait(false);
        string desiredSinkId = config.UseWavFileSink ? "wav-file" : "vb-cable";

        if (!_sinks.TryGetValue(desiredSinkId, out var sink))
        {
            Transition(FeatureState.Error($"Sink '{desiredSinkId}' not registered"));
            return;
        }

        _jitterBuffer.Reset();
        _streamActive = false;
        _sinkOpened = false;
        Volatile.Write(ref _lastInputDbfs, AudioLevelMeter.MinDbfs);

        var runCts = new CancellationTokenSource();
        var sessionRxCts = new CancellationTokenSource();
        lock (_gate)
        {
            _session = session;
            _activeSink = sink;
            _runCts = runCts;
            _sessionRxCts = sessionRxCts;
        }

        if (!sink.IsAvailable())
        {
            string msg = $"Virtual mic sink '{sink.Id}' ('{config.VirtualMicDeviceName}') not found";
            _logger.LogWarning("{Message}. Install VB-Cable or set useWavFileSink=true in config.json.", msg);
            Transition(FeatureState.NeedsUserAction(msg));
        }
        else
        {
            Transition(FeatureState.Active, $"sink={sink.Id}");
            if (sink is VbCableSink)
            {
                await EnsureSinkOpenedAsync(ct).ConfigureAwait(false);
            }
        }

        _rxTask = Task.Run(() => ReceiveAudioLoopAsync(session, sessionRxCts.Token), CancellationToken.None);
        _controlRxTask = Task.Run(() => ReceiveControlLoopAsync(session, sessionRxCts.Token), CancellationToken.None);
        _pumpTask = Task.Run(() => PlaybackPumpLoopAsync(runCts.Token), CancellationToken.None);
        _statsTask = Task.Run(() => StatsLogLoopAsync(runCts.Token), CancellationToken.None);
    }

    public async Task MigrateSessionAsync(ISession session, CancellationToken ct = default)
    {
        CancellationTokenSource? oldRxCts;
        Task? oldRxTask;
        Task? oldControlTask;
        bool shouldStart = false;

        lock (_gate)
        {
            if (_runCts is null)
            {
                shouldStart = true;
            }
            oldRxCts = _sessionRxCts;
            oldRxTask = _rxTask;
            oldControlTask = _controlRxTask;
            _sessionRxCts = null;
            _rxTask = null;
            _controlRxTask = null;
        }

        if (shouldStart)
        {
            await StartAsync(session, ct).ConfigureAwait(false);
            return;
        }

        if (oldRxCts is not null)
        {
            oldRxCts.Cancel();
            var rxTasks = new[] { oldRxTask, oldControlTask }.Where(t => t is not null).Cast<Task>();
            try { await Task.WhenAll(rxTasks).WaitAsync(TimeSpan.FromSeconds(1), ct).ConfigureAwait(false); } catch { /* ignore */ }
            oldRxCts.Dispose();
        }

        var nextRxCts = new CancellationTokenSource();
        lock (_gate)
        {
            _session = session;
            _sessionRxCts = nextRxCts;
        }

        _rxTask = Task.Run(() => ReceiveAudioLoopAsync(session, nextRxCts.Token), CancellationToken.None);
        _controlRxTask = Task.Run(() => ReceiveControlLoopAsync(session, nextRxCts.Token), CancellationToken.None);
        _logger.LogInformation("MicFeature migrated seamlessly to session={SessionId} (streaming={Streaming})",
            session.SessionId, _streamActive);

        if (_streamActive)
        {
            var audioParams = new AudioParams(SampleRate, ChannelsCount, AudioParams.CodecPcm16);
            await SendControlAsync(session, new ControlMessage.StartFeature(FeatureId, audioParams.ToJsonObject()), ct)
                .ConfigureAwait(false);
        }
    }

    public async Task StopAsync(CancellationToken ct = default)
    {
        CancellationTokenSource? cts;
        CancellationTokenSource? rxCts;
        Task? rxTask;
        Task? controlTask;
        Task? pumpTask;
        Task? statsTask;
        IVirtualMicSink? sink;

        lock (_gate)
        {
            cts = _runCts;
            rxCts = _sessionRxCts;
            rxTask = _rxTask;
            controlTask = _controlRxTask;
            pumpTask = _pumpTask;
            statsTask = _statsTask;
            sink = _activeSink;

            _runCts = null;
            _sessionRxCts = null;
            _rxTask = null;
            _controlRxTask = null;
            _pumpTask = null;
            _statsTask = null;
            _session = null;
            _activeSink = null;
        }

        _streamActive = false;

        rxCts?.Cancel();
        if (cts is not null)
        {
            cts.Cancel();
            var tasks = new[] { rxTask, controlTask, pumpTask, statsTask }.Where(t => t is not null).Cast<Task>();
            try { await Task.WhenAll(tasks).WaitAsync(TimeSpan.FromSeconds(2), ct).ConfigureAwait(false); } catch { /* ignore */ }
            cts.Dispose();
        }
        rxCts?.Dispose();

        if (sink is not null && _sinkOpened)
        {
            try { await sink.CloseAsync(ct).ConfigureAwait(false); } catch { /* ignore */ }
            _sinkOpened = false;
        }

        _jitterBuffer.Reset();
        if (State.Status != FeatureStatus.Off)
        {
            Transition(FeatureState.Off);
        }
    }

    public async Task RequestStartMicAsync(CancellationToken ct = default)
    {
        ISession? session;
        lock (_gate) session = _session;
        if (session is null)
        {
            _logger.LogWarning("Cannot start remote mic: no active session");
            return;
        }

        var audioParams = new AudioParams(SampleRate, ChannelsCount, AudioParams.CodecPcm16);
        Volatile.Write(ref _suppressIncomingUntilTicks, 0);
        var msg = new ControlMessage.StartFeature(FeatureId, audioParams.ToJsonObject());
        await SendControlAsync(session, msg, ct).ConfigureAwait(false);
        _logger.LogInformation("Sent StartFeature(mic) 48000Hz/1ch/pcm16 to phone");
    }

    public async Task RequestStopMicAsync(CancellationToken ct = default)
    {
        ISession? session;
        IVirtualMicSink? sink;
        lock (_gate)
        {
            session = _session;
            sink = _activeSink;
        }

        Volatile.Write(ref _suppressIncomingUntilTicks, Environment.TickCount64 + 500);
        _streamActive = false;
        _jitterBuffer.Reset();
        if (sink is not null && _sinkOpened && sink is not VbCableSink)
        {
            await sink.CloseAsync(ct).ConfigureAwait(false);
            _sinkOpened = false;
        }

        if (session is not null)
        {
            await SendControlAsync(session, new ControlMessage.StopFeature(FeatureId), ct).ConfigureAwait(false);
            _logger.LogInformation("Sent StopFeature(mic) to phone");
        }
    }

    private async Task ReceiveAudioLoopAsync(ISession session, CancellationToken ct)
    {
        long lastFrameTicks = 0;
        try
        {
            await foreach (var frame in session.IncomingFramesAsync(Channels.Mic, ct).ConfigureAwait(false))
            {
                if (Environment.TickCount64 < Volatile.Read(ref _suppressIncomingUntilTicks))
                {
                    continue;
                }

                long nowTicks = System.Diagnostics.Stopwatch.GetTimestamp();
                if (lastFrameTicks > 0 && _streamActive)
                {
                    double gapMs = (nowTicks - lastFrameTicks) * 1000.0 / System.Diagnostics.Stopwatch.Frequency;
                    if (gapMs > 80.0)
                    {
                        _logger.LogInformation("Mic audio gap detected: {GapMs:F0}ms", gapMs);
                    }
                }
                lastFrameTicks = nowTicks;

                if (!_sinkOpened)
                {
                    await EnsureSinkOpenedAsync(ct).ConfigureAwait(false);
                }

                _streamActive = true;

                bool isGap = (frame.Flags & ProtocolConstants.FlagGapOrSilence) != 0 && frame.Payload.Length == 0;
                if (isGap)
                {
                    _jitterBuffer.Enqueue(ReadOnlySpan<byte>.Empty);
                    Volatile.Write(ref _lastInputDbfs, AudioLevelMeter.MinDbfs);
                }
                else
                {
                    var (_, dbfs) = AudioLevelMeter.ComputeRmsDbfs(frame.Payload);
                    Volatile.Write(ref _lastInputDbfs, dbfs);
                    _jitterBuffer.Enqueue(frame.Payload);
                }
            }
        }
        catch (OperationCanceledException) { /* normal shutdown */ }
        catch (Exception ex)
        {
            _logger.LogError(ex, "MicFeature audio receive loop failed");
        }
    }

    private async Task ReceiveControlLoopAsync(ISession session, CancellationToken ct)
    {
        try
        {
            await foreach (var frame in session.IncomingFramesAsync(Channels.Control, ct).ConfigureAwait(false))
            {
                if (frame.Kind != 0) continue;
                ControlMessage msg;
                try { msg = ControlJson.Decode(frame.Payload); }
                catch { continue; }

                if (msg is ControlMessage.FeatureState fs &&
                    string.Equals(fs.Feature, FeatureId, StringComparison.Ordinal))
                {
                    _logger.LogInformation("Phone MicFeature state={State} detail={Detail}", fs.State, fs.Detail ?? "");
                    if (string.Equals(fs.State, "running", StringComparison.OrdinalIgnoreCase))
                    {
                        Volatile.Write(ref _suppressIncomingUntilTicks, 0);
                    }
                    else if (string.Equals(fs.State, "stopped", StringComparison.OrdinalIgnoreCase))
                    {
                        _streamActive = false;
                        _jitterBuffer.Reset();
                        if (_activeSink is not null && _sinkOpened && _activeSink is not VbCableSink)
                        {
                            await _activeSink.CloseAsync(CancellationToken.None).ConfigureAwait(false);
                            _sinkOpened = false;
                        }
                    }
                }
            }
        }
        catch (OperationCanceledException) { /* normal shutdown */ }
    }

    private async Task PlaybackPumpLoopAsync(CancellationToken ct)
    {
        var playBuf = new byte[FrameBytes];
        bool timerPeriodSet = timeBeginPeriod(1) == 0;
        using var timer = new PeriodicTimer(TimeSpan.FromMilliseconds(FrameDurationMs));

        try
        {
            while (await timer.WaitForNextTickAsync(ct).ConfigureAwait(false))
            {
                if (!_streamActive || !_sinkOpened) continue;
                var sink = _activeSink;
                if (sink is null) continue;

                _jitterBuffer.Dequeue(playBuf);
                await sink.WriteAsync(playBuf, ct).ConfigureAwait(false);
            }
        }
        catch (OperationCanceledException) { /* normal shutdown */ }
        catch (Exception ex)
        {
            _logger.LogError(ex, "MicFeature playback pump failed");
        }
        finally
        {
            if (timerPeriodSet)
            {
                timeEndPeriod(1);
            }
        }
    }

    private async Task StatsLogLoopAsync(CancellationToken ct)
    {
        using var timer = new PeriodicTimer(TimeSpan.FromSeconds(1));
        try
        {
            while (await timer.WaitForNextTickAsync(ct).ConfigureAwait(false))
            {
                if (!_streamActive) continue;

                var stats = _jitterBuffer.GetStats();
                double dbfs = Volatile.Read(ref _lastInputDbfs);
                string bar = AudioLevelMeter.FormatBar(dbfs);

                _logger.LogInformation(
                    "Mic jitter: depth={DepthMs}ms ({DepthFrames}f) rx={Rx} played={Played} underruns={Underruns} overruns={Overruns} dropped={Dropped} rms={Dbfs:F1}dBFS {Bar}",
                    stats.DepthMs,
                    stats.DepthFrames,
                    stats.FramesReceived,
                    stats.FramesPlayed,
                    stats.Underruns,
                    stats.Overruns,
                    stats.DroppedFrames,
                    dbfs,
                    bar);
            }
        }
        catch (OperationCanceledException) { /* normal shutdown */ }
    }

    private async Task EnsureSinkOpenedAsync(CancellationToken ct)
    {
        IVirtualMicSink? sink;
        lock (_gate) sink = _activeSink;
        if (sink is null || _sinkOpened) return;

        if (!sink.IsAvailable())
        {
            Transition(FeatureState.NeedsUserAction($"Virtual mic sink '{sink.Id}' not available"));
            return;
        }

        try
        {
            await sink.OpenAsync(SampleRate, ChannelsCount, ct).ConfigureAwait(false);
            _sinkOpened = true;
            Transition(FeatureState.Active, $"streaming->{sink.Id}");
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Failed opening virtual mic sink '{SinkId}'", sink.Id);
            Transition(FeatureState.Error(ex.Message));
        }
    }

    private static Task SendControlAsync(ISession session, ControlMessage msg, CancellationToken ct)
    {
        byte[] payload = ControlJson.Encode(msg);
        var frame = new Frame(
            channel: Channels.Control,
            kind: 0,
            flags: 0,
            timestampUs: (ulong)(DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() * 1000L),
            payload: payload);
        return session.SendFrameAsync(frame, ct);
    }

    private void Transition(FeatureState next, string? detailOverride = null)
    {
        FeatureState prev;
        FeatureState resolved = detailOverride is null ? next : next with { Detail = detailOverride };
        lock (_gate)
        {
            prev = _state;
            _state = resolved;
        }
        _logger.LogInformation("Feature '{FeatureId}' state: {Previous} -> {Next}", Id, prev, resolved);
        StateChanged?.Invoke(resolved);
    }
}
