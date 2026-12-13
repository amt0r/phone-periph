using System.Runtime.CompilerServices;
using Microsoft.Extensions.Logging;
using PhonePeriph.Protocol;

namespace PhonePeriph.Agent.Session;

public enum SessionStatus
{
    Idle,
    Handshaking,
    Authenticated,
    Closed
}

public sealed record SessionState(
    SessionStatus Status,
    string? PeerDeviceId = null,
    string? PeerName = null,
    string? Reason = null)
{
    public static SessionState Idle { get; } = new(SessionStatus.Idle);
    public static SessionState Handshaking { get; } = new(SessionStatus.Handshaking);
    public static SessionState Authenticated(string peerDeviceId, string peerName) =>
        new(SessionStatus.Authenticated, peerDeviceId, peerName);
    public static SessionState Closed(string reason) => new(SessionStatus.Closed, Reason: reason);
}

/// <summary>
/// Authenticated multiplexed protocol session passed to <see cref="Features.IFeature.StartAsync"/>.
/// Features interact with channels solely through this interface and never touch transports directly.
/// </summary>
public interface ISession
{
    private static readonly IReadOnlySet<string> EmptyCaps = new HashSet<string>(StringComparer.Ordinal);

    string SessionId { get; }
    SessionState State { get; }
    RttStats RttStats { get; }
    IReadOnlySet<string> PeerCaps => EmptyCaps;
    bool IsUdpActive => false;
    bool PreferUdpMedia { get => true; set { } }
    string? TlsProtocol => null;
    event Action<SessionState>? StateChanged;
    event Action<RttStats>? RttStatsChanged;

    Task SendFrameAsync(Frame frame, CancellationToken ct = default);
    IAsyncEnumerable<Frame> IncomingFramesAsync(byte channel, CancellationToken ct = default);
    Task CloseAsync(string reason = "closed", CancellationToken ct = default);
}

/// <summary>
/// Stage 2B local stub session used to exercise feature lifecycles without networking.
/// </summary>
public sealed class LocalStubSession : ISession
{
    private readonly ILogger<LocalStubSession> _logger;

    public LocalStubSession(ILogger<LocalStubSession> logger, string sessionId = "local-stub")
    {
        _logger = logger;
        SessionId = sessionId;
        State = SessionState.Authenticated("stub-phone", "NoNetworkStub");
    }

    public string SessionId { get; }
    public SessionState State { get; }
    public RttStats RttStats { get; } = new();
    public event Action<SessionState>? StateChanged { add { } remove { } }
    public event Action<RttStats>? RttStatsChanged { add { } remove { } }

    public Task SendFrameAsync(Frame frame, CancellationToken ct = default)
    {
        _logger.LogDebug("StubSession drop outbound frame channel={Channel} len={Length}", frame.Channel, frame.Payload.Length);
        return Task.CompletedTask;
    }

    public async IAsyncEnumerable<Frame> IncomingFramesAsync(
        byte channel,
        [EnumeratorCancellation] CancellationToken ct = default)
    {
        await Task.CompletedTask;
        yield break;
    }

    public Task CloseAsync(string reason = "closed", CancellationToken ct = default) => Task.CompletedTask;
}
