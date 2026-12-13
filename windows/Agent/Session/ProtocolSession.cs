using System.Collections.Concurrent;
using System.Diagnostics;
using System.Runtime.CompilerServices;
using System.Threading.Channels;
using Microsoft.Extensions.Logging;
using PhonePeriph.Agent.Transport;
using PhonePeriph.Protocol;

namespace PhonePeriph.Agent.Session;

public enum SessionRole
{
    Initiator,
    Responder
}

/// <summary>
/// Multiplexed protocol session over an abstract <see cref="ITransport"/> (never references TcpClient).
/// Handles framing, mutual authentication, priority outbound queuing, channel dispatch, and 1s Ping/Pong RTT tracking.
/// </summary>
public sealed class ProtocolSession : ISession, IAsyncDisposable
{
    public static readonly IReadOnlyList<string> DefaultCaps = ProtocolConstants.DefaultV2Caps;

    private readonly ITransport _transport;
    private readonly SessionRole _role;
    private readonly string _localDeviceId;
    private readonly string _localDeviceName;
    private readonly byte[] _secretBytes;
    private readonly IReadOnlyList<string> _caps;
    private readonly ILogger _logger;
    private readonly TimeSpan _handshakeTimeout;
    private readonly TimeSpan _pingInterval;
    private readonly TimeSpan _rttLogInterval;
    private readonly TimeSpan _readIdleTimeout;
    private readonly bool _enableUdpMedia;
    private readonly int _preferredUdpPort;
    private readonly string? _peerIpOverride;
    private readonly Func<string, string, string?>? _peerAdmissionValidator;

    private readonly Channel<Frame> _highPriorityQueue = Channel.CreateBounded<Frame>(
        new BoundedChannelOptions(256) { FullMode = BoundedChannelFullMode.Wait });
    private readonly Channel<Frame> _normalPriorityQueue = Channel.CreateBounded<Frame>(
        new BoundedChannelOptions(256) { FullMode = BoundedChannelFullMode.Wait });
    private readonly Channel<ControlMessage> _handshakeChannel = Channel.CreateBounded<ControlMessage>(
        new BoundedChannelOptions(32) { FullMode = BoundedChannelFullMode.Wait });
    private readonly TaskCompletionSource _postAuthReady = new(TaskCreationOptions.RunContinuationsAsynchronously);
    private readonly object _controlPendingGate = new();
    private readonly Queue<Frame> _pendingControlFrames = new();
    private bool _controlSubscriberAttached;

    private readonly ConcurrentDictionary<byte, List<Channel<Frame>>> _subscribers = new();
    private readonly ConcurrentDictionary<long, long> _pendingPings = new();
    private readonly RttTracker _rttTracker = new();
    private readonly FrameDecoder _decoder = new();
    private readonly CancellationTokenSource _sessionCts = new();

    private HashSet<string> _peerCaps = new(StringComparer.Ordinal);
    private UdpMediaTransport? _udpTransport;
    private volatile bool _preferUdpMedia;
    private string? _resolvedPeerIp;
    private long _nextPingId;
    private long _lastRxTicks = Stopwatch.GetTimestamp();
    private int _closed;
    private SessionState _state = SessionState.Idle;
    private RttStats _rttStats = new();
    private readonly object _stateGate = new();

    private Task? _readTask;
    private Task? _writeTask;
    private Task? _pingTask;
    private Task? _rttLogTask;

    public ProtocolSession(
        ITransport transport,
        SessionRole role,
        string localDeviceId,
        string localDeviceName,
        byte[] secretBytes,
        ILogger logger,
        IReadOnlyList<string>? caps = null,
        string? sessionId = null,
        TimeSpan? handshakeTimeout = null,
        TimeSpan? pingInterval = null,
        TimeSpan? rttLogInterval = null,
        TimeSpan? readIdleTimeout = null,
        bool enableUdpMedia = true,
        int preferredUdpPort = ProtocolConstants.DefaultUdpMediaPort,
        string? peerIpOverride = null,
        Func<string, string, string?>? peerAdmissionValidator = null)
    {
        _transport = transport ?? throw new ArgumentNullException(nameof(transport));
        _role = role;
        _localDeviceId = localDeviceId;
        _localDeviceName = localDeviceName;
        _secretBytes = secretBytes;
        _logger = logger;
        _caps = caps ?? DefaultCaps;
        SessionId = sessionId ?? Guid.NewGuid().ToString("D");
        _handshakeTimeout = handshakeTimeout ?? TimeSpan.FromSeconds(10);
        _pingInterval = pingInterval ?? TimeSpan.FromSeconds(1);
        _rttLogInterval = rttLogInterval ?? TimeSpan.FromSeconds(5);
        _readIdleTimeout = readIdleTimeout ?? TimeSpan.FromSeconds(8);
        _enableUdpMedia = enableUdpMedia;
        _preferUdpMedia = enableUdpMedia;
        _preferredUdpPort = preferredUdpPort;
        _peerIpOverride = peerIpOverride;
        _peerAdmissionValidator = peerAdmissionValidator;
    }

    public string SessionId { get; }
    public string? LocalAuthRejectReason { get; private set; }
    public string? PeerAuthFailReason { get; private set; }

    public IReadOnlySet<string> PeerCaps
    {
        get { lock (_stateGate) return _peerCaps; }
    }

    public bool IsUdpActive => _preferUdpMedia && _udpTransport?.IsReady == true;

    public bool PreferUdpMedia
    {
        get => _preferUdpMedia;
        set => _preferUdpMedia = value;
    }

    public string? TlsProtocol => _transport.TlsProtocol;

    public SessionState State
    {
        get { lock (_stateGate) return _state; }
        private set
        {
            lock (_stateGate) _state = value;
            StateChanged?.Invoke(value);
        }
    }

    public RttStats RttStats
    {
        get { lock (_stateGate) return _rttStats; }
        private set
        {
            lock (_stateGate) _rttStats = value;
            RttStatsChanged?.Invoke(value);
        }
    }

    public event Action<SessionState>? StateChanged;
    public event Action<RttStats>? RttStatsChanged;

    public Task Completion => Task.WhenAll(
        _readTask ?? Task.CompletedTask,
        _writeTask ?? Task.CompletedTask);

    public async Task<bool> StartAndAuthenticateAsync(CancellationToken ct = default)
    {
        if (Volatile.Read(ref _closed) != 0) return false;
        Interlocked.Exchange(ref _lastRxTicks, Stopwatch.GetTimestamp());
        State = SessionState.Handshaking;
        _logger.LogInformation("Session {SessionId} starting handshake as {Role}", SessionId, _role);

        _writeTask = Task.Run(() => WriteLoopAsync(_sessionCts.Token), CancellationToken.None);
        _readTask = Task.Run(() => ReadLoopAsync(_sessionCts.Token), CancellationToken.None);

        using var linked = CancellationTokenSource.CreateLinkedTokenSource(ct, _sessionCts.Token);
        linked.CancelAfter(_handshakeTimeout);

        try
        {
            await PerformHandshakeAsync(linked.Token).ConfigureAwait(false);
            return true;
        }
        catch (OperationCanceledException)
        {
            await CloseAsync("handshake_timeout_or_cancelled", CancellationToken.None).ConfigureAwait(false);
            return false;
        }
        catch (Exception ex)
        {
            if (LocalAuthRejectReason is not null || ProtocolConstants.IsBusyAuthFailReason(PeerAuthFailReason))
            {
                _logger.LogInformation("Session {SessionId} handshake declined: {Reason}", SessionId, ex.Message);
            }
            else
            {
                _logger.LogWarning("Session {SessionId} handshake failed: {Reason}", SessionId, ex.Message);
            }
            await CloseAsync($"handshake_failed:{ex.Message}", CancellationToken.None).ConfigureAwait(false);
            return false;
        }
    }

    public async Task SendFrameAsync(Frame frame, CancellationToken ct = default)
    {
        if (Volatile.Read(ref _closed) != 0) return;

        var udp = _udpTransport;
        if (_preferUdpMedia &&
            udp is not null &&
            udp.IsReady &&
            IsUdpEligibleChannel(frame.Channel) &&
            (frame.Flags & ProtocolConstants.FlagReliable) == 0)
        {
            byte[] encoded = FrameCodec.Encode(frame);
            if (encoded.Length <= ProtocolConstants.MaxUdpFrameBytes &&
                await udp.SendEncodedFrameAsync(encoded, ct).ConfigureAwait(false))
            {
                return;
            }
        }

        var target = IsHighPriorityChannel(frame.Channel) ? _highPriorityQueue : _normalPriorityQueue;
        try
        {
            await target.Writer.WriteAsync(frame, ct).ConfigureAwait(false);
        }
        catch (ChannelClosedException)
        {
            // Session is already closing.
        }
    }

    public async IAsyncEnumerable<Frame> IncomingFramesAsync(
        byte channel,
        [EnumeratorCancellation] CancellationToken ct = default)
    {
        var subChannel = Channel.CreateBounded<Frame>(
            new BoundedChannelOptions(128) { FullMode = BoundedChannelFullMode.DropOldest });
        var list = _subscribers.GetOrAdd(channel, _ => new List<Channel<Frame>>());
        lock (list) list.Add(subChannel);

        if (channel == Channels.Control)
        {
            lock (_controlPendingGate)
            {
                if (!_controlSubscriberAttached)
                {
                    while (_pendingControlFrames.Count > 0)
                    {
                        subChannel.Writer.TryWrite(_pendingControlFrames.Dequeue());
                    }
                    _controlSubscriberAttached = true;
                }
            }
        }

        using var linked = CancellationTokenSource.CreateLinkedTokenSource(ct, _sessionCts.Token);
        try
        {
            while (await subChannel.Reader.WaitToReadAsync(linked.Token).ConfigureAwait(false))
            {
                while (subChannel.Reader.TryRead(out var frame))
                {
                    yield return frame;
                }
            }
        }
        finally
        {
            lock (list) list.Remove(subChannel);
            subChannel.Writer.TryComplete();
        }
    }

    public async Task SendByeAndCloseAsync(string reason, CancellationToken ct = default)
    {
        if (Volatile.Read(ref _closed) == 0 && State.Status == SessionStatus.Authenticated)
        {
            try
            {
                await SendControlAsync(new ControlMessage.Bye(reason), ct).ConfigureAwait(false);
                await Task.Delay(30, ct).ConfigureAwait(false);
            }
            catch
            {
                // Best effort.
            }
        }
        await CloseAsync(reason, CancellationToken.None).ConfigureAwait(false);
    }

    public async Task CloseAsync(string reason = "closed", CancellationToken ct = default)
    {
        if (Interlocked.Exchange(ref _closed, 1) != 0) return;

        _logger.LogInformation("Closing session {SessionId} reason={Reason}", SessionId, reason);
        if (State.Status != SessionStatus.Closed)
        {
            State = SessionState.Closed(reason);
        }

        _highPriorityQueue.Writer.TryComplete();
        _normalPriorityQueue.Writer.TryComplete();
        _handshakeChannel.Writer.TryComplete();
        _postAuthReady.TrySetCanceled();

        foreach (var kvp in _subscribers)
        {
            lock (kvp.Value)
            {
                foreach (var ch in kvp.Value) ch.Writer.TryComplete();
            }
        }

        _sessionCts.Cancel();
        var udp = _udpTransport;
        _udpTransport = null;
        if (udp is not null)
        {
            try { await udp.DisposeAsync().ConfigureAwait(false); } catch { /* ignore */ }
        }
        try
        {
            await _transport.CloseAsync(CancellationToken.None).ConfigureAwait(false);
        }
        catch
        {
            // Ignore close errors.
        }
    }

    public async ValueTask DisposeAsync()
    {
        await CloseAsync("disposed", CancellationToken.None).ConfigureAwait(false);
        _sessionCts.Dispose();
    }

    private async Task PerformHandshakeAsync(CancellationToken ct)
    {
        byte[] localNonce = AuthHelper.GenerateNonce();
        var localHello = new ControlMessage.Hello(
            V: ProtocolConstants.ProtocolVersion,
            DeviceId: _localDeviceId,
            DeviceName: _localDeviceName,
            Nonce: AuthHelper.EncodeBase64(localNonce),
            Caps: _caps);
        await SendControlAsync(localHello, ct).ConfigureAwait(false);

        var peerHello = await AwaitHandshakeMessageAsync<ControlMessage.Hello>("Hello", ct).ConfigureAwait(false);
        if (peerHello.V < ProtocolConstants.MinProtocolVersion)
        {
            await SendAuthFailAndWaitAsync("unsupported_version", ct).ConfigureAwait(false);
            throw new ProtocolException($"Unsupported peer version: {peerHello.V}");
        }
        if (string.IsNullOrEmpty(peerHello.DeviceId))
        {
            await SendAuthFailAndWaitAsync("invalid_hello", ct).ConfigureAwait(false);
            throw new ProtocolException("Empty peer deviceId");
        }

        byte[] peerNonce;
        try
        {
            peerNonce = AuthHelper.DecodeNonceBase64(peerHello.Nonce);
        }
        catch (ProtocolException)
        {
            await SendAuthFailAndWaitAsync("invalid_hello", ct).ConfigureAwait(false);
            throw;
        }

        int negotiatedVersion = AuthHelper.NegotiateVersion(ProtocolConstants.ProtocolVersion, peerHello.V);

        (byte[] nonceA, string deviceIdA, byte[] nonceB, string deviceIdB) = _role == SessionRole.Initiator
            ? (localNonce, _localDeviceId, peerNonce, peerHello.DeviceId)
            : (peerNonce, peerHello.DeviceId, localNonce, _localDeviceId);

        string myProof = AuthHelper.ComputeProofBase64(_secretBytes, nonceA, nonceB, deviceIdA, deviceIdB);
        await SendControlAsync(new ControlMessage.AuthProof(myProof), ct).ConfigureAwait(false);

        var peerProof = await AwaitHandshakeMessageAsync<ControlMessage.AuthProof>("AuthProof", ct).ConfigureAwait(false);
        bool valid = AuthHelper.VerifyProofBase64(_secretBytes, nonceA, nonceB, deviceIdA, deviceIdB, peerProof.Proof);
        if (!valid)
        {
            await SendAuthFailAndWaitAsync("invalid_proof", ct).ConfigureAwait(false);
            throw new ProtocolException("invalid_proof");
        }

        if (_peerAdmissionValidator is not null)
        {
            string? rejectReason = _peerAdmissionValidator(peerHello.DeviceId, peerHello.DeviceName);
            if (!string.IsNullOrEmpty(rejectReason))
            {
                LocalAuthRejectReason = rejectReason;
                await SendAuthFailAndWaitAsync(rejectReason, ct).ConfigureAwait(false);
                throw new ProtocolException($"Peer rejected: {rejectReason}");
            }
        }

        await SendControlAsync(ControlMessage.AuthOk.Instance, ct).ConfigureAwait(false);
        await AwaitHandshakeMessageAsync<ControlMessage.AuthOk>("AuthOk", ct).ConfigureAwait(false);

        lock (_stateGate)
        {
            _peerCaps = new HashSet<string>(peerHello.Caps, StringComparer.Ordinal);
        }
        State = SessionState.Authenticated(peerHello.DeviceId, peerHello.DeviceName);
        _postAuthReady.TrySetResult();
        _logger.LogInformation("Session {SessionId} authenticated peer={PeerName} ({PeerId}) tls={Tls} caps=[{Caps}]",
            SessionId, peerHello.DeviceName, peerHello.DeviceId, TlsProtocol ?? "none", string.Join(",", peerHello.Caps));

        await TryStartUdpMediaAsync(negotiatedVersion, nonceA, nonceB, deviceIdA, deviceIdB, ct).ConfigureAwait(false);

        _pingTask = Task.Run(() => PingLoopAsync(_sessionCts.Token), CancellationToken.None);
        _rttLogTask = Task.Run(() => RttLogLoopAsync(_sessionCts.Token), CancellationToken.None);
    }

    private async Task TryStartUdpMediaAsync(
        int negotiatedVersion,
        byte[] nonceA,
        byte[] nonceB,
        string deviceIdA,
        string deviceIdB,
        CancellationToken ct)
    {
        if (!_enableUdpMedia || negotiatedVersion < 2 || !PeerCaps.Contains("udp")) return;
        string? peerIp = !string.IsNullOrWhiteSpace(_peerIpOverride) ? _peerIpOverride : _transport.RemoteIp;
        if (string.IsNullOrWhiteSpace(peerIp)) return;

        _resolvedPeerIp = peerIp;
        var keys = AuthHelper.DeriveUdpKeys(_secretBytes, nonceA, nonceB, deviceIdA, deviceIdB);
        (byte[] sendKey, byte[] recvKey) = _role == SessionRole.Initiator
            ? (keys.KeyAtoB, keys.KeyBtoA)
            : (keys.KeyBtoA, keys.KeyAtoB);

        var udp = new UdpMediaTransport(
            sendKey: sendKey,
            recvKey: recvKey,
            sessionTag: keys.SessionTag,
            preferredPort: _preferredUdpPort,
            onFrameReceived: HandleIncomingUdpFrameAsync,
            logger: _loggerFactoryOrNullLogger());
        udp.Start();
        _udpTransport = udp;

        _logger.LogInformation("Advertising UdpOffer(port={Port}) to peer {PeerIp}", udp.LocalPort, peerIp);
        await SendControlAsync(new ControlMessage.UdpOffer(udp.LocalPort), ct).ConfigureAwait(false);
    }

    private ILogger _loggerFactoryOrNullLogger() => _logger;

    private async Task<T> AwaitHandshakeMessageAsync<T>(string expected, CancellationToken ct) where T : ControlMessage
    {
        while (true)
        {
            ControlMessage msg;
            try
            {
                msg = await _handshakeChannel.Reader.ReadAsync(ct).ConfigureAwait(false);
            }
            catch (ChannelClosedException)
            {
                throw new ProtocolException($"Connection closed while awaiting {expected}");
            }

            if (msg is ControlMessage.Unknown) continue;
            if (msg is ControlMessage.AuthFail fail)
            {
                PeerAuthFailReason = fail.Reason;
                throw new ProtocolException($"Peer AuthFail: {fail.Reason}");
            }
            if (msg is T match) return match;

            await SendAuthFailAndWaitAsync("unexpected_message", ct).ConfigureAwait(false);
            throw new ProtocolException($"Expected {expected}, got {msg.GetType().Name}");
        }
    }

    private async Task SendAuthFailAndWaitAsync(string reason, CancellationToken ct)
    {
        try
        {
            await SendControlAsync(new ControlMessage.AuthFail(reason), ct).ConfigureAwait(false);
            await Task.Delay(40, ct).ConfigureAwait(false);
        }
        catch
        {
            // Best effort.
        }
    }

    private Task SendControlAsync(ControlMessage msg, CancellationToken ct)
    {
        byte[] payload = ControlJson.Encode(msg);
        ulong tsUs = (ulong)(Stopwatch.GetTimestamp() * 1_000_000L / Stopwatch.Frequency);
        return SendFrameAsync(new Frame(Channels.Control, 0, 0, tsUs, payload), ct);
    }

    private async Task ReadLoopAsync(CancellationToken ct)
    {
        byte[] buffer = new byte[16 * 1024];
        try
        {
            while (!ct.IsCancellationRequested && Volatile.Read(ref _closed) == 0)
            {
                int read = await _transport.ReadAsync(buffer, ct).ConfigureAwait(false);
                if (read <= 0)
                {
                    string reason = _decoder.HasPendingBytes ? "eof_mid_frame" : "eof";
                    await CloseAsync(reason, CancellationToken.None).ConfigureAwait(false);
                    return;
                }

                Interlocked.Exchange(ref _lastRxTicks, Stopwatch.GetTimestamp());

                var frames = _decoder.Feed(buffer, 0, read);
                foreach (var frame in frames)
                {
                    await HandleIncomingFrameAsync(frame, ct).ConfigureAwait(false);
                }
            }
        }
        catch (OperationCanceledException)
        {
            // Normal shutdown.
        }
        catch (ProtocolException ex)
        {
            _logger.LogError("Protocol error on session {SessionId}: {Message}", SessionId, ex.Message);
            await CloseAsync($"protocol_error:{ex.Message}", CancellationToken.None).ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            if (Volatile.Read(ref _closed) == 0)
            {
                _logger.LogWarning("Read error on session {SessionId}: {Message}", SessionId, ex.Message);
                await CloseAsync($"read_error:{ex.Message}", CancellationToken.None).ConfigureAwait(false);
            }
        }
    }

    private async Task HandleIncomingFrameAsync(Frame frame, CancellationToken ct)
    {
        if (frame.Channel == Channels.Control)
        {
            if (frame.Kind != 0) return;
            var msg = ControlJson.Decode(frame.Payload);
            if (msg is ControlMessage.Unknown) return;

            if (State.Status != SessionStatus.Authenticated)
            {
                if (msg is ControlMessage.StartFeature or ControlMessage.StopFeature or ControlMessage.Settings)
                {
                    throw new ProtocolException($"Control message {msg.GetType().Name} received before AuthOk");
                }
                await _handshakeChannel.Writer.WriteAsync(msg, ct).ConfigureAwait(false);
                if (msg is ControlMessage.AuthOk)
                {
                    await _postAuthReady.Task.WaitAsync(ct).ConfigureAwait(false);
                }
                return;
            }

            switch (msg)
            {
                case ControlMessage.Ping ping:
                    await SendControlAsync(new ControlMessage.Pong(ping.Id), ct).ConfigureAwait(false);
                    break;
                case ControlMessage.Pong pong:
                    if (_pendingPings.TryRemove(pong.Id, out long sentTs))
                    {
                        long recvTs = Stopwatch.GetTimestamp();
                        double sentUs = (double)sentTs * 1_000_000.0 / Stopwatch.Frequency;
                        double recvUs = (double)recvTs * 1_000_000.0 / Stopwatch.Frequency;
                        double rttUs = Math.Max(0.0, recvUs - sentUs);
                        double? offsetSampleUs = frame.TimestampUs > 0
                            ? (recvUs - rttUs / 2.0) - (double)frame.TimestampUs
                            : null;
                        RttStats = _rttTracker.RecordSample(rttUs / 1000.0, offsetSampleUs);
                    }
                    break;
                case ControlMessage.UdpOffer udpOffer:
                    if (_udpTransport is not null && !string.IsNullOrWhiteSpace(_resolvedPeerIp))
                    {
                        _udpTransport.SetRemoteEndpoint(_resolvedPeerIp, udpOffer.Port);
                    }
                    break;
                case ControlMessage.Bye bye:
                    _logger.LogInformation("Received Bye from peer: {Reason}", bye.Reason);
                    await CloseAsync($"peer_bye:{bye.Reason}", CancellationToken.None).ConfigureAwait(false);
                    return;
            }

            DispatchToSubscribers(frame);
        }
        else
        {
            if (State.Status != SessionStatus.Authenticated)
            {
                _logger.LogWarning("Ignoring pre-auth frame on channel={Channel}", frame.Channel);
                return;
            }
            DispatchToSubscribers(frame);
        }
    }

    private Task HandleIncomingUdpFrameAsync(Frame frame)
    {
        if (Volatile.Read(ref _closed) != 0 || State.Status != SessionStatus.Authenticated)
        {
            return Task.CompletedTask;
        }
        // Control and Keyboard frames are strictly restricted to authenticated TLS TCP.
        if (!IsUdpEligibleChannel(frame.Channel))
        {
            return Task.CompletedTask;
        }
        Interlocked.Exchange(ref _lastRxTicks, Stopwatch.GetTimestamp());
        DispatchToSubscribers(frame);
        return Task.CompletedTask;
    }

    private void DispatchToSubscribers(Frame frame)
    {
        if (frame.Channel == Channels.Control)
        {
            lock (_controlPendingGate)
            {
                if (!_controlSubscriberAttached)
                {
                    if (_pendingControlFrames.Count >= 64)
                    {
                        _pendingControlFrames.Dequeue();
                    }
                    _pendingControlFrames.Enqueue(frame);
                    return;
                }
            }
        }

        if (_subscribers.TryGetValue(frame.Channel, out var list))
        {
            lock (list)
            {
                foreach (var ch in list)
                {
                    ch.Writer.TryWrite(frame);
                }
            }
        }
    }

    private async Task WriteLoopAsync(CancellationToken ct)
    {
        try
        {
            while (!ct.IsCancellationRequested && Volatile.Read(ref _closed) == 0)
            {
                if (!_highPriorityQueue.Reader.TryRead(out var frame))
                {
                    var highWait = _highPriorityQueue.Reader.WaitToReadAsync(ct).AsTask();
                    var normWait = _normalPriorityQueue.Reader.WaitToReadAsync(ct).AsTask();
                    await Task.WhenAny(highWait, normWait).ConfigureAwait(false);

                    if (!_highPriorityQueue.Reader.TryRead(out frame) &&
                        !_normalPriorityQueue.Reader.TryRead(out frame))
                    {
                        if (_highPriorityQueue.Reader.Completion.IsCompleted &&
                            _normalPriorityQueue.Reader.Completion.IsCompleted)
                        {
                            break;
                        }
                        continue;
                    }
                }

                byte[] encoded = FrameCodec.Encode(frame);
                await _transport.WriteAsync(encoded, ct).ConfigureAwait(false);
            }
        }
        catch (OperationCanceledException)
        {
            // Normal shutdown.
        }
        catch (Exception ex)
        {
            if (Volatile.Read(ref _closed) == 0)
            {
                _logger.LogWarning("Write error on session {SessionId}: {Message}", SessionId, ex.Message);
                await CloseAsync($"write_error:{ex.Message}", CancellationToken.None).ConfigureAwait(false);
            }
        }
    }

    private async Task PingLoopAsync(CancellationToken ct)
    {
        try
        {
            while (!ct.IsCancellationRequested && State.Status == SessionStatus.Authenticated)
            {
                await Task.Delay(_pingInterval, ct).ConfigureAwait(false);
                if (State.Status != SessionStatus.Authenticated) break;

                long elapsedTicks = Stopwatch.GetTimestamp() - Interlocked.Read(ref _lastRxTicks);
                if (elapsedTicks > _readIdleTimeout.TotalSeconds * Stopwatch.Frequency)
                {
                    double elapsedSec = (double)elapsedTicks / Stopwatch.Frequency;
                    _logger.LogWarning("Session {SessionId} read idle timeout ({Elapsed:F1}s > {Limit:F1}s); closing",
                        SessionId, elapsedSec, _readIdleTimeout.TotalSeconds);
                    await CloseAsync("ping_timeout", CancellationToken.None).ConfigureAwait(false);
                    return;
                }

                long id = Interlocked.Increment(ref _nextPingId);
                _pendingPings[id] = Stopwatch.GetTimestamp();
                PruneStalePings();
                await SendControlAsync(new ControlMessage.Ping(id), ct).ConfigureAwait(false);
            }
        }
        catch (OperationCanceledException)
        {
            // Normal shutdown.
        }
        catch (Exception ex)
        {
            _logger.LogDebug("PingLoop ended: {Message}", ex.Message);
        }
    }

    private async Task RttLogLoopAsync(CancellationToken ct)
    {
        try
        {
            while (!ct.IsCancellationRequested && State.Status == SessionStatus.Authenticated)
            {
                await Task.Delay(_rttLogInterval, ct).ConfigureAwait(false);
                var s = RttStats;
                var udp = _udpTransport;
                if (s.SampleCount60s > 0)
                {
                    if (udp is not null)
                    {
                        _logger.LogInformation(
                            "RTT(60s n={Count}): last={Last:F2}ms ewma={Ewma:F2}ms p50={P50:F2}ms p95={P95:F2}ms | UDP(ready={Ready} tx={Tx} rx={Rx} drop={Drop})",
                            s.SampleCount60s, s.LastMs ?? 0, s.EwmaMs ?? 0, s.P50Ms ?? 0, s.P95Ms ?? 0,
                            udp.IsReady, udp.TxPackets, udp.RxPackets, udp.DroppedPackets);
                    }
                    else
                    {
                        _logger.LogInformation(
                            "RTT(60s n={Count}): last={Last:F2}ms ewma={Ewma:F2}ms p50={P50:F2}ms p95={P95:F2}ms",
                            s.SampleCount60s, s.LastMs ?? 0, s.EwmaMs ?? 0, s.P50Ms ?? 0, s.P95Ms ?? 0);
                    }
                }
            }
        }
        catch (OperationCanceledException)
        {
            // Normal shutdown.
        }
    }

    private void PruneStalePings()
    {
        long cutoff = Stopwatch.GetTimestamp() - 60L * Stopwatch.Frequency;
        foreach (var kvp in _pendingPings)
        {
            if (kvp.Value < cutoff)
            {
                _pendingPings.TryRemove(kvp.Key, out _);
            }
        }
    }

    public static bool IsHighPriorityChannel(byte channel) =>
        channel is Channels.Control or Channels.Mouse or Channels.Keyboard;

    public static bool IsUdpEligibleChannel(byte channel) =>
        channel is Channels.Mic or Channels.PcAudio or Channels.PhoneAudio or Channels.Mouse;
}
