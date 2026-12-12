using System.Net;
using System.Net.Security;
using System.Net.Sockets;
using System.Security.Authentication;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using PhonePeriph.Agent.Security;
using PhonePeriph.Protocol;

namespace PhonePeriph.Agent.Transport;

/// <summary>
/// TLS-encrypted TCP <see cref="ITransport"/> over <see cref="SslStream"/> (TLS 1.2 / 1.3),
/// supporting server acceptance (reverse Phone -> PC) and pinned-fingerprint client connections.
/// </summary>
public sealed class TlsTcpTransport : ITransport, IDisposable
{
    public const string TransportIdValue = "tls";
    public const int ConnectTimeoutMs = 5000;
    public const int WriteTimeoutMs = 5000;

    private readonly string? _expectedFingerprintHex;
    private readonly object _gate = new();
    private TcpClient? _client;
    private SslStream? _sslStream;
    private TransportState _state = TransportState.Disconnected;
    private string? _remoteIp;
    private string? _localIp;
    private string? _tlsProtocol;

    public TlsTcpTransport(string? expectedFingerprintHex = null)
    {
        _expectedFingerprintHex = string.IsNullOrWhiteSpace(expectedFingerprintHex)
            ? null
            : PairingPayload.NormalizeFingerprint(expectedFingerprintHex);
    }

    public string Id => TransportIdValue;
    public string? RemoteIp { get { lock (_gate) return _remoteIp; } }
    public string? LocalIp { get { lock (_gate) return _localIp; } }
    public string? TlsProtocol { get { lock (_gate) return _tlsProtocol; } }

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

    public async Task AcceptServerAsync(
        TcpClient acceptedClient,
        X509Certificate2 serverCertificate,
        CancellationToken ct = default)
    {
        ArgumentNullException.ThrowIfNull(acceptedClient);
        ArgumentNullException.ThrowIfNull(serverCertificate);

        lock (_gate)
        {
            if (_client is not null)
            {
                throw new InvalidOperationException("TlsTcpTransport is already open.");
            }
        }

        State = TransportState.Connecting;
        ConfigureTcpClient(acceptedClient);

        var remoteEp = acceptedClient.Client.RemoteEndPoint as IPEndPoint;
        var localEp = acceptedClient.Client.LocalEndPoint as IPEndPoint;
        string remoteIp = remoteEp?.Address.MapToIPv4IfMapped().ToString() ?? "unknown";
        string localIp = localEp?.Address.MapToIPv4IfMapped().ToString() ?? "unknown";
        int remotePort = remoteEp?.Port ?? 0;

        var ssl = new SslStream(acceptedClient.GetStream(), leaveInnerStreamOpen: false);
        using var authCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        authCts.CancelAfter(ConnectTimeoutMs);

        try
        {
            await ssl.AuthenticateAsServerAsync(new SslServerAuthenticationOptions
            {
                ServerCertificate = serverCertificate,
                ClientCertificateRequired = false,
                EnabledSslProtocols = SslProtocols.Tls13 | SslProtocols.Tls12,
                CertificateRevocationCheckMode = X509RevocationMode.NoCheck
            }, authCts.Token).ConfigureAwait(false);

            var endpoint = new Endpoint(remoteIp, remotePort, TransportIdValue);
            lock (_gate)
            {
                _client = acceptedClient;
                _sslStream = ssl;
                _remoteIp = remoteIp;
                _localIp = localIp;
                _tlsProtocol = ssl.SslProtocol.ToString();
            }
            State = TransportState.Connected(endpoint);
        }
        catch (Exception ex)
        {
            try { ssl.Dispose(); } catch { /* ignore */ }
            try { acceptedClient.Dispose(); } catch { /* ignore */ }
            State = TransportState.Error(ex.Message);
            throw;
        }
    }

    public Task OpenAsync(Endpoint endpoint, CancellationToken ct = default)
    {
        if (string.IsNullOrWhiteSpace(_expectedFingerprintHex))
        {
            throw new InvalidOperationException("TlsTcpTransport client OpenAsync requires a pinned SHA-256 fingerprint.");
        }
        return OpenClientPinnedAsync(endpoint, _expectedFingerprintHex, ct);
    }

    public async Task OpenClientPinnedAsync(
        Endpoint endpoint,
        string expectedFingerprintHex,
        CancellationToken ct = default)
    {
        ArgumentNullException.ThrowIfNull(endpoint);
        string normalizedExpected = PairingPayload.NormalizeFingerprint(expectedFingerprintHex);
        byte[] expectedBytes = Convert.FromHexString(normalizedExpected);

        lock (_gate)
        {
            if (_client is not null)
            {
                throw new InvalidOperationException("TlsTcpTransport is already open.");
            }
        }

        State = TransportState.Connecting;
        var client = new TcpClient();
        ConfigureTcpClient(client);

        using var connectCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        connectCts.CancelAfter(ConnectTimeoutMs);

        SslStream? ssl = null;
        try
        {
            await client.ConnectAsync(endpoint.Host, endpoint.Port, connectCts.Token).ConfigureAwait(false);

            ssl = new SslStream(
                client.GetStream(),
                leaveInnerStreamOpen: false,
                userCertificateValidationCallback: (_, certificate, _, _) =>
                {
                    if (certificate is null) return false;
                    byte[] actualHash = SHA256.HashData(certificate.GetRawCertData());
                    return CryptographicOperations.FixedTimeEquals(expectedBytes, actualHash);
                });

            await ssl.AuthenticateAsClientAsync(new SslClientAuthenticationOptions
            {
                TargetHost = "phoneperiph-pc.local",
                EnabledSslProtocols = SslProtocols.Tls13 | SslProtocols.Tls12,
                CertificateRevocationCheckMode = X509RevocationMode.NoCheck
            }, connectCts.Token).ConfigureAwait(false);

            var remoteEp = client.Client.RemoteEndPoint as IPEndPoint;
            var localEp = client.Client.LocalEndPoint as IPEndPoint;

            lock (_gate)
            {
                _client = client;
                _sslStream = ssl;
                _remoteIp = remoteEp?.Address.MapToIPv4IfMapped().ToString() ?? endpoint.Host;
                _localIp = localEp?.Address.MapToIPv4IfMapped().ToString();
                _tlsProtocol = ssl.SslProtocol.ToString();
            }
            State = TransportState.Connected(endpoint);
        }
        catch (Exception ex)
        {
            if (ssl is not null) try { ssl.Dispose(); } catch { /* ignore */ }
            try { client.Dispose(); } catch { /* ignore */ }
            State = TransportState.Error(ex.Message);
            throw;
        }
    }

    public async Task<int> ReadAsync(Memory<byte> buffer, CancellationToken ct = default)
    {
        var ssl = GetStreamOrThrow();
        return await ssl.ReadAsync(buffer, ct).ConfigureAwait(false);
    }

    public async Task WriteAsync(ReadOnlyMemory<byte> data, CancellationToken ct = default)
    {
        var ssl = GetStreamOrThrow();
        using var writeCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        writeCts.CancelAfter(WriteTimeoutMs);
        try
        {
            await ssl.WriteAsync(data, writeCts.Token).ConfigureAwait(false);
            await ssl.FlushAsync(writeCts.Token).ConfigureAwait(false);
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
        SslStream? sslToDispose;
        lock (_gate)
        {
            toDispose = _client;
            sslToDispose = _sslStream;
            _client = null;
            _sslStream = null;
        }

        if (sslToDispose is not null)
        {
            try { sslToDispose.Dispose(); } catch { /* ignore */ }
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

    private SslStream GetStreamOrThrow()
    {
        lock (_gate)
        {
            return _sslStream ?? throw new IOException("TlsTcpTransport is not open.");
        }
    }

    private static void ConfigureTcpClient(TcpClient client)
    {
        client.NoDelay = true;
        client.SendTimeout = WriteTimeoutMs;
        client.SendBufferSize = 32 * 1024;
        client.ReceiveBufferSize = 32 * 1024;
        try
        {
            client.Client.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.KeepAlive, true);
        }
        catch
        {
            // Ignore on platforms/sockets that reject KeepAlive.
        }
    }
}
