using System.Runtime.InteropServices;
using Microsoft.Extensions.Logging;
using PhonePeriph.Agent.Audio;
using PhonePeriph.Agent.Session;
using PhonePeriph.Protocol;

namespace PhonePeriph.Agent.Features;

/// <summary>
/// PC-side phone playback receiver feature (channel 3: Phone audio -> PC speakers).
/// Buffers incoming 20 ms 48 kHz stereo PCM16 frames in a 60 ms target / 200 ms max jitter buffer,
/// plays them through <see cref="IPhoneAudioRenderSink"/> (<see cref="WasapiDefaultRenderSink"/> shared mode),
/// and automatically switches <see cref="PcAudioFeature"/> to <see cref="ProcessExcludingLoopback"/>
/// while active to prevent audio feedback loops.
/// </summary>
public sealed class PhoneAudioFeature : IFeature
{
    public const string FeatureId = "phoneAudio";
    public const int SampleRate = 48000;
    public const int ChannelsCount = 2;
    public const int FrameDurationMs = ProtocolConstants.AudioFrameDurationMs;
    public const int FrameBytes = (SampleRate * FrameDurationMs / 1000) * ChannelsCount * 2; // 3840 bytes

    private readonly IPhoneAudioRenderSink _renderSink;
    private readonly PcAudioFeature _pcAudioFeature;
    private readonly ILogger<PhoneAudioFeature> _logger;
    private readonly AudioJitterBuffer _jitterBuffer = new(
        frameBytes: FrameBytes,
        frameDurationMs: FrameDurationMs,
        targetMs: 60,
        maxMs: 200);

    private readonly object _gate = new();
    private FeatureState _state = FeatureState.Off;
    private ISession? _session;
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

    public PhoneAudioFeature(
        IPhoneAudioRenderSink renderSink,
        PcAudioFeature pcAudioFeature,
        ILogger<PhoneAudioFeature> logger)
    {
        _renderSink = renderSink;
        _pcAudioFeature = pcAudioFeature;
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
        _jitterBuffer.Reset();
        _sinkOpened = false;
        Volatile.Write(ref _lastInputDbfs, AudioLevelMeter.MinDbfs);
        Interlocked.Exchange(ref _rxWireBytesThisSec, 0);
        _lastCodecTag = Pcm16AudioCodec.CodecId;

        await _pcAudioFeature.SetExcludeSelfProcessAsync(true, ct).ConfigureAwait(false);

        var runCts = new CancellationTokenSource();
        var sessionRxCts = new CancellationTokenSource();
        var opusCodec = OpusAudioCodec.CreateForStereoAudio();
        lock (_gate)
        {
            _session = session;
            _opusCodec = opusCodec;
            _runCts = runCts;
            _sessionRxCts = sessionRxCts;
        }

        _streamActive = true;
        Transition(FeatureState.Active, "ready");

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
        _logger.LogInformation("PhoneAudioFeature migrated seamlessly to session={SessionId}", session.SessionId);
    }

    public async Task StopAsync(CancellationToken ct = default)
    {
        CancellationTokenSource? cts;
        CancellationTokenSource? rxCts;
        Task? rxTask;
        Task? pumpTask;
        Task? statsTask;
        OpusAudioCodec? opusCodec;

        lock (_gate)
        {
            cts = _runCts;
            rxCts = _sessionRxCts;
            rxTask = _rxTask;
            pumpTask = _pumpTask;
            statsTask = _statsTask;
            opusCodec = _opusCodec;

            _runCts = null;
            _sessionRxCts = null;
            _rxTask = null;
            _pumpTask = null;
            _statsTask = null;
            _session = null;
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

        await _pcAudioFeature.SetExcludeSelfProcessAsync(false, ct).ConfigureAwait(false);

        if (_sinkOpened)
        {
            try { await _renderSink.CloseAsync(ct).ConfigureAwait(false); } catch { /* ignore */ }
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
            await foreach (var frame in session.IncomingFramesAsync(Channels.PhoneAudio, ct).ConfigureAwait(false))
            {
                if (!_streamActive) continue;

                long nowTicks = System.Diagnostics.Stopwatch.GetTimestamp();
                if (lastFrameTicks > 0)
                {
                    double gapMs = (nowTicks - lastFrameTicks) * 1000.0 / System.Diagnostics.Stopwatch.Frequency;
                    if (gapMs > 80.0)
                    {
                        _logger.LogInformation("PhoneAudio audio gap detected: {GapMs:F0}ms", gapMs);
                    }
                }
                lastFrameTicks = nowTicks;

                if (!_sinkOpened)
                {
                    await EnsureSinkOpenedAsync(ct).ConfigureAwait(false);
                }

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
                        _logger.LogDebug("Opus decode failed on PhoneAudio: {Message}", ex.Message);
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
            _logger.LogError(ex, "PhoneAudioFeature audio receive loop failed");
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
                _jitterBuffer.Dequeue(playBuf);
                await _renderSink.WriteAsync(playBuf, ct).ConfigureAwait(false);
            }
        }
        catch (OperationCanceledException) { /* normal shutdown */ }
        catch (Exception ex)
        {
            _logger.LogError(ex, "PhoneAudioFeature playback pump failed");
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
                if (!_streamActive || !_sinkOpened) continue;

                var stats = _jitterBuffer.GetStats();
                double dbfs = Volatile.Read(ref _lastInputDbfs);
                string bar = AudioLevelMeter.FormatBar(dbfs);
                long wireBytes = Interlocked.Exchange(ref _rxWireBytesThisSec, 0);
                double kbps = wireBytes * 8.0 / 1000.0;
                ISession? session;
                lock (_gate) session = _session;
                string xport = session?.IsUdpActive == true ? "udp" : "tcp";

                _logger.LogInformation(
                    "PhoneAudio(rx {Codec}/{Xport} {Kbps:F1}kbps): depth={DepthMs}ms ({DepthFrames}f) rx={Rx} played={Played} underruns={Underruns} overruns={Overruns} dropped={Dropped} device='{Device}' rms={Dbfs:F1}dBFS {Bar}",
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
                    _renderSink.CurrentDeviceName ?? "<none>",
                    dbfs,
                    bar);
            }
        }
        catch (OperationCanceledException) { /* normal shutdown */ }
    }

    private async Task EnsureSinkOpenedAsync(CancellationToken ct)
    {
        if (_sinkOpened) return;
        try
        {
            await _renderSink.OpenAsync(SampleRate, ChannelsCount, ct).ConfigureAwait(false);
            _sinkOpened = true;
            Transition(FeatureState.Active, $"streaming->{_renderSink.CurrentDeviceName ?? "default-render"}");
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Failed opening default render sink for PhoneAudio");
            Transition(FeatureState.Error(ex.Message));
        }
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
