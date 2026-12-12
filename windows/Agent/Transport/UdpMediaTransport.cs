using System.Net;
using System.Net.Sockets;
using Microsoft.Extensions.Logging;
using PhonePeriph.Protocol;

namespace PhonePeriph.Agent.Transport;

/// <summary>
/// Encrypted UDP media/HID transport using AES-256-GCM (<see cref="UdpPacketCodec"/>)
/// and a 64-bit sliding <see cref="ReplayWindow"/>.
/// </summary>
public sealed class UdpMediaTransport : IAsyncDisposable
{
    private const int SioUdpConnReset = -1744830452;

    private readonly byte[] _sendKey;
    private readonly byte[] _recvKey;
    private readonly byte[] _sessionTag;
    private readonly Func<Frame, Task> _onFrameReceived;
    private readonly ILogger _logger;
    private readonly ReplayWindow _replayWindow = new();
    private readonly UdpClient _udp;
    private readonly CancellationTokenSource _cts = new();
    private readonly object _remoteGate = new();

    private IPEndPoint? _remoteEndpoint;
    private Task? _rxTask;
    private long _nextSeq;
    private int _disposed;
    private volatile bool _isReady;

    private long _txPackets;
    private long _rxPackets;
    private long _droppedPackets;

    public int LocalPort { get; }
    public bool IsReady => _isReady;
    public long TxPackets => Interlocked.Read(ref _txPackets);
    public long RxPackets => Interlocked.Read(ref _rxPackets);
    public long DroppedPackets => Interlocked.Read(ref _droppedPackets);

    public UdpMediaTransport(
        byte[] sendKey,
        byte[] recvKey,
        byte[] sessionTag,
        int preferredPort,
        Func<Frame, Task> onFrameReceived,
        ILogger logger)
    {
        _sendKey = sendKey;
        _recvKey = recvKey;
        _sessionTag = sessionTag;
        _onFrameReceived = onFrameReceived;
        _logger = logger;

        _udp = BindSocket(preferredPort);
        ConfigureSocket(_udp.Client);
        LocalPort = ((IPEndPoint)_udp.Client.LocalEndPoint!).Port;
    }

    public void Start()
    {
        _rxTask ??= Task.Run(() => ReceiveLoopAsync(_cts.Token), CancellationToken.None);
    }

    public void SetRemoteEndpoint(string host, int port)
    {
        if (string.IsNullOrWhiteSpace(host) || port is < 1 or > 65535) return;
        if (!IPAddress.TryParse(host, out var addr))
        {
            try
            {
                addr = Dns.GetHostAddresses(host).FirstOrDefault(a => a.AddressFamily == AddressFamily.InterNetwork);
            }
            catch
            {
                addr = null;
            }
        }
        if (addr is null) return;

        var ep = new IPEndPoint(addr, port);
        lock (_remoteGate)
        {
            _remoteEndpoint = ep;
        }
        _logger.LogInformation("UDP media remote endpoint set to {Host}:{Port} (localPort={LocalPort})", ep.Address, ep.Port, LocalPort);
        _ = Task.Run(() => SendProbeBurstAsync(ep, _cts.Token), CancellationToken.None);
    }

    public async Task<bool> SendEncodedFrameAsync(byte[] encodedFrame, CancellationToken ct = default)
    {
        if (Volatile.Read(ref _disposed) != 0) return false;
        IPEndPoint? target;
        lock (_remoteGate) target = _remoteEndpoint;
        if (target is null) return false;

        ulong seq = (ulong)Interlocked.Increment(ref _nextSeq);
        byte[] datagram = UdpPacketCodec.Encrypt(_sendKey, _sessionTag, seq, encodedFrame);
        try
        {
            await _udp.SendAsync(datagram, target, ct).ConfigureAwait(false);
            Interlocked.Increment(ref _txPackets);
            return true;
        }
        catch (OperationCanceledException)
        {
            return false;
        }
        catch (Exception ex)
        {
            _logger.LogDebug("UDP send error: {Message}", ex.Message);
            return false;
        }
    }

    private async Task SendProbeBurstAsync(IPEndPoint target, CancellationToken ct)
    {
        var probeFrame = new Frame(
            channel: Channels.Control,
            kind: FrameKinds.UdpProbe,
            flags: 0,
            timestampUs: 0,
            payload: Array.Empty<byte>());
        byte[] encoded = FrameCodec.Encode(probeFrame);

        for (int i = 0; i < 3 && !ct.IsCancellationRequested && !_isReady; i++)
        {
            await SendEncodedFrameAsync(encoded, ct).ConfigureAwait(false);
            try
            {
                await Task.Delay(100, ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                break;
            }
        }
    }

    private async Task ReceiveLoopAsync(CancellationToken ct)
    {
        try
        {
            while (!ct.IsCancellationRequested)
            {
                UdpReceiveResult result = await _udp.ReceiveAsync(ct).ConfigureAwait(false);
                byte[] buffer = result.Buffer;

                DecryptedUdpPacket decrypted;
                try
                {
                    decrypted = UdpPacketCodec.Decrypt(_recvKey, _sessionTag, buffer);
                }
                catch
                {
                    Interlocked.Increment(ref _droppedPackets);
                    continue;
                }

                if (!_replayWindow.CheckAndAccept(decrypted.Seq))
                {
                    Interlocked.Increment(ref _droppedPackets);
                    continue;
                }

                Frame? frame = DecodeSingleFrame(decrypted.Plaintext);
                if (frame is null)
                {
                    Interlocked.Increment(ref _droppedPackets);
                    continue;
                }

                Interlocked.Increment(ref _rxPackets);

                if (frame.Channel == Channels.Control && frame.Kind == FrameKinds.UdpProbe)
                {
                    lock (_remoteGate)
                    {
                        _remoteEndpoint = result.RemoteEndPoint;
                    }
                    bool firstReady = !_isReady;
                    _isReady = true;
                    if (firstReady)
                    {
                        _logger.LogInformation("UDP media path READY (probe rx from {Endpoint})", result.RemoteEndPoint);
                    }
                    byte[] ackEncoded = FrameCodec.Encode(new Frame(Channels.Control, FrameKinds.UdpProbeAck));
                    await SendEncodedFrameAsync(ackEncoded, ct).ConfigureAwait(false);
                    continue;
                }

                if (frame.Channel == Channels.Control && frame.Kind == FrameKinds.UdpProbeAck)
                {
                    lock (_remoteGate)
                    {
                        _remoteEndpoint = result.RemoteEndPoint;
                    }
                    bool firstReady = !_isReady;
                    _isReady = true;
                    if (firstReady)
                    {
                        _logger.LogInformation("UDP media path READY (probe ack from {Endpoint})", result.RemoteEndPoint);
                    }
                    continue;
                }

                await _onFrameReceived(frame).ConfigureAwait(false);
            }
        }
        catch (OperationCanceledException)
        {
            // Normal shutdown.
        }
        catch (ObjectDisposedException)
        {
            // Closed.
        }
        catch (Exception ex)
        {
            if (!ct.IsCancellationRequested)
            {
                _logger.LogWarning("UDP receive loop ended: {Message}", ex.Message);
            }
        }
    }

    private static Frame? DecodeSingleFrame(byte[] plaintext)
    {
        if (plaintext.Length < ProtocolConstants.HeaderSize) return null;
        try
        {
            var hdr = FrameCodec.DecodeHeader(plaintext);
            if (ProtocolConstants.HeaderSize + hdr.PayloadLength != plaintext.Length)
            {
                return null;
            }
            byte[] payload = hdr.PayloadLength == 0
                ? Array.Empty<byte>()
                : plaintext.AsSpan(ProtocolConstants.HeaderSize, hdr.PayloadLength).ToArray();
            return new Frame(hdr.Channel, hdr.Kind, hdr.Flags, hdr.TimestampUs, payload);
        }
        catch
        {
            return null;
        }
    }

    private static UdpClient BindSocket(int preferredPort)
    {
        if (preferredPort > 0)
        {
            try
            {
                return new UdpClient(new IPEndPoint(IPAddress.Any, preferredPort));
            }
            catch (SocketException)
            {
                // Port busy; fall back to ephemeral port.
            }
        }
        return new UdpClient(new IPEndPoint(IPAddress.Any, 0));
    }

    private static void ConfigureSocket(Socket sock)
    {
        try { sock.SendBufferSize = 32 * 1024; } catch { /* ignore */ }
        try { sock.ReceiveBufferSize = 32 * 1024; } catch { /* ignore */ }
        try { sock.IOControl((IOControlCode)SioUdpConnReset, new byte[] { 0, 0, 0, 0 }, null); } catch { /* ignore */ }
    }

    public async ValueTask DisposeAsync()
    {
        if (Interlocked.Exchange(ref _disposed, 1) != 0) return;
        _isReady = false;
        _cts.Cancel();
        try { _udp.Close(); } catch { /* ignore */ }
        try { _udp.Dispose(); } catch { /* ignore */ }
        if (_rxTask is not null)
        {
            try { await _rxTask.WaitAsync(TimeSpan.FromSeconds(1)).ConfigureAwait(false); } catch { /* ignore */ }
        }
        _cts.Dispose();
    }
}
