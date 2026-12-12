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
    private Task? _pumpTask;
    private Task? _statsTask;
    private OpusAudioCodec? _opusCodec;
    private volatile bool _streamActive;
    private volatile bool _sinkOpened;
    private double _lastInputDbfs = AudioLevelMeter.MinDbfs;
    private long _rxWireBytesThisSec;
    private string _lastCodecTag = Pcm16AudioCodec.CodecId;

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

        if (!sink.IsAvailable())
        {
            string msg = $"Virtual mic sink '{sink.Id}' ('{config.VirtualMicDeviceName}') not found";
            _logger.LogWarning("{Message}. Install VB-Cable or set useWavFileSink=true in config.json.", msg);
            Transition(FeatureState.NeedsUserAction(msg));
            return;
        }

        _jitterBuffer.Reset();
        Volatile.Write(ref _lastInputDbfs, AudioLevelMeter.MinDbfs);
        Interlocked.Exchange(ref _rxWireBytesThisSec, 0);
        _lastCodecTag = Pcm16AudioCodec.CodecId;
        var opusCodec = OpusAudioCodec.CreateForMic();

        try
        {
            await sink.OpenAsync(SampleRate, ChannelsCount, ct).ConfigureAwait(false);
            _sinkOpened = true;
        }
        catch (Exception ex)
        {
            opusCodec.Dispose();
            _logger.LogError(ex, "Failed opening virtual mic sink '{SinkId}'", sink.Id);
            Transition(FeatureState.Error(ex.Message));
            return;
        }

        var runCts = new CancellationTokenSource();
        var sessionRxCts = new CancellationTokenSource();
        lock (_gate)
        {
            _session = session;
            _activeSink = sink;
            _opusCodec = opusCodec;
            _runCts = runCts;
            _sessionRxCts = sessionRxCts;
        }

        _streamActive = true;
        Transition(FeatureState.Active, $"streaming->{sink.Id}");

        _rxTask = Task.Run(() => ReceiveAudioLoopAsync(session, sessionRxCts.Token), CancellationToken.None);
        _pumpTask = Task.Run(() => PlaybackPumpLoopAsync(runCts.Token), CancellationToken.None);
        _statsTask = Task.Run(() => StatsLogLoopAsync(runCts.Token), CancellationToken.None);
    }

    public async Task MigrateSessionAsync(ISession session, CancellationToken ct = default)
    {
        CancellationTokenSource? oldRxCts;
        Task? oldRxTask;
        bool shouldStart = false;

        lock (_gate)
        {
            if (_runCts is null || !_streamActive)
            {
                shouldStart = true;
            }
            oldRxCts = _sessionRxCts;
            oldRxTask = _rxTask;
            _sessionRxCts = null;
            _rxTask = null;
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
                try { await oldRxTask.WaitAsync(TimeSpan.FromSeconds(1), ct).ConfigureAwait(false); } catch { /* ignore */ }
            }
            oldRxCts.Dispose();
        }

        var nextRxCts = new CancellationTokenSource();
        lock (_gate)
        {
            _session = session;
            _sessionRxCts = nextRxCts;
        }

        _rxTask = Task.Run(() => ReceiveAudioLoopAsync(session, nextRxCts.Token), CancellationToken.None);
        _logger.LogInformation("MicFeature migrated seamlessly to session={SessionId}", session.SessionId);
    }

    public async Task StopAsync(CancellationToken ct = default)
    {
        CancellationTokenSource? cts;
        CancellationTokenSource? rxCts;
        Task? rxTask;
        Task? pumpTask;
        Task? statsTask;
        IVirtualMicSink? sink;
        OpusAudioCodec? opusCodec;

        lock (_gate)
        {
            cts = _runCts;
            rxCts = _sessionRxCts;
            rxTask = _rxTask;
            pumpTask = _pumpTask;
            statsTask = _statsTask;
            sink = _activeSink;
            opusCodec = _opusCodec;

            _runCts = null;
            _sessionRxCts = null;
            _rxTask = null;
            _pumpTask = null;
            _statsTask = null;
            _session = null;
            _activeSink = null;
            _opusCodec = null;
        }

        _streamActive = false;

        rxCts?.Cancel();
        if (cts is not null)
        {
            cts.Cancel();
            var tasks = new[] { rxTask, pumpTask, statsTask }.Where(t => t is not null).Cast<Task>();
            try { await Task.WhenAll(tasks).WaitAsync(TimeSpan.FromSeconds(2), ct).ConfigureAwait(false); } catch { /* ignore */ }
            cts.Dispose();
        }
        rxCts?.Dispose();

        if (sink is not null && _sinkOpened)
        {
            try { await sink.CloseAsync(ct).ConfigureAwait(false); } catch { /* ignore */ }
            _sinkOpened = false;
        }
        opusCodec?.Dispose();

        _jitterBuffer.Reset();
        if (State.Status != FeatureStatus.Off)
        {
            Transition(FeatureState.Off);
        }
    }

    private async Task ReceiveAudioLoopAsync(ISession session, CancellationToken ct)
    {
        long lastFrameTicks = 0;
        try
        {
            await foreach (var frame in session.IncomingFramesAsync(Channels.Mic, ct).ConfigureAwait(false))
            {
                if (!_streamActive) continue;

                long nowTicks = System.Diagnostics.Stopwatch.GetTimestamp();
                if (lastFrameTicks > 0)
                {
                    double gapMs = (nowTicks - lastFrameTicks) * 1000.0 / System.Diagnostics.Stopwatch.Frequency;
                    if (gapMs > 80.0)
                    {
                        _logger.LogInformation("Mic audio gap detected: {GapMs:F0}ms", gapMs);
                    }
                }
                lastFrameTicks = nowTicks;

                bool isGap = (frame.Flags & ProtocolConstants.FlagGapOrSilence) != 0 && frame.Payload.Length == 0;
                if (isGap)
                {
                    _jitterBuffer.Enqueue(ReadOnlySpan<byte>.Empty);
                    Volatile.Write(ref _lastInputDbfs, AudioLevelMeter.MinDbfs);
                }
                else if (frame.Kind == FrameKinds.AudioOpus)
                {
                    var codec = _opusCodec;
                    if (codec is null) continue;
                    try
                    {
                        byte[] pcm = codec.DecodeToPcmBytes(frame.Payload);
                        Interlocked.Add(ref _rxWireBytesThisSec, frame.Payload.Length);
                        _lastCodecTag = OpusAudioCodec.CodecId;
                        var (_, dbfs) = AudioLevelMeter.ComputeRmsDbfs(pcm);
                        Volatile.Write(ref _lastInputDbfs, dbfs);
                        _jitterBuffer.Enqueue(pcm);
                    }
                    catch (Exception ex)
                    {
                        _logger.LogDebug("Opus decode failed on Mic: {Message}", ex.Message);
                    }
                }
                else if (frame.Kind == FrameKinds.Default)
                {
                    Interlocked.Add(ref _rxWireBytesThisSec, frame.Payload.Length);
                    _lastCodecTag = Pcm16AudioCodec.CodecId;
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
                long wireBytes = Interlocked.Exchange(ref _rxWireBytesThisSec, 0);
                double kbps = wireBytes * 8.0 / 1000.0;
                ISession? session;
                lock (_gate) session = _session;
                string xport = session?.IsUdpActive == true ? "udp" : "tcp";

                _logger.LogInformation(
                    "Mic jitter ({Codec}/{Xport} {Kbps:F1}kbps): depth={DepthMs}ms ({DepthFrames}f) rx={Rx} played={Played} underruns={Underruns} overruns={Overruns} dropped={Dropped} rms={Dbfs:F1}dBFS {Bar}",
                    _lastCodecTag,
                    xport,
                    kbps,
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

    private void Transition(FeatureState next, string? detailOverride = null)
    {
        FeatureState prev;
        FeatureState resolved = detailOverride is null ? next : next with { Detail = detailOverride };
        lock (_gate)
        {
            prev = _state;
            if (prev == resolved) return;
            _state = resolved;
        }
        _logger.LogInformation("Feature '{FeatureId}' state: {Previous} -> {Next}", Id, prev, resolved);
        StateChanged?.Invoke(resolved);
    }
}
