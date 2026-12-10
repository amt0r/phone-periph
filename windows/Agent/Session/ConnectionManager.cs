using Microsoft.Extensions.Logging;
using PhonePeriph.Agent.Config;
using PhonePeriph.Agent.Features;
using PhonePeriph.Agent.Transport;
using PhonePeriph.Protocol;

namespace PhonePeriph.Agent.Session;

public enum ConnectionState
{
    Idle,
    Connecting,
    Authenticating,
    Connected,
    Reconnecting
}

public sealed record ConnectionStatus(
    ConnectionState State,
    string? PhoneHost = null,
    string? PeerName = null,
    string? Detail = null,
    RttStats? RttStats = null);

/// <summary>
/// Manages the outbound connection state machine (Idle -> Connecting -> Authenticating -> Connected -> Reconnecting)
/// dialing phoneHost from config.json with 1s -> 5s backoff.
/// </summary>
public sealed class ConnectionManager
{
    private readonly AgentConfigStore _configStore;
    private readonly IFeatureRegistry _featureRegistry;
    private readonly Func<ITransport> _transportFactory;
    private readonly ILoggerFactory _loggerFactory;
    private readonly ILogger<ConnectionManager> _logger;

    private readonly object _gate = new();
    private ConnectionStatus _status = new(ConnectionState.Idle);
    private CancellationTokenSource? _loopCts;
    private Task? _loopTask;

    public ConnectionManager(
        AgentConfigStore configStore,
        IFeatureRegistry featureRegistry,
        Func<ITransport> transportFactory,
        ILoggerFactory loggerFactory)
    {
        _configStore = configStore;
        _featureRegistry = featureRegistry;
        _transportFactory = transportFactory;
        _loggerFactory = loggerFactory;
        _logger = loggerFactory.CreateLogger<ConnectionManager>();
    }

    public ConnectionStatus Status
    {
        get { lock (_gate) return _status; }
        private set
        {
            lock (_gate) _status = value;
            StatusChanged?.Invoke(value);
        }
    }

    public event Action<ConnectionStatus>? StatusChanged;

    public void Start()
    {
        lock (_gate)
        {
            if (_loopTask is not null) return;
            _loopCts = new CancellationTokenSource();
            _loopTask = Task.Run(() => RunLoopAsync(_loopCts.Token));
        }
    }

    public async Task StopAsync(CancellationToken ct = default)
    {
        CancellationTokenSource? cts;
        Task? task;
        lock (_gate)
        {
            cts = _loopCts;
            task = _loopTask;
            _loopCts = null;
            _loopTask = null;
        }

        if (cts is not null)
        {
            cts.Cancel();
            if (task is not null)
            {
                try { await task.WaitAsync(ct).ConfigureAwait(false); } catch { /* ignore */ }
            }
            cts.Dispose();
        }
        SetStatus(ConnectionState.Idle, detail: "Stopped");
    }

    private async Task RunLoopAsync(CancellationToken ct)
    {
        TimeSpan backoff = TimeSpan.FromSeconds(1);
        TimeSpan maxBackoff = TimeSpan.FromSeconds(5);
        bool loggedMissingHost = false;

        while (!ct.IsCancellationRequested)
        {
            AgentConfigModel config;
            try
            {
                config = await _configStore.LoadOrCreateAsync(ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException) { break; }
            catch (Exception ex)
            {
                _logger.LogError(ex, "Failed loading config.json");
                await DelaySafeAsync(TimeSpan.FromSeconds(2), ct).ConfigureAwait(false);
                continue;
            }

            string phoneHost = config.PhoneHost.Trim();
            if (string.IsNullOrEmpty(phoneHost))
            {
                if (!loggedMissingHost)
                {
                    _logger.LogInformation("ConnectionManager Idle: phoneHost is empty in config.json");
                    loggedMissingHost = true;
                }
                SetStatus(ConnectionState.Idle, detail: "No phoneHost configured");
                await DelaySafeAsync(TimeSpan.FromSeconds(2), ct).ConfigureAwait(false);
                continue;
            }
            loggedMissingHost = false;

            byte[] secretBytes;
            try
            {
                secretBytes = AuthHelper.DecodeSecretBase64(config.Secret.Trim());
            }
            catch (Exception ex)
            {
                _logger.LogError("Invalid secret in config.json: {Message}", ex.Message);
                SetStatus(ConnectionState.Idle, phoneHost, detail: "Invalid secret");
                await DelaySafeAsync(TimeSpan.FromSeconds(5), ct).ConfigureAwait(false);
                continue;
            }

            ITransport transport = _transportFactory();
            ProtocolSession? session = null;

            try
            {
                var endpoint = new Endpoint(phoneHost, TcpTransport.DefaultPort, transport.Id);
                SetStatus(ConnectionState.Connecting, phoneHost, detail: $"Dialing {phoneHost}:{TcpTransport.DefaultPort}");
                _logger.LogInformation("Connecting to {Host}:{Port}...", endpoint.Host, endpoint.Port);

                await transport.OpenAsync(endpoint, ct).ConfigureAwait(false);

                SetStatus(ConnectionState.Authenticating, phoneHost, detail: "Mutual auth handshake");
                session = new ProtocolSession(
                    transport: transport,
                    role: SessionRole.Initiator,
                    localDeviceId: config.DeviceId,
                    localDeviceName: config.DeviceName,
                    secretBytes: secretBytes,
                    logger: _loggerFactory.CreateLogger<ProtocolSession>());

                session.RttStatsChanged += stats =>
                {
                    if (Status.State == ConnectionState.Connected)
                    {
                        SetStatus(ConnectionState.Connected, phoneHost, Status.PeerName, Status.Detail, stats);
                    }
                };

                bool authed = await session.StartAndAuthenticateAsync(ct).ConfigureAwait(false);
                if (!authed)
                {
                    throw new ProtocolException($"Auth failed ({session.State.Reason ?? "unknown"})");
                }

                backoff = TimeSpan.FromSeconds(1);
                string peerName = session.State.PeerName ?? "Phone";
                SetStatus(ConnectionState.Connected, phoneHost, peerName, $"Connected to {peerName}");

                await _featureRegistry.StartAllAsync(session, ct).ConfigureAwait(false);
                await session.Completion.WaitAsync(ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                break;
            }
            catch (Exception ex)
            {
                _logger.LogWarning("Connection cycle ended: {Message}", ex.Message);
            }
            finally
            {
                try { await _featureRegistry.StopAllAsync(CancellationToken.None).ConfigureAwait(false); } catch { /* ignore */ }
                if (session is not null)
                {
                    await session.DisposeAsync().ConfigureAwait(false);
                }
                else
                {
                    try { await transport.CloseAsync(CancellationToken.None).ConfigureAwait(false); } catch { /* ignore */ }
                }
            }

            if (ct.IsCancellationRequested) break;

            SetStatus(ConnectionState.Reconnecting, phoneHost, detail: $"Retry in {backoff.TotalSeconds:0.#}s");
            _logger.LogInformation("Reconnecting to {Host} in {Seconds:0.#}s...", phoneHost, backoff.TotalSeconds);
            await DelaySafeAsync(backoff, ct).ConfigureAwait(false);
            backoff = TimeSpan.FromSeconds(Math.Min(maxBackoff.TotalSeconds, backoff.TotalSeconds * 2));
        }
    }

    private void SetStatus(
        ConnectionState state,
        string? phoneHost = null,
        string? peerName = null,
        string? detail = null,
        RttStats? rttStats = null)
    {
        Status = new ConnectionStatus(state, phoneHost, peerName, detail, rttStats);
    }

    private static async Task DelaySafeAsync(TimeSpan delay, CancellationToken ct)
    {
        try { await Task.Delay(delay, ct).ConfigureAwait(false); }
        catch (OperationCanceledException) { /* ignore */ }
    }
}
