using Makaretu.Dns;
using Microsoft.Extensions.Logging;
using PhonePeriph.Agent.Config;
using PhonePeriph.Agent.Security;

namespace PhonePeriph.Agent.Transport;

/// <summary>
/// Advertises the PC TLS listener via mDNS (`_phoneperiph-pc._tcp`) using Makaretu.Dns.Multicast.New
/// so paired Android phones can discover the PC automatically without knowing its IP.
/// </summary>
public sealed class PcMdnsAdvertiser : IDisposable
{
    public const string ServiceType = "_phoneperiph-pc._tcp";

    private readonly AgentConfigStore _configStore;
    private readonly TlsCertificateManager _certManager;
    private readonly INetworkChangeMonitor _networkChangeMonitor;
    private readonly ILogger<PcMdnsAdvertiser> _logger;
    private readonly object _gate = new();

    private MulticastService? _mdns;
    private ServiceDiscovery? _sd;
    private ServiceProfile? _profile;
    private bool _running;
    private System.Threading.Timer? _republishDebounce;

    public PcMdnsAdvertiser(
        AgentConfigStore configStore,
        TlsCertificateManager certManager,
        INetworkChangeMonitor networkChangeMonitor,
        ILogger<PcMdnsAdvertiser> logger)
    {
        _configStore = configStore;
        _certManager = certManager;
        _networkChangeMonitor = networkChangeMonitor;
        _logger = logger;
    }

    public async Task StartAsync(CancellationToken ct = default)
    {
        var config = await _configStore.LoadOrCreateAsync(ct).ConfigureAwait(false);
        string fp = _certManager.GetFingerprintSha256Hex(config.DeviceId);

        lock (_gate)
        {
            if (_running) return;
            _running = true;
            _networkChangeMonitor.NetworkChanged += OnNetworkChanged;
            StartMdnsLocked(config, fp);
        }
    }

    public void Stop()
    {
        lock (_gate)
        {
            if (!_running) return;
            _running = false;
            _networkChangeMonitor.NetworkChanged -= OnNetworkChanged;
            _republishDebounce?.Dispose();
            _republishDebounce = null;
            StopMdnsLocked();
        }
    }

    private void OnNetworkChanged()
    {
        lock (_gate)
        {
            if (!_running) return;
            _republishDebounce?.Dispose();
            _republishDebounce = new System.Threading.Timer(_ => _ = RepublishAsync(), null, 500, Timeout.Infinite);
        }
    }

    private async Task RepublishAsync()
    {
        try
        {
            var config = await _configStore.LoadOrCreateAsync().ConfigureAwait(false);
            string fp = _certManager.GetFingerprintSha256Hex(config.DeviceId);
            lock (_gate)
            {
                if (!_running) return;
                StopMdnsLocked();
                StartMdnsLocked(config, fp);
            }
        }
        catch (Exception ex)
        {
            _logger.LogDebug(ex, "PcMdnsAdvertiser republish failed");
        }
    }

    private void StartMdnsLocked(AgentConfigModel config, string fingerprintHex)
    {
        try
        {
            string instanceName = SanitizeInstanceName($"PhonePeriph-{config.DeviceName}");
            var profile = new ServiceProfile(instanceName, ServiceType, (ushort)config.ListenPort);
            profile.AddProperty("deviceId", config.DeviceId);
            profile.AddProperty("v", "2");
            profile.AddProperty("tls", "1");
            profile.AddProperty("fp", fingerprintHex.Length >= 16 ? fingerprintHex[..16] : fingerprintHex);

            var mdns = new MulticastService();
            var sd = new ServiceDiscovery(mdns);
            sd.Advertise(profile);
            mdns.Start();

            _profile = profile;
            _sd = sd;
            _mdns = mdns;
            _logger.LogInformation("PC mDNS advertised: '{Instance}.{Type}' port={Port} fp={Fp}",
                instanceName, ServiceType, config.ListenPort, fingerprintHex[..16]);
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "Failed starting PC mDNS advertiser");
        }
    }

    private void StopMdnsLocked()
    {
        if (_sd is not null && _profile is not null)
        {
            try { _sd.Unadvertise(_profile); } catch { /* ignore */ }
        }
        try { _sd?.Dispose(); } catch { /* ignore */ }
        try { _mdns?.Stop(); } catch { /* ignore */ }
        try { _mdns?.Dispose(); } catch { /* ignore */ }
        _profile = null;
        _sd = null;
        _mdns = null;
    }

    private static string SanitizeInstanceName(string raw)
    {
        var chars = raw.Select(c => char.IsLetterOrDigit(c) || c == '-' || c == ' ' ? c : '-').ToArray();
        string cleaned = new string(chars).Trim();
        if (cleaned.Length == 0) return "PhonePeriph-PC";
        return cleaned.Length <= 48 ? cleaned : cleaned[..48];
    }

    public void Dispose()
    {
        Stop();
    }
}
