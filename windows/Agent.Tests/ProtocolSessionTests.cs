using System.Threading.Channels;
using Microsoft.Extensions.Logging.Abstractions;
using PhonePeriph.Agent.Session;
using PhonePeriph.Agent.Transport;
using PhonePeriph.Protocol;
using Xunit;

namespace PhonePeriph.Agent.Tests;

public sealed class ProtocolSessionTests
{
    private sealed class InMemoryTransport : ITransport
    {
        private readonly Channel<byte[]> _inbound;
        private readonly Channel<byte[]> _outbound;
        private int _closed;
        private byte[]? _currentChunk;
        private int _currentOffset;
        private TransportState _state = TransportState.Connected(new Endpoint("mem", 0, "fake-mem"));

        public InMemoryTransport(Channel<byte[]> inbound, Channel<byte[]> outbound, string id = "fake-mem")
        {
            _inbound = inbound;
            _outbound = outbound;
            Id = id;
        }

        public string Id { get; }
        public TransportState State => _state;
        public event Action<TransportState>? StateChanged;

        public Task OpenAsync(Endpoint endpoint, CancellationToken ct = default)
        {
            _state = TransportState.Connected(endpoint);
            StateChanged?.Invoke(_state);
            return Task.CompletedTask;
        }

        public async Task<int> ReadAsync(Memory<byte> buffer, CancellationToken ct = default)
        {
            if (Volatile.Read(ref _closed) != 0) return 0;

            if (_currentChunk is null || _currentOffset >= _currentChunk.Length)
            {
                if (!await _inbound.Reader.WaitToReadAsync(ct).ConfigureAwait(false))
                {
                    return 0;
                }
                if (!_inbound.Reader.TryRead(out _currentChunk))
                {
                    return 0;
                }
                _currentOffset = 0;
            }

            int avail = _currentChunk.Length - _currentOffset;
            int toCopy = Math.Min(avail, buffer.Length);
            _currentChunk.AsSpan(_currentOffset, toCopy).CopyTo(buffer.Span);
            _currentOffset += toCopy;
            if (_currentOffset >= _currentChunk.Length)
            {
                _currentChunk = null;
                _currentOffset = 0;
            }
            return toCopy;
        }

        public async Task WriteAsync(ReadOnlyMemory<byte> data, CancellationToken ct = default)
        {
            if (Volatile.Read(ref _closed) != 0) throw new IOException("Closed");
            await _outbound.Writer.WriteAsync(data.ToArray(), ct).ConfigureAwait(false);
        }

        public Task CloseAsync(CancellationToken ct = default)
        {
            if (Interlocked.Exchange(ref _closed, 1) == 0)
            {
                _inbound.Writer.TryComplete();
                _outbound.Writer.TryComplete();
                _state = TransportState.Disconnected;
                StateChanged?.Invoke(_state);
            }
            return Task.CompletedTask;
        }
    }

    private static (InMemoryTransport A, InMemoryTransport B) CreatePipePair()
    {
        var aToB = Channel.CreateUnbounded<byte[]>();
        var bToA = Channel.CreateUnbounded<byte[]>();
        return (new InMemoryTransport(bToA, aToB, "mem-a"), new InMemoryTransport(aToB, bToA, "mem-b"));
    }

    [Fact]
    public async Task MutualAuth_PingPong_And_ControlDispatch_Succeed()
    {
        byte[] secret = AuthHelper.GenerateSecret();
        var (tA, tB) = CreatePipePair();

        await using var sA = new ProtocolSession(
            tA, SessionRole.Initiator, "pc-1", "PC", secret, NullLogger.Instance,
            pingInterval: TimeSpan.FromMilliseconds(80),
            rttLogInterval: TimeSpan.FromSeconds(5));
        await using var sB = new ProtocolSession(
            tB, SessionRole.Responder, "phone-1", "Phone", secret, NullLogger.Instance,
            pingInterval: TimeSpan.FromMilliseconds(80),
            rttLogInterval: TimeSpan.FromSeconds(5));

        var authA = sA.StartAndAuthenticateAsync();
        var authB = sB.StartAndAuthenticateAsync();

        Assert.True(await authA);
        Assert.True(await authB);
        Assert.Equal(SessionStatus.Authenticated, sA.State.Status);
        Assert.Equal(SessionStatus.Authenticated, sB.State.Status);

        using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(3));
        while ((sA.RttStats.SampleCount60s < 1 || sB.RttStats.SampleCount60s < 1) && !cts.IsCancellationRequested)
        {
            await Task.Delay(30, cts.Token);
        }

        Assert.True(sA.RttStats.SampleCount60s >= 1);
        Assert.True(sB.RttStats.SampleCount60s >= 1);

        // Dispatch check on mouse channel (subscribe before sending)
        await using var enumerator = sA.IncomingFramesAsync(Channels.Mouse, cts.Token).GetAsyncEnumerator(cts.Token);
        var moveNextTask = enumerator.MoveNextAsync().AsTask();

        await sB.SendFrameAsync(new Frame(Channels.Mouse, payload: [1, 2, 3, 4, 5, 6, 7]), cts.Token);
        Assert.True(await moveNextTask);
        Assert.Equal(7, enumerator.Current.Payload.Length);
    }

    [Fact]
    public async Task GarbageBytes_ClosesSessionCleanly()
    {
        byte[] secret = AuthHelper.GenerateSecret();
        var (tA, tB) = CreatePipePair();

        await using var sA = new ProtocolSession(
            tA, SessionRole.Initiator, "pc-1", "PC", secret, NullLogger.Instance,
            handshakeTimeout: TimeSpan.FromSeconds(2));

        var authTask = sA.StartAndAuthenticateAsync();
        byte[] garbage = [0xFF, 0xFE, 0x00, 0x01, 0x7B, 0x21];
        await tB.WriteAsync(FrameCodec.Encode(new Frame(Channels.Control, payload: garbage)));

        Assert.False(await authTask);
        Assert.Equal(SessionStatus.Closed, sA.State.Status);
    }

    [Fact]
    public async Task OversizeFrame_ClosesSessionImmediately()
    {
        byte[] secret = AuthHelper.GenerateSecret();
        var (tA, tB) = CreatePipePair();

        await using var sA = new ProtocolSession(
            tA, SessionRole.Initiator, "pc-1", "PC", secret, NullLogger.Instance,
            handshakeTimeout: TimeSpan.FromSeconds(2));

        var authTask = sA.StartAndAuthenticateAsync();

        int oversizeLen = ProtocolConstants.MaxPayloadLength + 1;
        byte[] header = new byte[ProtocolConstants.HeaderSize];
        header[0] = (byte)(oversizeLen & 0xFF);
        header[1] = (byte)((oversizeLen >> 8) & 0xFF);
        header[2] = (byte)((oversizeLen >> 16) & 0xFF);
        header[3] = (byte)((oversizeLen >> 24) & 0xFF);
        await tB.WriteAsync(header);

        Assert.False(await authTask);
        Assert.Equal(SessionStatus.Closed, sA.State.Status);
    }

    [Fact]
    public async Task WrongSecret_FailsAuthAndClosesCleanly()
    {
        byte[] secretA = AuthHelper.GenerateSecret();
        byte[] secretB = AuthHelper.GenerateSecret();
        var (tA, tB) = CreatePipePair();

        await using var sA = new ProtocolSession(
            tA, SessionRole.Initiator, "pc-1", "PC", secretA, NullLogger.Instance,
            handshakeTimeout: TimeSpan.FromSeconds(2));
        await using var sB = new ProtocolSession(
            tB, SessionRole.Responder, "phone-1", "Phone", secretB, NullLogger.Instance,
            handshakeTimeout: TimeSpan.FromSeconds(2));

        var authA = sA.StartAndAuthenticateAsync();
        var authB = sB.StartAndAuthenticateAsync();

        Assert.False(await authA);
        Assert.False(await authB);
        Assert.Equal(SessionStatus.Closed, sA.State.Status);
        Assert.Equal(SessionStatus.Closed, sB.State.Status);
    }

    [Fact]
    public async Task DisconnectMidFrame_ClosesCleanly()
    {
        byte[] secret = AuthHelper.GenerateSecret();
        var (tA, tB) = CreatePipePair();

        await using var sA = new ProtocolSession(
            tA, SessionRole.Initiator, "pc-1", "PC", secret, NullLogger.Instance,
            handshakeTimeout: TimeSpan.FromSeconds(2));

        var authTask = sA.StartAndAuthenticateAsync();
        await tB.WriteAsync(new byte[] { 10, 0, 0, 0, 0, 0, 0 });
        await Task.Delay(50);
        await tB.CloseAsync();

        Assert.False(await authTask);
        Assert.Equal(SessionStatus.Closed, sA.State.Status);
    }

    [Fact]
    public async Task PeerAdmissionValidator_RejectsBeforeAuthOk_AndInitiatorReceivesBusyReason()
    {
        byte[] secret = AuthHelper.GenerateSecret();
        var (tA, tB) = CreatePipePair();

        await using var initiator = new ProtocolSession(
            tA, SessionRole.Initiator, "phone-2", "Pixel 8", secret, NullLogger.Instance,
            handshakeTimeout: TimeSpan.FromSeconds(2));
        await using var responder = new ProtocolSession(
            tB, SessionRole.Responder, "pc-1", "PC", secret, NullLogger.Instance,
            handshakeTimeout: TimeSpan.FromSeconds(2),
            peerAdmissionValidator: (peerId, _) =>
                peerId == "phone-2" ? ProtocolConstants.FormatBusyAuthFailReason("OnePlus 11") : null);

        var authA = initiator.StartAndAuthenticateAsync();
        var authB = responder.StartAndAuthenticateAsync();

        Assert.False(await authA);
        Assert.False(await authB);
        Assert.Equal("busy:OnePlus 11", responder.LocalAuthRejectReason);
        Assert.Equal("busy:OnePlus 11", initiator.PeerAuthFailReason);
        Assert.Equal(SessionStatus.Closed, initiator.State.Status);
        Assert.Equal(SessionStatus.Closed, responder.State.Status);
    }
}
