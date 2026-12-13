using System.ComponentModel;
using System.Windows;
using Microsoft.Extensions.Logging;
using PhonePeriph.Agent.Config;
using PhonePeriph.Agent.Security;
using PhonePeriph.Agent.Session;
using PhonePeriph.Protocol;
using Wpf.Ui.Appearance;
using Wpf.Ui.Controls;

namespace PhonePeriph.Agent.UI;

public partial class QrPairingWindow : FluentWindow
{
    private readonly AgentConfigStore _configStore;
    private readonly TlsCertificateManager _certManager;
    private readonly ConnectionManager _connectionManager;
    private readonly ILogger<QrPairingWindow> _logger;
    private bool _allowClose;
    private string _currentUri = string.Empty;

    public QrPairingWindow(
        AgentConfigStore configStore,
        TlsCertificateManager certManager,
        ConnectionManager connectionManager,
        ILogger<QrPairingWindow> logger)
    {
        _configStore = configStore;
        _certManager = certManager;
        _connectionManager = connectionManager;
        _logger = logger;

        SystemThemeWatcher.Watch(this);
        InitializeComponent();

        _connectionManager.StatusChanged += OnConnectionStatusChanged;
        Loaded += async (_, _) =>
        {
            UpdateStatus(_connectionManager.Status);
            await RefreshQrAsync();
        };
        IsVisibleChanged += (_, _) =>
        {
            if (IsVisible)
            {
                CopyUriButton.Content = "Copy Pairing URI";
                UpdateStatus(_connectionManager.Status);
                _ = RefreshQrAsync();
            }
        };
    }

    public void ForceClose()
    {
        _allowClose = true;
        Close();
    }

    protected override void OnClosing(CancelEventArgs e)
    {
        if (!_allowClose)
        {
            e.Cancel = true;
            Hide();
            return;
        }

        _connectionManager.StatusChanged -= OnConnectionStatusChanged;
        base.OnClosing(e);
    }

    private void OnConnectionStatusChanged(ConnectionStatus status)
    {
        if (!Dispatcher.CheckAccess())
        {
            Dispatcher.BeginInvoke(() => UpdateStatus(status));
            return;
        }
        UpdateStatus(status);
    }

    private void UpdateStatus(ConnectionStatus status)
    {
        if (status.State == ConnectionState.Connected)
        {
            string name = string.IsNullOrWhiteSpace(status.PeerName) ? "Phone" : status.PeerName;
            BadgeStyleHelper.ApplyBadge(StatusPill, StatusLabel, $"Connected to {name}", WindowsFeatureTone.Active);
        }
        else
        {
            BadgeStyleHelper.ApplyBadge(StatusPill, StatusLabel, "Scan this QR code in PhonePeriph", WindowsFeatureTone.Info);
        }
    }

    private async Task RefreshQrAsync()
    {
        try
        {
            var config = await _configStore.LoadOrCreateAsync();
            PairingPayload payload = _certManager.BuildPairingPayload(config);
            _currentUri = payload.ToUriString();

            QrImage.Source = QrImageHelper.CreateQrBitmapImage(_currentUri, pixelsPerModule: 9);
            UriBox.Text = _currentUri;
            CopyUriButton.Content = "Copy Pairing URI";

            string fpColon = PairingPayload.FormatFingerprintColon(payload.CertFingerprintSha256);
            string shortFp = fpColon.Length > 47 ? $"{fpColon[..47]}..." : fpColon;
            DetailsText.Text =
                $"PC: {payload.DeviceName} ({payload.DeviceId[..Math.Min(8, payload.DeviceId.Length)]})\n" +
                $"Hosts: {string.Join(", ", payload.AllCandidateHosts)} :{payload.Port}\n" +
                $"Pin: {shortFp}";
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Failed generating pairing QR");
            BadgeStyleHelper.ApplyBadge(StatusPill, StatusLabel, $"QR error: {ex.Message}", WindowsFeatureTone.Error);
        }
    }

    private void CopyUriButton_Click(object sender, RoutedEventArgs e)
    {
        if (!string.IsNullOrEmpty(_currentUri))
        {
            Clipboard.SetText(_currentUri);
            CopyUriButton.Content = "Copied!";
        }
    }

    private async void RefreshButton_Click(object sender, RoutedEventArgs e)
    {
        await RefreshQrAsync();
    }
}
