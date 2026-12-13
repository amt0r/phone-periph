using System.Drawing;
using System.Windows;
using Microsoft.Extensions.Logging;
using Microsoft.Win32;
using PhonePeriph.Agent.Audio;
using PhonePeriph.Agent.Config;
using PhonePeriph.Agent.Features;
using PhonePeriph.Agent.Session;
using PhonePeriph.Protocol;
using WinForms = System.Windows.Forms;

namespace PhonePeriph.Agent.UI;

public sealed class TrayService : IDisposable
{
    private readonly AgentConfigStore _configStore;
    private readonly ConnectionManager _connectionManager;
    private readonly FeatureOrchestrator _orchestrator;
    private readonly IVirtualMicSink _vbCableSink;
    private readonly MainWindow _mainWindow;
    private readonly SettingsWindow _settingsWindow;
    private readonly QrPairingWindow _qrPairingWindow;
    private readonly ILogger<TrayService> _logger;

    private readonly WinForms.NotifyIcon _notifyIcon;
    private readonly WinForms.ContextMenuStrip _menu;
    private readonly WinForms.ToolStripMenuItem _connectionStatusItem;
    private readonly WinForms.ToolStripMenuItem _switchPhoneItem;
    private readonly WinForms.ToolStripMenuItem _allAudioToggleItem;
    private readonly WinForms.ToolStripMenuItem _micToggleItem;
    private readonly WinForms.ToolStripMenuItem _micStatusItem;
    private readonly WinForms.ToolStripMenuItem _pcAudioToggleItem;
    private readonly WinForms.ToolStripMenuItem _pcAudioStatusItem;
    private readonly WinForms.ToolStripMenuItem _phoneAudioToggleItem;
    private readonly WinForms.ToolStripMenuItem _phoneAudioStatusItem;

    private Dictionary<TrayBadgeState, Icon> _stateIcons;
    private bool _lightTaskbar;
    private string _lastNeedsActionTipKey = string.Empty;
    private CancellationTokenSource? _needsActionBalloonCts;
    private bool _disposed;

    public TrayService(
        AgentConfigStore configStore,
        ConnectionManager connectionManager,
        FeatureOrchestrator orchestrator,
        IEnumerable<IVirtualMicSink> virtualMicSinks,
        MainWindow mainWindow,
        SettingsWindow settingsWindow,
        QrPairingWindow qrPairingWindow,
        ILogger<TrayService> logger)
    {
        _configStore = configStore;
        _connectionManager = connectionManager;
        _orchestrator = orchestrator;
        _vbCableSink = virtualMicSinks.FirstOrDefault(s => s.Id == "vb-cable")
            ?? throw new InvalidOperationException("VbCableSink is not registered.");
        _mainWindow = mainWindow;
        _settingsWindow = settingsWindow;
        _qrPairingWindow = qrPairingWindow;
        _logger = logger;

        _lightTaskbar = TrayIconFactory.IsTaskbarLightTheme();
        _stateIcons = TrayIconFactory.CreateStateIconSet(_lightTaskbar);

        var openItem = new WinForms.ToolStripMenuItem("Open PhonePeriph", null, (_, _) => ShowWindow(_mainWindow))
        {
            Font = new Font("Segoe UI", 9f, System.Drawing.FontStyle.Bold)
        };
        _connectionStatusItem = new WinForms.ToolStripMenuItem("Status: Waiting for phone...") { Enabled = false };
        _switchPhoneItem = new WinForms.ToolStripMenuItem("Switch phone") { Visible = false };
        _switchPhoneItem.Click += (_, _) =>
        {
            if (_switchPhoneItem.Tag is string targetId && !string.IsNullOrEmpty(targetId))
            {
                SwitchToWaitingPhone(targetId);
            }
        };

        _allAudioToggleItem = new WinForms.ToolStripMenuItem("Enable All Audio", null, (_, _) => ToggleAllAudio());

        _micToggleItem = new WinForms.ToolStripMenuItem("Phone Microphone", null, (_, _) => ToggleFeature(MicFeature.FeatureId));
        _micStatusItem = new WinForms.ToolStripMenuItem("  Off") { Enabled = false };

        _pcAudioToggleItem = new WinForms.ToolStripMenuItem("PC Audio to Phone", null, (_, _) => ToggleFeature(PcAudioFeature.FeatureId));
        _pcAudioStatusItem = new WinForms.ToolStripMenuItem("  Off") { Enabled = false };

        _phoneAudioToggleItem = new WinForms.ToolStripMenuItem("Phone Audio to PC", null, (_, _) => ToggleFeature(PhoneAudioFeature.FeatureId));
        _phoneAudioStatusItem = new WinForms.ToolStripMenuItem("  Off") { Enabled = false };

        var showQrItem = new WinForms.ToolStripMenuItem("Show QR Code...", null, (_, _) => ShowWindow(_qrPairingWindow));
        var settingsItem = new WinForms.ToolStripMenuItem("Settings & Logs...", null, (_, _) => ShowWindow(_settingsWindow));
        var exitItem = new WinForms.ToolStripMenuItem("Exit", null, (_, _) => ExitApplication());

        _menu = new WinForms.ContextMenuStrip();
        _menu.Items.AddRange(new WinForms.ToolStripItem[]
        {
            openItem,
            _connectionStatusItem,
            _switchPhoneItem,
            new WinForms.ToolStripSeparator(),
            _allAudioToggleItem,
            new WinForms.ToolStripSeparator(),
            _micToggleItem,
            _micStatusItem,
            _pcAudioToggleItem,
            _pcAudioStatusItem,
            _phoneAudioToggleItem,
            _phoneAudioStatusItem,
            new WinForms.ToolStripSeparator(),
            showQrItem,
            settingsItem,
            new WinForms.ToolStripSeparator(),
            exitItem
        });
        _menu.Opening += (_, _) =>
        {
            RefreshMenuItems();
            RefreshSwitchPhoneMenuItem();
        };

        _notifyIcon = new WinForms.NotifyIcon
        {
            Icon = _stateIcons[TrayBadgeState.Idle],
            Text = "PhonePeriph: Waiting for phone",
            ContextMenuStrip = _menu,
            Visible = true
        };
        _notifyIcon.MouseClick += (_, e) =>
        {
            if (e.Button == WinForms.MouseButtons.Left)
            {
                ShowWindow(_mainWindow);
            }
        };
        _notifyIcon.DoubleClick += (_, _) => ShowWindow(_mainWindow);

        _connectionManager.StatusChanged += OnConnectionStatusChanged;
        _connectionManager.WaitingPeersChanged += OnWaitingPeersChanged;
        _orchestrator.SettingsChanged += OnOrchestratorChanged;
        _orchestrator.StatesChanged += OnOrchestratorStatesChanged;
        SystemEvents.SessionEnding += OnSessionEnding;
        SystemEvents.UserPreferenceChanged += OnUserPreferenceChanged;

        ApplyConnectionStatus(_connectionManager.Status);
        RefreshMenuItems();
        RefreshSwitchPhoneMenuItem();
    }

    public async Task InitializeOnStartupAsync()
    {
        var cfg = await _configStore.LoadOrCreateAsync().ConfigureAwait(false);
        if (!cfg.HasPairedPhone)
        {
            _logger.LogInformation("No paired phone recorded yet; opening MainWindow for QR pairing");
            PostToWpf(() => ShowWindow(_mainWindow));
        }
        else
        {
            _logger.LogInformation("Paired phone exists ({Name}); starting quietly in system tray",
                string.IsNullOrWhiteSpace(cfg.LastPairedDeviceName) ? "Phone" : cfg.LastPairedDeviceName);
        }
    }

    private void ToggleAllAudio()
    {
        var s = _orchestrator.CurrentSettings;
        bool enableAll = !(s.MicEnabled && s.PcAudioEnabled && s.PhoneAudioEnabled);
        _ = Task.Run(async () =>
        {
            try
            {
                await _orchestrator.SetAllAudioEnabledAsync(enableAll).ConfigureAwait(false);
            }
            catch (Exception ex)
            {
                _logger.LogError(ex, "Failed toggling all audio from tray");
            }
        });
    }

    private void ToggleFeature(string featureId)
    {
        bool next = !_orchestrator.CurrentSettings.IsFeatureEnabled(featureId);
        _ = Task.Run(async () =>
        {
            try
            {
                await _orchestrator.SetFeatureEnabledAsync(featureId, next).ConfigureAwait(false);
            }
            catch (Exception ex)
            {
                _logger.LogError(ex, "Failed toggling feature '{FeatureId}' from tray", featureId);
            }
        });
    }

    private void SwitchToWaitingPhone(string targetDeviceId)
    {
        _ = Task.Run(async () =>
        {
            try
            {
                await _connectionManager.SwitchToPeerAsync(targetDeviceId).ConfigureAwait(false);
            }
            catch (Exception ex)
            {
                _logger.LogError(ex, "Failed switching phone from tray");
            }
        });
    }

    private void OnWaitingPeersChanged() => PostToWpf(RefreshSwitchPhoneMenuItem);
    private void OnOrchestratorChanged(SettingsDocument _) => PostToWpf(RefreshMenuItems);

    private void OnOrchestratorStatesChanged() => PostToWpf(() =>
    {
        RefreshMenuItems();
        ApplyConnectionStatus(_connectionManager.Status);
        SchedulePhoneActionBalloonCheck();
    });

    private void OnConnectionStatusChanged(ConnectionStatus status) =>
        PostToWpf(() => ApplyConnectionStatus(status));

    private void OnUserPreferenceChanged(object? sender, UserPreferenceChangedEventArgs e)
    {
        if (e.Category != UserPreferenceCategory.General && e.Category != UserPreferenceCategory.Color)
        {
            return;
        }

        PostToWpf(() =>
        {
            bool light = TrayIconFactory.IsTaskbarLightTheme();
            if (light == _lightTaskbar) return;
            _lightTaskbar = light;
            var oldIcons = _stateIcons;
            _stateIcons = TrayIconFactory.CreateStateIconSet(_lightTaskbar);
            ApplyConnectionStatus(_connectionManager.Status);
            TrayIconFactory.DisposeIconSet(oldIcons);
        });
    }

    private void ApplyConnectionStatus(ConnectionStatus status)
    {
        if (_disposed) return;
        bool needsPhoneAction = FeatureOrchestrator.ManagedFeatures.Any(
            id => _orchestrator.RemoteStates.TryGetValue(id, out var st) && st.Status == FeatureStatus.NeedsUserAction);
        var badgeState = TrayIconFactory.ResolveBadgeState(status.State, needsPhoneAction);
        if (_stateIcons.TryGetValue(badgeState, out var icon))
        {
            _notifyIcon.Icon = icon;
        }

        string statusLine = status.State switch
        {
            ConnectionState.Connected => $"Connected: {status.PeerName ?? "Phone"}",
            ConnectionState.Connecting => "Waiting for phone...",
            ConnectionState.Authenticating => "Authenticating phone...",
            ConnectionState.Reconnecting => "Reconnecting...",
            _ => "Waiting for phone"
        };
        _connectionStatusItem.Text = statusLine;

        string tooltip = status.State switch
        {
            ConnectionState.Connected => $"PhonePeriph: {status.PeerName ?? "Phone"}",
            ConnectionState.Connecting => "PhonePeriph: Waiting for phone",
            ConnectionState.Authenticating => "PhonePeriph: Authenticating...",
            ConnectionState.Reconnecting => "PhonePeriph: Reconnecting...",
            _ => "PhonePeriph: Idle"
        };
        _notifyIcon.Text = tooltip.Length <= 63 ? tooltip : tooltip[..63];
        RefreshSwitchPhoneMenuItem();
    }

    private void RefreshMenuItems()
    {
        var settings = _orchestrator.CurrentSettings;
        var local = _orchestrator.LocalStates;
        var remote = _orchestrator.RemoteStates;
        bool connected = _connectionManager.Status.State == ConnectionState.Connected;
        bool vbOk = _vbCableSink.IsAvailable();
        bool useWav = false;
        // Fast non-blocking check if config is already cached via LoadOrCreateAsync
        var cfgTask = _configStore.LoadOrCreateAsync();
        if (cfgTask.IsCompletedSuccessfully)
        {
            useWav = cfgTask.Result.UseWavFileSink;
        }

        bool allEnabled = settings.MicEnabled && settings.PcAudioEnabled && settings.PhoneAudioEnabled;
        _allAudioToggleItem.Text = allEnabled ? "Disable All Audio" : "Enable All Audio";
        _allAudioToggleItem.Checked = allEnabled;

        _micToggleItem.Checked = settings.MicEnabled;
        _micStatusItem.Text = "  " + FeatureDisplayStatusResolver.ResolveAudioFeature(
            MicFeature.FeatureId,
            settings.MicEnabled,
            connected,
            local.GetValueOrDefault(MicFeature.FeatureId, FeatureState.Off),
            remote.GetValueOrDefault(MicFeature.FeatureId, FeatureState.Off),
            vbOk,
            useWav).BadgeText;

        _pcAudioToggleItem.Checked = settings.PcAudioEnabled;
        _pcAudioStatusItem.Text = "  " + FeatureDisplayStatusResolver.ResolveAudioFeature(
            PcAudioFeature.FeatureId,
            settings.PcAudioEnabled,
            connected,
            local.GetValueOrDefault(PcAudioFeature.FeatureId, FeatureState.Off),
            remote.GetValueOrDefault(PcAudioFeature.FeatureId, FeatureState.Off),
            vbOk,
            useWav).BadgeText;

        _phoneAudioToggleItem.Checked = settings.PhoneAudioEnabled;
        _phoneAudioStatusItem.Text = "  " + FeatureDisplayStatusResolver.ResolveAudioFeature(
            PhoneAudioFeature.FeatureId,
            settings.PhoneAudioEnabled,
            connected,
            local.GetValueOrDefault(PhoneAudioFeature.FeatureId, FeatureState.Off),
            remote.GetValueOrDefault(PhoneAudioFeature.FeatureId, FeatureState.Off),
            vbOk,
            useWav).BadgeText;
    }

    private void RefreshSwitchPhoneMenuItem()
    {
        var status = _connectionManager.Status;
        var waiting = _connectionManager.WaitingPeers;
        _switchPhoneItem.DropDownItems.Clear();

        if (status.State != ConnectionState.Connected || waiting.Count == 0)
        {
            _switchPhoneItem.Visible = false;
            _switchPhoneItem.Tag = null;
            return;
        }

        if (waiting.Count == 1)
        {
            var peer = waiting[0];
            _switchPhoneItem.Text = $"Switch to {peer.DeviceName}";
            _switchPhoneItem.Tag = peer.DeviceId;
            _switchPhoneItem.Visible = true;
            return;
        }

        _switchPhoneItem.Text = $"Switch phone ({waiting.Count} waiting)";
        _switchPhoneItem.Tag = null;
        foreach (var peer in waiting)
        {
            var item = new WinForms.ToolStripMenuItem($"{peer.DeviceName} ({peer.RemoteIp})");
            string peerId = peer.DeviceId;
            item.Click += (_, _) => SwitchToWaitingPhone(peerId);
            _switchPhoneItem.DropDownItems.Add(item);
        }
        _switchPhoneItem.Visible = true;
    }

    private void SchedulePhoneActionBalloonCheck()
    {
        var remote = _orchestrator.RemoteStates;
        var pending = FeatureOrchestrator.ManagedFeatures
            .Where(id => remote.TryGetValue(id, out var st) && st.Status == FeatureStatus.NeedsUserAction)
            .Select(id => $"{id}:{remote[id].Detail}")
            .ToList();

        if (pending.Count == 0)
        {
            _lastNeedsActionTipKey = string.Empty;
            _needsActionBalloonCts?.Cancel();
            _needsActionBalloonCts?.Dispose();
            _needsActionBalloonCts = null;
            return;
        }

        string key = string.Join("|", pending);
        if (string.Equals(key, _lastNeedsActionTipKey, StringComparison.Ordinal))
        {
            return;
        }

        _needsActionBalloonCts?.Cancel();
        _needsActionBalloonCts?.Dispose();
        var cts = new CancellationTokenSource();
        _needsActionBalloonCts = cts;

        _ = Task.Run(async () =>
        {
            try
            {
                await Task.Delay(400, cts.Token).ConfigureAwait(false);
                PostToWpf(() =>
                {
                    if (cts.IsCancellationRequested || _disposed) return;
                    var currentRemote = _orchestrator.RemoteStates;
                    var labels = new List<string>();
                    foreach (string id in FeatureOrchestrator.ManagedFeatures)
                    {
                        if (currentRemote.TryGetValue(id, out var st) && st.Status == FeatureStatus.NeedsUserAction)
                        {
                            labels.Add(id switch
                            {
                                MicFeature.FeatureId => "Microphone",
                                PhoneAudioFeature.FeatureId => "Phone Audio",
                                _ => id
                            });
                        }
                    }
                    if (labels.Count == 0) return;

                    string currentKey = string.Join("|", FeatureOrchestrator.ManagedFeatures
                        .Where(id => currentRemote.TryGetValue(id, out var st) && st.Status == FeatureStatus.NeedsUserAction)
                        .Select(id => $"{id}:{currentRemote[id].Detail}"));
                    if (string.Equals(currentKey, _lastNeedsActionTipKey, StringComparison.Ordinal)) return;

                    _lastNeedsActionTipKey = currentKey;
                    _notifyIcon.ShowBalloonTip(
                        timeout: 4000,
                        tipTitle: "PhonePeriph — Confirm on phone",
                        tipText: $"Tap the notification on your phone to activate {string.Join(" & ", labels)}.",
                        tipIcon: WinForms.ToolTipIcon.Info);
                });
            }
            catch (OperationCanceledException)
            {
                // superseded
            }
        });
    }

    private void OnSessionEnding(object? sender, SessionEndingEventArgs e)
    {
        _logger.LogInformation("Windows session ending ({Reason}); notifying connected phone and exiting", e.Reason);
        try
        {
            _connectionManager.StopAsync(CancellationToken.None).Wait(TimeSpan.FromMilliseconds(1500));
        }
        catch (Exception ex)
        {
            _logger.LogDebug(ex, "Error stopping ConnectionManager during Windows session ending");
        }
        PostToWpf(ExitApplication);
    }

    private void ExitApplication()
    {
        _logger.LogInformation("Exit requested from tray menu");
        _notifyIcon.Visible = false;
        _mainWindow.ForceClose();
        _settingsWindow.ForceClose();
        _qrPairingWindow.ForceClose();
        Application.Current?.Shutdown();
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

    private static void PostToWpf(Action action)
    {
        var disp = Application.Current?.Dispatcher;
        if (disp is null || disp.HasShutdownStarted) return;
        if (disp.CheckAccess())
        {
            action();
        }
        else
        {
            disp.BeginInvoke(action);
        }
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;

        SystemEvents.SessionEnding -= OnSessionEnding;
        SystemEvents.UserPreferenceChanged -= OnUserPreferenceChanged;
        _connectionManager.StatusChanged -= OnConnectionStatusChanged;
        _connectionManager.WaitingPeersChanged -= OnWaitingPeersChanged;
        _orchestrator.SettingsChanged -= OnOrchestratorChanged;
        _orchestrator.StatesChanged -= OnOrchestratorStatesChanged;
        _needsActionBalloonCts?.Cancel();
        _needsActionBalloonCts?.Dispose();

        _notifyIcon.Visible = false;
        _notifyIcon.Dispose();
        _menu.Dispose();
        TrayIconFactory.DisposeIconSet(_stateIcons);
    }
}
