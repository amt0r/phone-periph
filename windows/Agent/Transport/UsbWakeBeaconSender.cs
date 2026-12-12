using System.Net;
using System.Net.Sockets;
using Microsoft.Extensions.Logging;
using PhonePeriph.Agent.Config;
using PhonePeriph.Protocol;

namespace PhonePeriph.Agent.Transport;

/// <summary>
/// Sends HMAC-SHA256 authenticated UDP wake beacons (<see cref="UsbWakePacket"/>) to the phone's
/// USB tethering gateway (`:47803`) whenever a USB RNDIS adapter is up and the active session is not yet on USB,
/// so the phone immediately connects/migrates to the PC's USB TLS endpoint.
/// </summary>
public sealed class UsbWakeBeaconSender : IAsyncDisposable
{
    private static readonly TimeSpan BeaconInterval = TimeSpan.FromMilliseconds(1500);

    private readonly AgentConfigStore _configStore;
    private readonly INetworkChangeMonitor _networkChangeMonitor;
    private readonly Func<bool> _isUsbSessionActive;
    private readonly ILogger<UsbWakeBeaconSender> _logger;

    private readonly SemaphoreSlim _triggerSignal = new(0, 1);
    private CancellationTokenSource? _cts;
    private Task? _loopTask;

    public UsbWakeBeaconSender(
        AgentConfigStore configStore,
        INetworkChangeMonitor networkChangeMonitor,
        Func<bool> isUsbSessionActive,
        ILogger<UsbWakeBeaconSender> logger)
    {
        _configStore = configStore;
        _networkChangeMonitor = networkChangeMonitor;
        _isUsbSessionActive = isUsbSessionActive;
        _logger = logger;
    }

    public void Start()
    {
        if (_loopTask is not null) return;
        _networkChangeMonitor.NetworkChanged += OnNetworkChanged;
        _cts = new CancellationTokenSource();
        _loopTask = Task.Run(() => RunLoopAsync(_cts.Token), CancellationToken.None);
    }

    public async Task StopAsync()
    {
        _networkChangeMonitor.NetworkChanged -= OnNetworkChanged;
        if (_cts is not null)
        {
            _cts.Cancel();
            if (_loopTask is not null)
            {
                try { await _loopTask.WaitAsync(TimeSpan.FromSeconds(2)).ConfigureAwait(false); } catch { /* ignore */ }
            }
            _cts.Dispose();
            _cts = null;
            _loopTask = null;
        }
    }

    private void OnNetworkChanged()
    {
        try { _triggerSignal.Release(); } catch (SemaphoreFullException) { /* already signaled */ }
    }

    private async Task RunLoopAsync(CancellationToken ct)
    {
        using var udp = new UdpClient();
        string? lastLoggedBeacon = null;

        while (!ct.IsCancellationRequested)
        {
            try
            {
                if (!_isUsbSessionActive())
                {
                    var config = await _configStore.LoadOrCreateAsync(ct).ConfigureAwait(false);
                    if (!string.IsNullOrWhiteSpace(config.Secret))
                    {
                        byte[] secret = AuthHelper.DecodeSecretBase64(config.Secret.Trim());
                        var snapshots = UsbTetherResolver.EnumerateSystemInterfaces();
                        foreach (var nic in snapshots)
                        {
                            if (!nic.IsUp || nic.IsLoopback) continue;
                            bool matches = config.UsbInterfacePatterns.Any(p =>
                                !string.IsNullOrWhiteSpace(p) &&
                                (nic.Description.Contains(p, StringComparison.OrdinalIgnoreCase) ||
                                 nic.Name.Contains(p, StringComparison.OrdinalIgnoreCase)));
                            if (!matches) continue;

                            string? gw = nic.Ipv4Gateways.FirstOrDefault();
                            string? pcUsbIp = nic.Ipv4Addresses?.FirstOrDefault();
                            if (string.IsNullOrWhiteSpace(gw) || string.IsNullOrWhiteSpace(pcUsbIp)) continue;

                            var beacon = new UsbWakeBeacon(
                                deviceId: config.DeviceId,
                                host: pcUsbIp,
                                port: config.ListenPort,
                                ts: DateTimeOffset.UtcNow.ToUnixTimeSeconds());
                            byte[] packet = UsbWakePacket.Encode(beacon, secret);
                            var target = new IPEndPoint(IPAddress.Parse(gw), ProtocolConstants.DefaultUsbWakePort);
                            await udp.SendAsync(packet, target, ct).ConfigureAwait(false);

                            string label = $"{pcUsbIp}:{config.ListenPort}->{gw}:{ProtocolConstants.DefaultUsbWakePort}";
                            if (!string.Equals(lastLoggedBeacon, label, StringComparison.Ordinal))
                            {
                                lastLoggedBeacon = label;
                                _logger.LogInformation("Sending USB wake beacon ({Label}, adapter='{Adapter}')", label, nic.Name);
                            }
                        }
                    }
                }
                else
                {
                    lastLoggedBeacon = null;
                }
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch (Exception ex)
            {
                _logger.LogDebug("UsbWakeBeaconSender error: {Message}", ex.Message);
            }

            try
            {
                await _triggerSignal.WaitAsync(BeaconInterval, ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                break;
            }
        }
    }

    public async ValueTask DisposeAsync()
    {
        await StopAsync().ConfigureAwait(false);
        _triggerSignal.Dispose();
    }
}
