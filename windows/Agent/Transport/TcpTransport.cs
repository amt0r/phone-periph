using System.Net.Sockets;

namespace PhonePeriph.Agent.Transport;

/// <summary>
/// TCP byte-stream <see cref="ITransport"/> wrapping <see cref="TcpClient"/>.
/// Configures TCP_NODELAY, SO_KEEPALIVE, and write timeouts.
/// </summary>
public sealed class TcpTransport : ITransport, IDisposable
{
    public const string TransportId = "tcp";
    public const int DefaultPort = 47800;
    public const int ConnectTimeoutMs = 5000;
    public const int WriteTimeoutMs = 5000;

    private readonly object _gate = new();
    private TcpClient? _client;
    private NetworkStream? _stream;
    private TransportState _state = TransportState.Disconnected;

    public string Id => TransportId;

    public string? RemoteIp
    {
        get
        {
            lock (_gate)
            {
                return (_client?.Client.RemoteEndPoint as System.Net.IPEndPoint)?.Address.MapToIPv4IfMapped().ToString();
            }
        }
    }

    public string? LocalIp
    {
        get
        {
            lock (_gate)
            {
                return (_client?.Client.LocalEndPoint as System.Net.IPEndPoint)?.Address.MapToIPv4IfMapped().ToString();
            }
        }
    }

    public TransportState State
    {
        get { lock (_gate) return _state; }
        private set
        {
            lock (_gate) _state = value;
            StateChanged?.Invoke(value);
        }
    }

    public event Action<TransportState>? StateChanged;

    public async Task OpenAsync(Endpoint endpoint, CancellationToken ct = default)
    {
        ArgumentNullException.ThrowIfNull(endpoint);
        lock (_gate)
        {
            if (_client is not null)
            {
                throw new InvalidOperationException("TcpTransport is already open.");
            }
        }

        State = TransportState.Connecting;
        var client = new TcpClient
        {
            NoDelay = true,
            SendTimeout = WriteTimeoutMs,
            SendBufferSize = 32 * 1024,
            ReceiveBufferSize = 32 * 1024
        };
        client.Client.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.KeepAlive, true);

        using var connectCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        connectCts.CancelAfter(ConnectTimeoutMs);

        try
        {
            await client.ConnectAsync(endpoint.Host, endpoint.Port, connectCts.Token).ConfigureAwait(false);
            var stream = client.GetStream();

            lock (_gate)
            {
                _client = client;
                _stream = stream;
            }
            State = TransportState.Connected(endpoint);
        }
        catch (Exception ex)
        {
            client.Dispose();
            State = TransportState.Error(ex.Message);
            throw;
        }
    }

    public async Task<int> ReadAsync(Memory<byte> buffer, CancellationToken ct = default)
    {
        var stream = GetStreamOrThrow();
        return await stream.ReadAsync(buffer, ct).ConfigureAwait(false);
    }

    public async Task WriteAsync(ReadOnlyMemory<byte> data, CancellationToken ct = default)
    {
        var stream = GetStreamOrThrow();
        using var writeCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        writeCts.CancelAfter(WriteTimeoutMs);
        try
        {
            await stream.WriteAsync(data, writeCts.Token).ConfigureAwait(false);
            await stream.FlushAsync(writeCts.Token).ConfigureAwait(false);
        }
        catch
        {
            await CloseAsync(CancellationToken.None).ConfigureAwait(false);
            throw;
        }
    }

    public Task CloseAsync(CancellationToken ct = default)
    {
        TcpClient? toDispose;
        NetworkStream? streamToDispose;
        lock (_gate)
        {
            toDispose = _client;
            streamToDispose = _stream;
            _client = null;
            _stream = null;
        }

        if (streamToDispose is not null)
        {
            try { streamToDispose.Dispose(); } catch { /* ignore */ }
        }
        if (toDispose is not null)
        {
            try { toDispose.Dispose(); } catch { /* ignore */ }
        }

        if (State.Status != TransportStatus.Disconnected)
        {
            State = TransportState.Disconnected;
        }

        return Task.CompletedTask;
    }

    public void Dispose()
    {
        CloseAsync(CancellationToken.None).GetAwaiter().GetResult();
    }

    private NetworkStream GetStreamOrThrow()
    {
        lock (_gate)
        {
            return _stream ?? throw new IOException("TcpTransport is not open.");
        }
    }
}

internal static class IpAddressExtensions
{
    public static System.Net.IPAddress MapToIPv4IfMapped(this System.Net.IPAddress addr) =>
        addr.IsIPv4MappedToIPv6 ? addr.MapToIPv4() : addr;
}
