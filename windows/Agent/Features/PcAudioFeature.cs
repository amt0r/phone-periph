using System.Collections.Concurrent;
using System.Runtime.InteropServices;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;
using PhonePeriph.Agent.Audio;
using PhonePeriph.Agent.Session;
using PhonePeriph.Protocol;

namespace PhonePeriph.Agent.Features;

/// <summary>
/// PC-side system audio sender feature (channel 2: PC audio -> Phone speaker).
/// Captures the default render endpoint via <see cref="ILoopbackSource"/> as 48 kHz stereo PCM16
/// in 20 ms (3840 byte) frames and sends them on channel 2.
/// When nothing is playing on the PC, sends 20 ms gap-marker frames (flags bit 0 = 0x0001, empty payload)
/// so the phone jitter buffer maintains steady cadence without oscillating.
/// </summary>
public sealed class PcAudioFeature : IFeature
{
    public const string FeatureId = "pcAudio";
    public const int SampleRate = 48000;
    public const int ChannelsCount = 2;
    public const int FrameDurationMs = ProtocolConstants.AudioFrameDurationMs;
    public const int FrameBytes = (SampleRate * FrameDurationMs / 1000) * ChannelsCount * 2; // 3840 bytes
    private const int MaxQueuedFrames = 4;

    private readonly ILoopbackSource _defaultLoopbackSource;
    private readonly ILoopbackSource? _processExcludingLoopbackSource;
    private ILoopbackSource _loopbackSource;
    private readonly ILogger<PcAudioFeature> _logger;
    private readonly ConcurrentQueue<byte[]> _txQueue = new();

    private readonly object _gate = new();
    private readonly SemaphoreSlim _sourceSwitchGate = new(1, 1);
    private FeatureState _state = FeatureState.Off;
    private ISession? _session;
    private CancellationTokenSource? _streamCts;
    private Task? _pumpTask;
    private Task? _statsTask;
    private OpusAudioCodec? _opusCodec;

    private volatile bool _streaming;
    private volatile bool _preferOpus = true;
    private int _frameDurationMs = ProtocolConstants.AudioFrameDurationMs;
    private int _frameBytes = FrameBytes;
    private int _audioBitrateKbps = SettingsDocument.DefaultAudioBitrateKbps;
    private int _opusComplexity = SettingsDocument.DefaultOpusComplexity;
    private bool _opusFec = SettingsDocument.DefaultOpusFec;
    private bool _excludeSelfProcess;
    private long _audioFramesSentThisSec;
    private long _gapFramesSentThisSec;
    private long _txWireBytesThisSec;
    private string _lastCodecTag = Pcm16AudioCodec.CodecId;
    private double _lastOutputDbfs = AudioLevelMeter.MinDbfs;

    public static int ComputeFrameBytes(int frameDurationMs) =>
        (SampleRate * frameDurationMs / 1000) * ChannelsCount * 2;

    [DllImport("winmm.dll", ExactSpelling = true)]
    private static extern uint timeBeginPeriod(uint periodMs);

    [DllImport("winmm.dll", ExactSpelling = true)]
    private static extern uint timeEndPeriod(uint periodMs);

    public PcAudioFeature(
        ILoopbackSource loopbackSource,
        ILogger<PcAudioFeature> logger)
        : this(new[] { loopbackSource }, logger)
    {
    }

    [ActivatorUtilitiesConstructor]
    public PcAudioFeature(
        IEnumerable<ILoopbackSource> loopbackSources,
        ILogger<PcAudioFeature> logger)
    {
        var sources = loopbackSources.ToList();
        _defaultLoopbackSource = sources.FirstOrDefault(s => s is WasapiLoopbackSource)
            ?? sources.FirstOrDefault(s => !string.Equals(s.Id, ProcessExcludingLoopback.SourceId, StringComparison.OrdinalIgnoreCase))
            ?? throw new ArgumentException("At least one default ILoopbackSource must be registered", nameof(loopbackSources));
        _processExcludingLoopbackSource = sources.FirstOrDefault(s =>
            string.Equals(s.Id, ProcessExcludingLoopback.SourceId, StringComparison.OrdinalIgnoreCase));
        _loopbackSource = _defaultLoopbackSource;
        _logger = logger;
    }

    public string Id => FeatureId;

    public FeatureState State
    {
        get { lock (_gate) return _state; }
    }

    public bool IsStreaming => _streaming;

    public string ActiveLoopbackSourceId => _loopbackSource.Id;

    public event Action<FeatureState>? StateChanged;

    /// <summary>
    /// Automatically switches between the default endpoint loopback (<see cref="WasapiLoopbackSource"/>)
    /// and <see cref="ProcessExcludingLoopback"/> so phone audio played by this process is excluded
    /// from PC-to-Phone capture when both audio directions are active.
    /// </summary>
    public async Task SetExcludeSelfProcessAsync(bool exclude, CancellationToken ct = default)
    {
        await _sourceSwitchGate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            if (_excludeSelfProcess == exclude) return;
            _excludeSelfProcess = exclude;

            ILoopbackSource desired = (exclude && _processExcludingLoopbackSource is not null)
                ? _processExcludingLoopbackSource
                : _defaultLoopbackSource;

            if (ReferenceEquals(desired, _loopbackSource)) return;

            ILoopbackSource previous = _loopbackSource;
            if (!_streaming)
            {
                _loopbackSource = desired;
                _logger.LogInformation(
                    "PcAudio loopback source pre-selected: {Previous} -> {Next} (excludeSelf={Exclude})",
                    previous.Id,
                    desired.Id,
                    exclude);
                return;
            }

            _logger.LogInformation(
                "Hot-swapping PcAudio loopback source: {Previous} -> {Next} (excludeSelf={Exclude})",
                previous.Id,
                desired.Id,
                exclude);

            previous.FrameAvailable -= OnLoopbackFrameAvailable;
            try { await previous.StopAsync(ct).ConfigureAwait(false); } catch { /* ignore */ }

            _loopbackSource = desired;
            ClearTxQueue();
            desired.FrameAvailable += OnLoopbackFrameAvailable;
            try
            {
                await desired.StartAsync(SampleRate, ChannelsCount, Volatile.Read(ref _frameDurationMs), ct).ConfigureAwait(false);
                Transition(FeatureState.Active, $"streaming({desired.CurrentDeviceName ?? desired.Id})");
            }
            catch (Exception ex)
            {
                desired.FrameAvailable -= OnLoopbackFrameAvailable;
                _logger.LogError(ex, "Failed starting {Next}; falling back to {Fallback}", desired.Id, previous.Id);
                _loopbackSource = previous;
                previous.FrameAvailable += OnLoopbackFrameAvailable;
                await previous.StartAsync(SampleRate, ChannelsCount, Volatile.Read(ref _frameDurationMs), ct).ConfigureAwait(false);
                Transition(FeatureState.Active, $"streaming({previous.CurrentDeviceName ?? previous.Id})");
            }
        }
        finally
        {
            _sourceSwitchGate.Release();
        }
    }

    public async Task UpdateAudioSettingsAsync(
        string audioCodec,
        int frameDurationMs,
        int audioBitrateKbps,
        int opusComplexity,
        bool opusFec,
        CancellationToken ct = default)
    {
        string normalizedCodec = SettingsDocument.NormalizeAudioCodec(audioCodec);
        int normalizedFrameMs = SettingsDocument.NormalizeFrameDurationMs(frameDurationMs);
        int clampedBitrate = Math.Clamp(audioBitrateKbps, SettingsDocument.MinAudioBitrateKbps, SettingsDocument.MaxAudioBitrateKbps);
        int clampedComplexity = Math.Clamp(opusComplexity, SettingsDocument.MinOpusComplexity, SettingsDocument.MaxOpusComplexity);

        bool frameChanged;
        bool wasStreaming;
        CancellationTokenSource? oldCts = null;
        Task? oldPump = null;
        Task? oldStats = null;
        OpusAudioCodec? oldCodec = null;

        lock (_gate)
        {
            _preferOpus = string.Equals(normalizedCodec, AudioParams.CodecOpus, StringComparison.OrdinalIgnoreCase);
            _audioBitrateKbps = clampedBitrate;
            _opusComplexity = clampedComplexity;
            _opusFec = opusFec;

            frameChanged = _frameDurationMs != normalizedFrameMs;
            wasStreaming = _streaming;
            if (!frameChanged)
            {
                _opusCodec?.UpdateEncoderConfig(clampedBitrate * 1000, clampedComplexity, opusFec);
                return;
            }

            _frameDurationMs = normalizedFrameMs;
            _frameBytes = ComputeFrameBytes(normalizedFrameMs);

            if (!wasStreaming)
            {
                oldCodec = _opusCodec;
                _opusCodec = null;
            }
            else
            {
                oldCts = _streamCts;
                oldPump = _pumpTask;
                oldStats = _statsTask;
                oldCodec = _opusCodec;
                _streamCts = null;
                _pumpTask = null;
                _statsTask = null;
                _opusCodec = null;
            }
        }

        if (!wasStreaming)
        {
            oldCodec?.Dispose();
            return;
        }

        await _sourceSwitchGate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            _loopbackSource.FrameAvailable -= OnLoopbackFrameAvailable;
            if (oldCts is not null)
            {
                oldCts.Cancel();
                var tasks = new[] { oldPump, oldStats }.Where(t => t is not null).Cast<Task>();
                try { await Task.WhenAll(tasks).WaitAsync(TimeSpan.FromSeconds(2), ct).ConfigureAwait(false); } catch { /* ignore */ }
                oldCts.Dispose();
            }
            try { await _loopbackSource.StopAsync(ct).ConfigureAwait(false); } catch { /* ignore */ }
            oldCodec?.Dispose();
            ClearTxQueue();

            ISession? currentSession;
            CancellationTokenSource newCts;
            lock (_gate)
            {
                currentSession = _session;
                if (!_streaming || currentSession is null) return;
                newCts = new CancellationTokenSource();
                _streamCts = newCts;
                _opusCodec = OpusAudioCodec.CreateForStereoAudio(
                    normalizedFrameMs,
                    clampedBitrate * 1000,
                    clampedComplexity,
                    opusFec);
            }

            _loopbackSource.FrameAvailable += OnLoopbackFrameAvailable;
            await _loopbackSource.StartAsync(SampleRate, ChannelsCount, normalizedFrameMs, ct).ConfigureAwait(false);

            CancellationToken streamToken = newCts.Token;
            _pumpTask = Task.Run(() => SenderPumpLoopAsync(normalizedFrameMs, streamToken), CancellationToken.None);
            _statsTask = Task.Run(() => StatsLogLoopAsync(streamToken), CancellationToken.None);
            _logger.LogInformation(
                "PcAudio hot-reconfigured: frameMs={FrameMs} codec={Codec} bitrate={Bitrate}kbps",
                normalizedFrameMs,
                normalizedCodec,
                clampedBitrate);
        }
        finally
        {
            _sourceSwitchGate.Release();
        }
    }

    public async Task StartAsync(ISession session, CancellationToken ct = default)
    {
        await StopAsync(ct).ConfigureAwait(false);

        Transition(FeatureState.Starting);

        CancellationTokenSource streamCts;
        lock (_gate)
        {
            _session = session;
            _streaming = true;
            streamCts = new CancellationTokenSource();
            _streamCts = streamCts;
        }

        ClearTxQueue();
        Interlocked.Exchange(ref _audioFramesSentThisSec, 0);
        Interlocked.Exchange(ref _gapFramesSentThisSec, 0);
        Interlocked.Exchange(ref _txWireBytesThisSec, 0);
        _lastCodecTag = Pcm16AudioCodec.CodecId;
        Volatile.Write(ref _lastOutputDbfs, AudioLevelMeter.MinDbfs);
        int frameMs;
        int bitrateKbps;
        int complexity;
        bool fec;
        lock (_gate)
        {
            frameMs = _frameDurationMs;
            bitrateKbps = _audioBitrateKbps;
            complexity = _opusComplexity;
            fec = _opusFec;
            if (_opusCodec is null || _opusCodec.FrameDurationMs != frameMs)
            {
                _opusCodec?.Dispose();
                _opusCodec = OpusAudioCodec.CreateForStereoAudio(frameMs, bitrateKbps * 1000, complexity, fec);
            }
            else
            {
                _opusCodec.UpdateEncoderConfig(bitrateKbps * 1000, complexity, fec);
            }
        }

        _loopbackSource.FrameAvailable += OnLoopbackFrameAvailable;
        try
        {
            await _loopbackSource.StartAsync(SampleRate, ChannelsCount, frameMs, ct).ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            _loopbackSource.FrameAvailable -= OnLoopbackFrameAvailable;
            lock (_gate)
            {
                _streaming = false;
                _session = null;
                _streamCts?.Dispose();
                _streamCts = null;
            }
            _logger.LogError(ex, "Failed to start loopback source");
            Transition(FeatureState.Error(ex.Message));
            return;
        }

        CancellationToken streamToken = streamCts.Token;
        _pumpTask = Task.Run(() => SenderPumpLoopAsync(frameMs, streamToken), CancellationToken.None);
        _statsTask = Task.Run(() => StatsLogLoopAsync(streamToken), CancellationToken.None);

        Transition(FeatureState.Active, $"streaming({_loopbackSource.CurrentDeviceName ?? _loopbackSource.Id})");
        _logger.LogInformation("PcAudioFeature started (session={SessionId})", session.SessionId);
    }

    public async Task MigrateSessionAsync(ISession session, CancellationToken ct = default)
    {
        bool shouldStart = false;
        lock (_gate)
        {
            if (!_streaming)
            {
                shouldStart = true;
            }
            else
            {
                _session = session;
            }
        }

        if (shouldStart)
        {
            await StartAsync(session, ct).ConfigureAwait(false);
            return;
        }

        _logger.LogInformation("PcAudioFeature migrated seamlessly to session={SessionId}", session.SessionId);
    }

    public async Task StopAsync(CancellationToken ct = default)
    {
        CancellationTokenSource? streamCts;
        Task? pumpTask;
        Task? statsTask;
        bool wasStreaming;

        lock (_gate)
        {
            wasStreaming = _streaming;
            _streaming = false;
            _session = null;
            streamCts = _streamCts;
            pumpTask = _pumpTask;
            statsTask = _statsTask;
            _streamCts = null;
            _pumpTask = null;
            _statsTask = null;
        }

        if (wasStreaming || streamCts is not null)
        {
            _loopbackSource.FrameAvailable -= OnLoopbackFrameAvailable;

            if (streamCts is not null)
            {
                streamCts.Cancel();
                var tasks = new[] { pumpTask, statsTask }.Where(t => t is not null).Cast<Task>();
                try { await Task.WhenAll(tasks).WaitAsync(TimeSpan.FromSeconds(2), ct).ConfigureAwait(false); } catch { /* ignore */ }
                streamCts.Dispose();
            }

            try { await _loopbackSource.StopAsync(ct).ConfigureAwait(false); } catch { /* ignore */ }
            ClearTxQueue();
            OpusAudioCodec? codecToDispose;
            lock (_gate)
            {
                codecToDispose = _opusCodec;
                _opusCodec = null;
            }
            codecToDispose?.Dispose();
            _logger.LogInformation("PcAudioFeature stopped");
        }

        if (State.Status != FeatureStatus.Off)
        {
            Transition(FeatureState.Off);
        }
    }

    private void OnLoopbackFrameAvailable(ReadOnlyMemory<byte> frame)
    {
        int expectedBytes = Volatile.Read(ref _frameBytes);
        if (!_streaming || frame.Length != expectedBytes) return;

        var copy = new byte[expectedBytes];
        frame.Span.CopyTo(copy);

        while (_txQueue.Count >= MaxQueuedFrames && _txQueue.TryDequeue(out _))
        {
            // Keep latency bounded by dropping oldest if WASAPI bursts.
        }
        _txQueue.Enqueue(copy);

        var (_, dbfs) = AudioLevelMeter.ComputeRmsDbfs(copy);
        Volatile.Write(ref _lastOutputDbfs, dbfs);
    }

    private async Task SenderPumpLoopAsync(int frameDurationMs, CancellationToken ct)
    {
        bool timerPeriodSet = timeBeginPeriod(1) == 0;
        using var timer = new PeriodicTimer(TimeSpan.FromMilliseconds(frameDurationMs));

        try
        {
            while (await timer.WaitForNextTickAsync(ct).ConfigureAwait(false))
            {
                if (!_streaming) break;
                ISession? session;
                OpusAudioCodec? opus;
                lock (_gate)
                {
                    session = _session;
                    opus = _opusCodec;
                }
                if (session is null) continue;

                ulong timestampUs = (ulong)(DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() * 1000L);
                Frame frame;
                if (_txQueue.TryDequeue(out byte[]? pcmFrame))
                {
                    bool useOpus = _preferOpus && opus is not null && session.PeerCaps.Contains(OpusAudioCodec.CodecId);
                    byte[] payload = useOpus ? opus!.EncodePcmBytes(pcmFrame) : pcmFrame;
                    byte kind = useOpus ? FrameKinds.AudioOpus : FrameKinds.Default;
                    _lastCodecTag = useOpus ? OpusAudioCodec.CodecId : Pcm16AudioCodec.CodecId;
                    Interlocked.Add(ref _txWireBytesThisSec, payload.Length);

                    frame = new Frame(
                        channel: Channels.PcAudio,
                        kind: kind,
                        flags: 0,
                        timestampUs: timestampUs,
                        payload: payload);
                    Interlocked.Increment(ref _audioFramesSentThisSec);
                }
                else
                {
                    frame = new Frame(
                        channel: Channels.PcAudio,
                        kind: 0,
                        flags: ProtocolConstants.FlagGapOrSilence,
                        timestampUs: timestampUs,
                        payload: Array.Empty<byte>());
                    Interlocked.Increment(ref _gapFramesSentThisSec);
                    Volatile.Write(ref _lastOutputDbfs, AudioLevelMeter.MinDbfs);
                }

                await session.SendFrameAsync(frame, ct).ConfigureAwait(false);
            }
        }
        catch (OperationCanceledException) { /* normal shutdown */ }
        catch (Exception ex)
        {
            _logger.LogError(ex, "PcAudioFeature sender pump failed");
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
                if (!_streaming) continue;

                long audioFrames = Interlocked.Exchange(ref _audioFramesSentThisSec, 0);
                long gapFrames = Interlocked.Exchange(ref _gapFramesSentThisSec, 0);
                long wireBytes = Interlocked.Exchange(ref _txWireBytesThisSec, 0);
                double kbps = wireBytes * 8.0 / 1000.0;
                double dbfs = Volatile.Read(ref _lastOutputDbfs);
                string bar = AudioLevelMeter.FormatBar(dbfs);
                string devName = _loopbackSource.CurrentDeviceName ?? "<none>";
                ISession? session;
                lock (_gate) session = _session;
                string xport = session?.IsUdpActive == true ? "udp" : "tcp";

                _logger.LogInformation(
                    "PcAudio(tx {Codec}/{Xport} {Kbps:F1}kbps {FrameMs}ms): fps={Total} audio={Audio} gap={Gap} q={QueueDepth} device='{Device}' rms={Dbfs:F1}dBFS {Bar}",
                    _lastCodecTag,
                    xport,
                    kbps,
                    Volatile.Read(ref _frameDurationMs),
                    audioFrames + gapFrames,
                    audioFrames,
                    gapFrames,
                    _txQueue.Count,
                    devName,
                    dbfs,
                    bar);
            }
        }
        catch (OperationCanceledException) { /* normal shutdown */ }
    }

    private void ClearTxQueue()
    {
        while (_txQueue.TryDequeue(out _)) { }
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
