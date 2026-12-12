namespace PhonePeriph.Agent.Transport;

public enum TransportStatus
{
    Disconnected,
    Connecting,
    Connected,
    Error
}

public sealed record TransportState(
    TransportStatus Status,
    Endpoint? Endpoint = null,
    string? Reason = null)
{
    public static TransportState Disconnected { get; } = new(TransportStatus.Disconnected);
    public static TransportState Connecting { get; } = new(TransportStatus.Connecting);
    public static TransportState Connected(Endpoint endpoint) => new(TransportStatus.Connected, endpoint);
    public static TransportState Error(string reason) => new(TransportStatus.Error, Reason: reason);
}

public sealed record Endpoint(
    string Host,
    int Port,
    string TransportId,
    string? ResolverId = null,
    int Priority = int.MaxValue,
    string? DeviceId = null);

/// <summary>
/// Byte-stream transport abstraction (USB tethering, LAN TCP, etc.).
/// Implementations must remain independent of protocol framing and features.
/// </summary>
public interface ITransport
{
    string Id { get; }
    TransportState State { get; }
    string? RemoteIp => null;
    string? LocalIp => null;
    string? TlsProtocol => null;
    event Action<TransportState>? StateChanged;

    Task OpenAsync(Endpoint endpoint, CancellationToken ct = default);
    Task<int> ReadAsync(Memory<byte> buffer, CancellationToken ct = default);
    Task WriteAsync(ReadOnlyMemory<byte> data, CancellationToken ct = default);
    Task CloseAsync(CancellationToken ct = default);
}

/// <summary>
/// Discovers or resolves candidate peer endpoints for a given transport type.
/// </summary>
public interface IEndpointResolver
{
    string Id { get; }
    int Priority { get; }
    TimeSpan StartDelay { get; }
    Task<IReadOnlyList<Endpoint>> ResolveAsync(string? preferredHost, CancellationToken ct = default);
}
