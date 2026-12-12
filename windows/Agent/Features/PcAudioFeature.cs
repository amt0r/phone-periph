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
    private CancellationTokenSource? _sessionCts;
    private CancellationTokenSource? _streamCts;
    private Task? _controlRxTask;
    private Task? _pumpTask;
    private Task? _statsTask;

    private volatile bool _streaming;
    private bool _excludeSelfProcess;
    private long _audioFramesSentThisSec;
    private long _gapFramesSentThisSec;
    private double _lastOutputDbfs = AudioLevelMeter.MinDbfs;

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
                if (_session is not null)
                {
                    Transition(FeatureState.Active, $"source={desired.Id}");
                }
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
                await desired.StartAsync(SampleRate, ChannelsCount, ct).ConfigureAwait(false);
                Transition(FeatureState.Active, $"streaming({desired.CurrentDeviceName ?? desired.Id})");
            }
            catch (Exception ex)
            {
                desired.FrameAvailable -= OnLoopbackFrameAvailable;
                _logger.LogError(ex, "Failed starting {Next}; falling back to {Fallback}", desired.Id, previous.Id);
                _loopbackSource = previous;
                previous.FrameAvailable += OnLoopbackFrameAvailable;
                await previous.StartAsync(SampleRate, ChannelsCount, ct).ConfigureAwait(false);
                Transition(FeatureState.Active, $"streaming({previous.CurrentDeviceName ?? previous.Id})");
            }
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
        var sessionCts = new CancellationTokenSource();
        lock (_gate)
        {
            _session = session;
            _sessionCts = sessionCts;
        }

        _controlRxTask = Task.Run(() => ReceiveControlLoopAsync(session, sessionCts.Token), CancellationToken.None);
        Transition(FeatureState.Active, $"source={_loopbackSource.Id}");
    }

    public async Task MigrateSessionAsync(ISession session, CancellationToken ct = default)
    {
        CancellationTokenSource? oldSessionCts;
        Task? oldControlTask;
        bool shouldStart = false;

        lock (_gate)
        {
            if (_sessionCts is null)
            {
                shouldStart = true;
            }
            oldSessionCts = _sessionCts;
            oldControlTask = _controlRxTask;
            _sessionCts = null;
            _controlRxTask = null;
        }

        if (shouldStart)
        {
            await StartAsync(session, ct).ConfigureAwait(false);
            return;
        }

        if (oldSessionCts is not null)
        {
            oldSessionCts.Cancel();
            if (oldControlTask is not null)
            {
                try { await oldControlTask.WaitAsync(TimeSpan.FromSeconds(1), ct).ConfigureAwait(false); } catch { /* ignore */ }
            }
            oldSessionCts.Dispose();
        }

        var nextSessionCts = new CancellationTokenSource();
        lock (_gate)
        {
            _session = session;
            _sessionCts = nextSessionCts;
        }

        _controlRxTask = Task.Run(() => ReceiveControlLoopAsync(session, nextSessionCts.Token), CancellationToken.None);
        _logger.LogInformation("PcAudioFeature migrated seamlessly to session={SessionId} (streaming={Streaming})",
            session.SessionId, _streaming);

        if (_streaming)
        {
            var audioParams = new AudioParams(SampleRate, ChannelsCount, AudioParams.CodecPcm16);
            await SendControlAsync(session, new ControlMessage.StartFeature(FeatureId, audioParams.ToJsonObject()), ct)
                .ConfigureAwait(false);
        }
    }

    public async Task StopAsync(CancellationToken ct = default)
    {
        await StopStreamingInternalAsync("session_stopped").ConfigureAwait(false);

        CancellationTokenSource? sessionCts;
        Task? controlTask;
        lock (_gate)
        {
            sessionCts = _sessionCts;
            controlTask = _controlRxTask;
            _sessionCts = null;
            _controlRxTask = null;
            _session = null;
        }

        if (sessionCts is not null)
        {
            sessionCts.Cancel();
            if (controlTask is not null)
            {
                try { await controlTask.WaitAsync(TimeSpan.FromSeconds(2), ct).ConfigureAwait(false); } catch { /* ignore */ }
            }
            sessionCts.Dispose();
        }

        if (State.Status != FeatureStatus.Off)
        {
            Transition(FeatureState.Off);
        }
    }

    public async Task RequestStartPcAudioAsync(CancellationToken ct = default)
    {
        ISession? session;
        lock (_gate) session = _session;
        if (session is null)
        {
            _logger.LogWarning("Cannot start PC audio: no active session");
            return;
        }

        var audioParams = new AudioParams(SampleRate, ChannelsCount, AudioParams.CodecPcm16);
        await SendControlAsync(session, new ControlMessage.StartFeature(FeatureId, audioParams.ToJsonObject()), ct)
            .ConfigureAwait(false);
        _logger.LogInformation("Sent StartFeature(pcAudio) 48000Hz/2ch/pcm16 to phone");

        await StartStreamingInternalAsync("local_request", ct).ConfigureAwait(false);
    }

    public async Task RequestStopPcAudioAsync(CancellationToken ct = default)
    {
        await StopStreamingInternalAsync("local_request", ct).ConfigureAwait(false);

        ISession? session;
        lock (_gate) session = _session;
        if (session is not null)
        {
            await SendControlAsync(session, new ControlMessage.StopFeature(FeatureId), ct).ConfigureAwait(false);
            _logger.LogInformation("Sent StopFeature(pcAudio) to phone");
        }
    }

    private async Task StartStreamingInternalAsync(string trigger, CancellationToken ct = default)
    {
        ISession? session;
        lock (_gate)
        {
            session = _session;
            if (_streaming || session is null)
            {
                return;
            }
            _streaming = true;
            _streamCts = new CancellationTokenSource();
        }

        ClearTxQueue();
        Interlocked.Exchange(ref _audioFramesSentThisSec, 0);
        Interlocked.Exchange(ref _gapFramesSentThisSec, 0);
        Volatile.Write(ref _lastOutputDbfs, AudioLevelMeter.MinDbfs);

        _loopbackSource.FrameAvailable += OnLoopbackFrameAvailable;
        try
        {
            await _loopbackSource.StartAsync(SampleRate, ChannelsCount, ct).ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            _loopbackSource.FrameAvailable -= OnLoopbackFrameAvailable;
            lock (_gate)
            {
                _streaming = false;
                _streamCts?.Dispose();
                _streamCts = null;
            }
            _logger.LogError(ex, "Failed to start loopback source ({Trigger})", trigger);
            Transition(FeatureState.Error(ex.Message));
            return;
        }

        CancellationToken streamToken = _streamCts.Token;
        _pumpTask = Task.Run(() => SenderPumpLoopAsync(streamToken), CancellationToken.None);
        _statsTask = Task.Run(() => StatsLogLoopAsync(streamToken), CancellationToken.None);

        Transition(FeatureState.Active, $"streaming({_loopbackSource.CurrentDeviceName ?? _loopbackSource.Id})");
        _logger.LogInformation("PcAudioFeature streaming started (trigger={Trigger})", trigger);
    }

    private async Task StopStreamingInternalAsync(string reason, CancellationToken ct = default)
    {
        CancellationTokenSource? streamCts;
        Task? pumpTask;
        Task? statsTask;
        bool wasStreaming;

        lock (_gate)
        {
            wasStreaming = _streaming;
            _streaming = false;
            streamCts = _streamCts;
            pumpTask = _pumpTask;
            statsTask = _statsTask;
            _streamCts = null;
            _pumpTask = null;
            _statsTask = null;
        }

        if (!wasStreaming && streamCts is null) return;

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

        if (_session is not null)
        {
            Transition(FeatureState.Active, $"source={_loopbackSource.Id}");
        }
        _logger.LogInformation("PcAudioFeature streaming stopped (reason={Reason})", reason);
    }

    private void OnLoopbackFrameAvailable(ReadOnlyMemory<byte> frame)
    {
        if (!_streaming || frame.Length != FrameBytes) return;

        var copy = new byte[FrameBytes];
        frame.Span.CopyTo(copy);

        while (_txQueue.Count >= MaxQueuedFrames && _txQueue.TryDequeue(out _))
        {
            // Keep latency bounded by dropping oldest if WASAPI bursts.
        }
        _txQueue.Enqueue(copy);

        var (_, dbfs) = AudioLevelMeter.ComputeRmsDbfs(copy);
        Volatile.Write(ref _lastOutputDbfs, dbfs);
    }

    private async Task SenderPumpLoopAsync(CancellationToken ct)
    {
        bool timerPeriodSet = timeBeginPeriod(1) == 0;
        using var timer = new PeriodicTimer(TimeSpan.FromMilliseconds(FrameDurationMs));

        try
        {
            while (await timer.WaitForNextTickAsync(ct).ConfigureAwait(false))
            {
                if (!_streaming) break;
                ISession? session;
                lock (_gate) session = _session;
                if (session is null) continue;

                ulong timestampUs = (ulong)(DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() * 1000L);
                Frame frame;
                if (_txQueue.TryDequeue(out byte[]? pcmFrame))
                {
                    frame = new Frame(
                        channel: Channels.PcAudio,
                        kind: 0,
                        flags: 0,
                        timestampUs: timestampUs,
                        payload: pcmFrame);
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
                double dbfs = Volatile.Read(ref _lastOutputDbfs);
                string bar = AudioLevelMeter.FormatBar(dbfs);
                string devName = _loopbackSource.CurrentDeviceName ?? "<none>";

                _logger.LogInformation(
                    "PcAudio(tx): fps={Total} audio={Audio} gap={Gap} q={QueueDepth} device='{Device}' rms={Dbfs:F1}dBFS {Bar}",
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

                switch (msg)
                {
                    case ControlMessage.StartFeature sf when string.Equals(sf.Feature, FeatureId, StringComparison.Ordinal):
                        _logger.LogInformation("Received remote StartFeature(pcAudio)");
                        await StartStreamingInternalAsync("remote_StartFeature", ct).ConfigureAwait(false);
                        await SendControlAsync(session, new ControlMessage.FeatureState(FeatureId, "running", "48kHz stereo"), ct)
                            .ConfigureAwait(false);
                        break;

                    case ControlMessage.StopFeature stop when string.Equals(stop.Feature, FeatureId, StringComparison.Ordinal):
                        _logger.LogInformation("Received remote StopFeature(pcAudio)");
                        await StopStreamingInternalAsync("remote_StopFeature", ct).ConfigureAwait(false);
                        await SendControlAsync(session, new ControlMessage.FeatureState(FeatureId, "stopped", "remote_StopFeature"), ct)
                            .ConfigureAwait(false);
                        break;

                    case ControlMessage.FeatureState fs when string.Equals(fs.Feature, FeatureId, StringComparison.Ordinal):
                        _logger.LogInformation("Phone PcAudioFeature state={State} detail={Detail}", fs.State, fs.Detail ?? "");
                        break;
                }
            }
        }
        catch (OperationCanceledException) { /* normal shutdown */ }
    }

    private void ClearTxQueue()
    {
        while (_txQueue.TryDequeue(out _)) { }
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
