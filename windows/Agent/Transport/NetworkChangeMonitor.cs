using System.Net.NetworkInformation;
using Microsoft.Extensions.Logging;

namespace PhonePeriph.Agent.Transport;

/// <summary>
/// Monitors OS network interface/address changes and emits debounced notifications.
/// </summary>
public interface INetworkChangeMonitor : IDisposable
{
    event Action? NetworkChanged;
}

/// <summary>
/// Subscribes to <see cref="NetworkChange.NetworkAddressChanged"/> and
/// <see cref="NetworkChange.NetworkAvailabilityChanged"/> with a 300 ms debounce window.
/// </summary>
public sealed class SystemNetworkChangeMonitor : INetworkChangeMonitor
{
    private const int DebounceMs = 300;

    private readonly ILogger<SystemNetworkChangeMonitor> _logger;
    private readonly object _gate = new();
    private CancellationTokenSource? _debounceCts;
    private bool _disposed;

    public SystemNetworkChangeMonitor(ILogger<SystemNetworkChangeMonitor> logger)
    {
        _logger = logger;
        NetworkChange.NetworkAddressChanged += OnNetworkEvent;
        NetworkChange.NetworkAvailabilityChanged += OnAvailabilityEvent;
    }

    public event Action? NetworkChanged;

    private void OnNetworkEvent(object? sender, EventArgs e)
    {
        ScheduleNotify("NetworkAddressChanged");
    }

    private void OnAvailabilityEvent(object? sender, NetworkAvailabilityEventArgs e)
    {
        ScheduleNotify($"NetworkAvailabilityChanged(available={e.IsAvailable})");
    }

    private void ScheduleNotify(string reason)
    {
        CancellationTokenSource nextCts;
        lock (_gate)
        {
            if (_disposed) return;
            _debounceCts?.Cancel();
            _debounceCts?.Dispose();
            nextCts = new CancellationTokenSource();
            _debounceCts = nextCts;
        }

        _ = Task.Run(async () =>
        {
            try
            {
                await Task.Delay(DebounceMs, nextCts.Token).ConfigureAwait(false);
                _logger.LogInformation("OS NetworkChange detected ({Reason})", reason);
                NetworkChanged?.Invoke();
            }
            catch (OperationCanceledException)
            {
                // Coalesced by newer event or disposed.
            }
        });
    }

    public void Dispose()
    {
        lock (_gate)
        {
            if (_disposed) return;
            _disposed = true;
            _debounceCts?.Cancel();
            _debounceCts?.Dispose();
            _debounceCts = null;
        }

        NetworkChange.NetworkAddressChanged -= OnNetworkEvent;
        NetworkChange.NetworkAvailabilityChanged -= OnAvailabilityEvent;
    }
}
