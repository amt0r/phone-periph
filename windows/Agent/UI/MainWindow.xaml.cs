using System.ComponentModel;
using System.Diagnostics;
using System.Windows;
using Microsoft.Extensions.Logging;
using PhonePeriph.Agent.Audio;
using PhonePeriph.Agent.Config;
using PhonePeriph.Agent.Features;
using PhonePeriph.Agent.Security;
using PhonePeriph.Agent.Session;
using PhonePeriph.Protocol;
using Wpf.Ui.Appearance;
using Wpf.Ui.Controls;

namespace PhonePeriph.Agent.UI;

public partial class MainWindow : FluentWindow
{
    private readonly AgentConfigStore _configStore;
    private readonly TlsCertificateManager _certManager;
    private readonly ConnectionManager _connectionManager;
    private readonly FeatureOrchestrator _orchestrator;
    private readonly IVirtualMicSink _vbCableSink;
    private readonly QrPairingWindow _qrPairingWindow;
    private readonly SettingsWindow _settingsWindow;
    private readonly ILogger<MainWindow> _logger;

    private bool _allowClose;
    private bool _suppressUiEvents;
    private bool _vbCableAvailable;
    private string _inlineQrUri = string.Empty;
    private string? _waitingSwitchTargetId;

    public MainWindow(
        AgentConfigStore configStore,
        TlsCertificateManager certManager,
        ConnectionManager connectionManager,
        FeatureOrchestrator orchestrator,
        IEnumerable<IVirtualMicSink> virtualMicSinks,
        QrPairingWindow qrPairingWindow,
        SettingsWindow settingsWindow,
        ILogger<MainWindow> logger)
    {
        _configStore = configStore;
        _certManager = certManager;
        _connectionManager = connectionManager;
        _orchestrator = orchestrator;
        _vbCableSink = virtualMicSinks.FirstOrDefault(s => s.Id == "vb-cable")
            ?? throw new InvalidOperationException("VbCableSink is not registered.");
        _qrPairingWindow = qrPairingWindow;
        _settingsWindow = settingsWindow;
        _logger = logger;

        SystemThemeWatcher.Watch(this);
        _suppressUiEvents = true;
        try
        {
            InitializeComponent();
        }
        finally
        {
            _suppressUiEvents = false;
        }

        _connectionManager.StatusChanged += OnConnectionStatusChanged;
        _connectionManager.WaitingPeersChanged += OnWaitingPeersChanged;
        _orchestrator.SettingsChanged += OnSettingsChanged;
        _orchestrator.StatesChanged += OnStatesChanged;
        _configStore.ConfigChanged += OnConfigChanged;

        Loaded += async (_, _) => await RefreshAllAsync();
        IsVisibleChanged += (_, _) =>
        {
            if (IsVisible)
            {
                _ = RefreshAllAsync();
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
        _connectionManager.WaitingPeersChanged -= OnWaitingPeersChanged;
        _orchestrator.SettingsChanged -= OnSettingsChanged;
        _orchestrator.StatesChanged -= OnStatesChanged;
        _configStore.ConfigChanged -= OnConfigChanged;
        base.OnClosing(e);
    }

    private void OnConnectionStatusChanged(ConnectionStatus status) => RunOnUi(() => _ = RefreshAllAsync());
    private void OnWaitingPeersChanged() => RunOnUi(RefreshWaitingPeers);
    private void OnSettingsChanged(SettingsDocument settings) => RunOnUi(() => _ = RefreshAllAsync());
    private void OnStatesChanged() => RunOnUi(() => _ = RefreshAllAsync());
    private void OnConfigChanged(AgentConfigModel config) => RunOnUi(() => _ = RefreshAllAsync());

    private void RunOnUi(Action action)
    {
        if (!Dispatcher.CheckAccess())
        {
            Dispatcher.BeginInvoke(action);
            return;
        }
        action();
    }

    private async Task RefreshAllAsync()
    {
        try
        {
            var cfg = await _configStore.LoadOrCreateAsync();
            _vbCableAvailable = _vbCableSink.IsAvailable();
            var conn = _connectionManager.Status;
            bool isConnected = conn.State == ConnectionState.Connected;
            bool showDashboard = cfg.HasPairedPhone || isConnected;

            UnpairedPanel.Visibility = showDashboard ? Visibility.Collapsed : Visibility.Visible;
            DashboardPanel.Visibility = showDashboard ? Visibility.Visible : Visibility.Collapsed;
            HeaderQrButton.Visibility = showDashboard ? Visibility.Visible : Visibility.Collapsed;

            if (!showDashboard)
            {
                return;
            }

            string phoneName = !string.IsNullOrWhiteSpace(conn.PeerName)
                ? conn.PeerName
                : (!string.IsNullOrWhiteSpace(cfg.LastPairedDeviceName) ? cfg.LastPairedDeviceName : "Paired Phone");
            PeerNameText.Text = phoneName;

            WindowsFeatureTone connTone = conn.State switch
            {
                ConnectionState.Connected => WindowsFeatureTone.Active,
                ConnectionState.Connecting or ConnectionState.Authenticating => WindowsFeatureTone.Info,
                ConnectionState.Reconnecting => WindowsFeatureTone.Warning,
                _ => WindowsFeatureTone.Neutral
            };
            ConnectionDot.Fill = BadgeStyleHelper.GetDotBrush(connTone);

            ConnectionStatusText.Text = conn.State switch
            {
                ConnectionState.Connected => "Connected",
                ConnectionState.Authenticating => "Authenticating...",
                ConnectionState.Connecting => "Listening for phone...",
                ConnectionState.Reconnecting => "Reconnecting...",
                _ => "Waiting for phone to connect..."
            };

            if (isConnected)
            {
                string tag = conn.ResolverId ?? conn.TransportId ?? string.Empty;
                bool isUsb = tag.Contains("usb", StringComparison.OrdinalIgnoreCase);
                BadgeStyleHelper.ApplyBadge(
                    TransportBadge,
                    TransportBadgeText,
                    isUsb ? "USB" : "Wi-Fi",
                    WindowsFeatureTone.Info);
                TransportBadge.Visibility = Visibility.Visible;
            }
            else
            {
                TransportBadge.Visibility = Visibility.Collapsed;
            }

            RefreshWaitingPeers();
            ApplyFeatureStates(cfg, isConnected);
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Error refreshing MainWindow");
        }
    }

    private void RefreshWaitingPeers()
    {
        var conn = _connectionManager.Status;
        var waiting = _connectionManager.WaitingPeers;
        if (conn.State == ConnectionState.Connected && waiting.Count > 0)
        {
            var next = waiting[0];
            _waitingSwitchTargetId = next.DeviceId;
            WaitingPeerText.Text = $"{next.DeviceName} is waiting to connect";
            WaitingPeerBanner.Visibility = Visibility.Visible;
        }
        else
        {
            _waitingSwitchTargetId = null;
            WaitingPeerBanner.Visibility = Visibility.Collapsed;
        }
    }

    private void ApplyFeatureStates(AgentConfigModel cfg, bool isConnected)
    {
        var settings = _orchestrator.CurrentSettings;
        var local = _orchestrator.LocalStates;
        var remote = _orchestrator.RemoteStates;

        _suppressUiEvents = true;
        try
        {
            bool allEnabled = settings.MicEnabled && settings.PcAudioEnabled && settings.PhoneAudioEnabled;
            AllAudioButton.Content = allEnabled ? "Disable All Audio" : "Enable All Audio";

            MicToggle.IsChecked = settings.MicEnabled;
            PcAudioToggle.IsChecked = settings.PcAudioEnabled;
            PhoneAudioToggle.IsChecked = settings.PhoneAudioEnabled;
        }
        finally
        {
            _suppressUiEvents = false;
        }

        var micStatus = FeatureDisplayStatusResolver.ResolveAudioFeature(
            MicFeature.FeatureId,
            settings.MicEnabled,
            isConnected,
            local.GetValueOrDefault(MicFeature.FeatureId, FeatureState.Off),
            remote.GetValueOrDefault(MicFeature.FeatureId, FeatureState.Off),
            _vbCableAvailable,
            cfg.UseWavFileSink);
        BadgeStyleHelper.ApplyBadge(MicBadge, MicBadgeText, micStatus.BadgeText, micStatus.Tone);
        MicHintBanner.Visibility = string.IsNullOrEmpty(micStatus.DetailHint) ? Visibility.Collapsed : Visibility.Visible;
        MicHintText.Text = micStatus.DetailHint ?? string.Empty;
        MicVbCableActions.Visibility = micStatus.NeedsVbCable ? Visibility.Visible : Visibility.Collapsed;

        var pcAudioStatus = FeatureDisplayStatusResolver.ResolveAudioFeature(
            PcAudioFeature.FeatureId,
            settings.PcAudioEnabled,
            isConnected,
            local.GetValueOrDefault(PcAudioFeature.FeatureId, FeatureState.Off),
            remote.GetValueOrDefault(PcAudioFeature.FeatureId, FeatureState.Off),
            _vbCableAvailable,
            cfg.UseWavFileSink);
        BadgeStyleHelper.ApplyBadge(PcAudioBadge, PcAudioBadgeText, pcAudioStatus.BadgeText, pcAudioStatus.Tone);
        PcAudioHintBanner.Visibility = string.IsNullOrEmpty(pcAudioStatus.DetailHint) ? Visibility.Collapsed : Visibility.Visible;
        PcAudioHintText.Text = pcAudioStatus.DetailHint ?? string.Empty;

        var phoneAudioStatus = FeatureDisplayStatusResolver.ResolveAudioFeature(
            PhoneAudioFeature.FeatureId,
            settings.PhoneAudioEnabled,
            isConnected,
            local.GetValueOrDefault(PhoneAudioFeature.FeatureId, FeatureState.Off),
            remote.GetValueOrDefault(PhoneAudioFeature.FeatureId, FeatureState.Off),
            _vbCableAvailable,
            cfg.UseWavFileSink);
        BadgeStyleHelper.ApplyBadge(PhoneAudioBadge, PhoneAudioBadgeText, phoneAudioStatus.BadgeText, phoneAudioStatus.Tone);
        PhoneAudioHintBanner.Visibility = string.IsNullOrEmpty(phoneAudioStatus.DetailHint) ? Visibility.Collapsed : Visibility.Visible;
        PhoneAudioHintText.Text = phoneAudioStatus.DetailHint ?? string.Empty;

        var inputStatus = FeatureDisplayStatusResolver.ResolveInputControl(
            isConnected,
            local.GetValueOrDefault(MouseFeature.FeatureId, FeatureState.Off),
            remote.GetValueOrDefault(MouseFeature.FeatureId, FeatureState.Off),
            local.GetValueOrDefault(KeyboardFeature.FeatureId, FeatureState.Off),
            remote.GetValueOrDefault(KeyboardFeature.FeatureId, FeatureState.Off));
        BadgeStyleHelper.ApplyBadge(InputBadge, InputBadgeText, inputStatus.BadgeText, inputStatus.Tone);
    }

    private async Task LoadInlineQrAsync()
    {
        try
        {
            var cfg = await _configStore.LoadOrCreateAsync();
            PairingPayload payload = _certManager.BuildPairingPayload(cfg);
            _inlineQrUri = payload.ToUriString();
            InlineQrImage.Source = QrImageHelper.CreateQrBitmapImage(_inlineQrUri, pixelsPerModule: 9);
            InlineCopyUriButton.Content = "Copy Pairing URI";
            InlineQrContainer.Visibility = Visibility.Visible;
            ShowQrPrimaryButton.Visibility = Visibility.Collapsed;
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Failed rendering inline pairing QR");
        }
    }

    private async void ShowQrPrimaryButton_Click(object sender, RoutedEventArgs e) => await LoadInlineQrAsync();

    private async void InlineRefreshQrButton_Click(object sender, RoutedEventArgs e) => await LoadInlineQrAsync();

    private void InlineCopyUriButton_Click(object sender, RoutedEventArgs e)
    {
        if (!string.IsNullOrEmpty(_inlineQrUri))
        {
            Clipboard.SetText(_inlineQrUri);
            InlineCopyUriButton.Content = "Copied!";
        }
    }

    private void HeaderQrButton_Click(object sender, RoutedEventArgs e) => ShowWindow(_qrPairingWindow);

    private void HeaderSettingsButton_Click(object sender, RoutedEventArgs e) => ShowWindow(_settingsWindow);

    private void AllAudioButton_Click(object sender, RoutedEventArgs e)
    {
        var s = _orchestrator.CurrentSettings;
        bool enableAll = !(s.MicEnabled && s.PcAudioEnabled && s.PhoneAudioEnabled);
        _ = RunSettingsUpdateAsync(() => _orchestrator.SetAllAudioEnabledAsync(enableAll));
    }

    private void MicToggle_Changed(object sender, RoutedEventArgs e)
    {
        if (_suppressUiEvents) return;
        bool enabled = MicToggle.IsChecked == true;
        _ = RunSettingsUpdateAsync(() => _orchestrator.SetFeatureEnabledAsync(MicFeature.FeatureId, enabled));
    }

    private void PcAudioToggle_Changed(object sender, RoutedEventArgs e)
    {
        if (_suppressUiEvents) return;
        bool enabled = PcAudioToggle.IsChecked == true;
        _ = RunSettingsUpdateAsync(() => _orchestrator.SetFeatureEnabledAsync(PcAudioFeature.FeatureId, enabled));
    }

    private void PhoneAudioToggle_Changed(object sender, RoutedEventArgs e)
    {
        if (_suppressUiEvents) return;
        bool enabled = PhoneAudioToggle.IsChecked == true;
        _ = RunSettingsUpdateAsync(() => _orchestrator.SetFeatureEnabledAsync(PhoneAudioFeature.FeatureId, enabled));
    }

    private void SwitchPeerButton_Click(object sender, RoutedEventArgs e)
    {
        string? target = _waitingSwitchTargetId;
        if (string.IsNullOrEmpty(target)) return;
        _ = Task.Run(async () =>
        {
            try
            {
                await _connectionManager.SwitchToPeerAsync(target).ConfigureAwait(false);
            }
            catch (Exception ex)
            {
                _logger.LogError(ex, "Failed switching peer from MainWindow");
            }
        });
    }

    private void DownloadVbCableButton_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            Process.Start(new ProcessStartInfo
            {
                FileName = "https://vb-audio.com/Cable/",
                UseShellExecute = true
            });
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Failed opening VB-Cable download page");
        }
    }

    private void RecheckVbCableButton_Click(object sender, RoutedEventArgs e) => _ = RefreshAllAsync();

    private async Task RunSettingsUpdateAsync(Func<Task> action)
    {
        try
        {
            await action().ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Failed updating setting from MainWindow");
        }
    }

    private static void ShowWindow(Window window)
    {
        if (!window.IsVisible)
        {
            window.Show();
        }
        if (window.WindowState == WindowState.Minimized)
        {
            window.WindowState = WindowState.Normal;
        }
        window.Activate();
    }
}
