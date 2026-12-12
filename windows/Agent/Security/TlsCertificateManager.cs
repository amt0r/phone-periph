using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using Microsoft.Extensions.Logging;
using PhonePeriph.Agent.Config;
using PhonePeriph.Protocol;

namespace PhonePeriph.Agent.Security;

/// <summary>
/// Manages the persistent self-signed ECDSA P-256 TLS server certificate for the PC agent,
/// reloads it from PKCS#12 with <see cref="X509KeyStorageFlags.UserKeySet"/> for Windows Schannel compatibility,
/// and constructs QR <see cref="PairingPayload"/> instances with SHA-256 fingerprint pinning.
/// </summary>
public sealed class TlsCertificateManager : IDisposable
{
    private const string PfxPassword = "phoneperiph-local-pfx";
    private readonly AgentPaths _paths;
    private readonly ILogger<TlsCertificateManager> _logger;
    private readonly object _gate = new();
    private X509Certificate2? _certificate;

    public TlsCertificateManager(AgentPaths paths, ILogger<TlsCertificateManager> logger)
    {
        _paths = paths;
        _logger = logger;
    }

    public X509Certificate2 GetOrCreateCertificate(string deviceId)
    {
        lock (_gate)
        {
            if (_certificate is not null)
            {
                return _certificate;
            }

            Directory.CreateDirectory(_paths.AppDataDir);
            if (File.Exists(_paths.CertPfxPath))
            {
                try
                {
                    var loaded = LoadPfx(_paths.CertPfxPath);
                    if (loaded.HasPrivateKey && loaded.NotAfter > DateTime.UtcNow.AddDays(30))
                    {
                        _certificate = loaded;
                        _logger.LogInformation("Loaded TLS certificate from {Path} (fp={Fp})",
                            _paths.CertPfxPath, ComputeFingerprintSha256Hex(loaded)[..16]);
                        return _certificate;
                    }
                    loaded.Dispose();
                }
                catch (Exception ex)
                {
                    _logger.LogWarning(ex, "Existing TLS cert at {Path} unusable; regenerating", _paths.CertPfxPath);
                }
            }

            string subjectId = string.IsNullOrWhiteSpace(deviceId) ? "local" : deviceId.Trim();
            using var ecdsa = ECDsa.Create(ECCurve.NamedCurves.nistP256);
            var req = new CertificateRequest(
                $"CN=PhonePeriph-PC-{subjectId}",
                ecdsa,
                HashAlgorithmName.SHA256);

            req.CertificateExtensions.Add(
                new X509BasicConstraintsExtension(certificateAuthority: false, hasPathLengthConstraint: false, pathLengthConstraint: 0, critical: true));
            req.CertificateExtensions.Add(
                new X509KeyUsageExtension(X509KeyUsageFlags.DigitalSignature, critical: true));
            req.CertificateExtensions.Add(
                new X509EnhancedKeyUsageExtension(
                    new OidCollection { new Oid("1.3.6.1.5.5.7.3.1") }, // Server Authentication
                    critical: false));

            var san = new SubjectAlternativeNameBuilder();
            san.AddDnsName("phoneperiph-pc.local");
            san.AddIpAddress(IPAddress.Loopback);
            req.CertificateExtensions.Add(san.Build());

            var now = DateTimeOffset.UtcNow;
            using var ephemeral = req.CreateSelfSigned(now.AddMinutes(-5), now.AddYears(10));
            byte[] pfxBytes = ephemeral.Export(X509ContentType.Pkcs12, PfxPassword);

            string tempPath = _paths.CertPfxPath + ".tmp";
            File.WriteAllBytes(tempPath, pfxBytes);
            File.Move(tempPath, _paths.CertPfxPath, overwrite: true);

            // Always reload via UserKeySet so Windows Schannel SslStream accesses a persisted private key.
            _certificate = LoadPfx(_paths.CertPfxPath);
            _logger.LogInformation("Generated self-signed ECDSA P-256 TLS cert at {Path} (fp={Fp})",
                _paths.CertPfxPath, ComputeFingerprintSha256Hex(_certificate)[..16]);
            return _certificate;
        }
    }

    public string GetFingerprintSha256Hex(string deviceId) =>
        ComputeFingerprintSha256Hex(GetOrCreateCertificate(deviceId));

    public PairingPayload BuildPairingPayload(AgentConfigModel config)
    {
        var cert = GetOrCreateCertificate(config.DeviceId);
        string fp = ComputeFingerprintSha256Hex(cert);
        var hosts = GetCandidateIpv4Addresses(config.UsbInterfacePatterns);
        if (hosts.Count == 0)
        {
            hosts = ["127.0.0.1"];
        }

        return new PairingPayload(
            deviceId: config.DeviceId,
            deviceName: config.DeviceName,
            host: hosts[0],
            port: config.ListenPort,
            secretBase64: config.Secret,
            certFingerprintSha256: fp,
            hosts: hosts,
            version: ProtocolConstants.ProtocolVersion);
    }

    public static string ComputeFingerprintSha256Hex(X509Certificate2 cert)
    {
        ArgumentNullException.ThrowIfNull(cert);
        byte[] hash = SHA256.HashData(cert.RawData);
        return Convert.ToHexString(hash).ToLowerInvariant();
    }

    public static IReadOnlyList<string> GetCandidateIpv4Addresses(IReadOnlyList<string>? usbPatterns = null)
    {
        var patterns = usbPatterns ?? ["RNDIS", "Remote NDIS", "Android", "USB Ethernet"];
        var lanIps = new List<string>();
        var usbIps = new List<string>();
        var linkLocalIps = new List<string>();

        foreach (var nic in NetworkInterface.GetAllNetworkInterfaces())
        {
            if (nic.OperationalStatus != OperationalStatus.Up ||
                nic.NetworkInterfaceType == NetworkInterfaceType.Loopback)
            {
                continue;
            }

            string desc = $"{nic.Name} {nic.Description}";
            if (desc.Contains("vEthernet", StringComparison.OrdinalIgnoreCase) ||
                desc.Contains("VirtualBox", StringComparison.OrdinalIgnoreCase) ||
                desc.Contains("VMware", StringComparison.OrdinalIgnoreCase) ||
                desc.Contains("Hyper-V", StringComparison.OrdinalIgnoreCase) ||
                desc.Contains("WSL", StringComparison.OrdinalIgnoreCase))
            {
                continue;
            }

            bool isUsb = patterns.Any(p =>
                !string.IsNullOrWhiteSpace(p) && desc.Contains(p, StringComparison.OrdinalIgnoreCase));

            try
            {
                foreach (var uni in nic.GetIPProperties().UnicastAddresses)
                {
                    var addr = uni.Address;
                    if (addr.AddressFamily != AddressFamily.InterNetwork || IPAddress.IsLoopback(addr))
                    {
                        continue;
                    }
                    string ip = addr.ToString();
                    if (ip.StartsWith("169.254.", StringComparison.Ordinal))
                    {
                        if (!linkLocalIps.Contains(ip, StringComparer.Ordinal)) linkLocalIps.Add(ip);
                    }
                    else if (isUsb)
                    {
                        if (!usbIps.Contains(ip, StringComparer.Ordinal)) usbIps.Add(ip);
                    }
                    else
                    {
                        if (!lanIps.Contains(ip, StringComparer.Ordinal)) lanIps.Add(ip);
                    }
                }
            }
            catch
            {
                // Ignore transient adapters.
            }
        }

        var combined = new List<string>(lanIps.Count + usbIps.Count + linkLocalIps.Count);
        combined.AddRange(lanIps);
        foreach (string u in usbIps)
        {
            if (!combined.Contains(u, StringComparer.Ordinal)) combined.Add(u);
        }
        if (combined.Count == 0)
        {
            combined.AddRange(linkLocalIps);
        }
        return combined;
    }

    private static X509Certificate2 LoadPfx(string path) =>
        new(path, PfxPassword, X509KeyStorageFlags.UserKeySet | X509KeyStorageFlags.Exportable);

    public void Dispose()
    {
        lock (_gate)
        {
            _certificate?.Dispose();
            _certificate = null;
        }
    }
}
