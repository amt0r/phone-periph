using System.Diagnostics;
using System.Drawing;
using System.Runtime.InteropServices;
using Microsoft.Extensions.Logging;
using Microsoft.Win32;
using PhonePeriph.Agent.Config;
using PhonePeriph.Agent.Features;
using PhonePeriph.Agent.Session;
using PhonePeriph.Agent.SystemIntegration;
using PhonePeriph.Protocol;

namespace PhonePeriph.Agent.UI;

public sealed class TrayApplicationContext : ApplicationContext
{
    [DllImport("user32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool DestroyIcon(IntPtr hIcon);

    private readonly AgentPaths _paths;
    private readonly AgentConfigStore _configStore;
    private readonly AutostartManager _autostartManager;
    private readonly ConnectionManager _connectionManager;
    private readonly FeatureOrchestrator _orchestrator;
    private readonly LogForm _logForm;
    private readonly QrPairingForm _qrPairingForm;
    private readonly ILogger<TrayApplicationContext> _logger;
    private readonly SynchronizationContext? _uiSyncContext;

    private readonly NotifyIcon _notifyIcon;
    private readonly ContextMenuStrip _menu;
    private readonly ToolStripMenuItem _autostartItem;
    private readonly ToolStripMenuItem _switchPhoneItem;
    private readonly ToolStripMenuItem _allAudioToggleItem;
    private readonly ToolStripMenuItem _micToggleItem;
    private readonly ToolStripMenuItem _micStatusItem;
    private readonly ToolStripMenuItem _pcAudioToggleItem;
    private readonly ToolStripMenuItem _pcAudioStatusItem;
    private readonly ToolStripMenuItem _phoneAudioToggleItem;
    private readonly ToolStripMenuItem _phoneAudioStatusItem;
    private readonly Dictionary<ConnectionState, Icon> _stateIcons;
    private string _lastNeedsActionTipKey = string.Empty;
    private CancellationTokenSource? _needsActionBalloonCts;

    public TrayApplicationContext(
        AgentPaths paths,
        AgentConfigStore configStore,
        AutostartManager autostartManager,
        ConnectionManager connectionManager,
        FeatureOrchestrator orchestrator,
        LogForm logForm,
        QrPairingForm qrPairingForm,
        ILogger<TrayApplicationContext> logger)
    {
        _paths = paths;
        _configStore = configStore;
        _autostartManager = autostartManager;
        _connectionManager = connectionManager;
        _orchestrator = orchestrator;
        _logForm = logForm;
        _qrPairingForm = qrPairingForm;
        _logger = logger;
        _uiSyncContext = SynchronizationContext.Current;

        _stateIcons = new Dictionary<ConnectionState, Icon>
        {
            [ConnectionState.Idle] = CreateCircleIcon(Color.Gray),
            [ConnectionState.Connecting] = CreateCircleIcon(Color.Gold),
            [ConnectionState.Authenticating] = CreateCircleIcon(Color.DeepSkyBlue),
            [ConnectionState.Connected] = CreateCircleIcon(Color.LimeGreen),
            [ConnectionState.Reconnecting] = CreateCircleIcon(Color.OrangeRed),
        };

        var showLogItem = new ToolStripMenuItem("Show log & settings", null, (_, _) => ShowLogWindow());
        var pairQrItem = new ToolStripMenuItem("Pair Phone (QR)...", null, (_, _) => ShowQrPairingWindow());
        _switchPhoneItem = new ToolStripMenuItem("Switch phone") { Visible = false };
        _switchPhoneItem.Click += (_, _) =>
        {
            if (_switchPhoneItem.Tag is string targetId && !string.IsNullOrEmpty(targetId))
            {
                SwitchToWaitingPhone(targetId);
            }
        };

        _allAudioToggleItem = new ToolStripMenuItem("Enable All Audio", null, (_, _) => ToggleAllAudio());

        _micToggleItem = new ToolStripMenuItem("Mic", null, (_, _) => ToggleFeature(MicFeature.FeatureId));
        _micStatusItem = new ToolStripMenuItem("  Local: Off | Remote: Off") { Enabled = false };

        _pcAudioToggleItem = new ToolStripMenuItem("PC Audio", null, (_, _) => ToggleFeature(PcAudioFeature.FeatureId));
        _pcAudioStatusItem = new ToolStripMenuItem("  Local: Off | Remote: Off") { Enabled = false };

        _phoneAudioToggleItem = new ToolStripMenuItem("Phone Audio", null, (_, _) => ToggleFeature(PhoneAudioFeature.FeatureId));
        _phoneAudioStatusItem = new ToolStripMenuItem("  Local: Off | Remote: Off") { Enabled = false };

        var presetMenu = new ToolStripMenuItem("Quality Preset");
        presetMenu.DropDownItems.Add(new ToolStripMenuItem("Low Latency (10ms / 20ms JB)", null, (_, _) => ApplyPreset(SettingsPreset.LowLatency)));
        presetMenu.DropDownItems.Add(new ToolStripMenuItem("Balanced (Default)", null, (_, _) => ApplyPreset(SettingsPreset.Balanced)));
        presetMenu.DropDownItems.Add(new ToolStripMenuItem("High Quality (256kbps Opus)", null, (_, _) => ApplyPreset(SettingsPreset.HighQuality)));
        presetMenu.DropDownItems.Add(new ToolStripMenuItem("Lossless (PCM16)", null, (_, _) => ApplyPreset(SettingsPreset.LosslessPcm16)));

        var openConfigItem = new ToolStripMenuItem("Open config folder", null, (_, _) => OpenConfigFolder());
        _autostartItem = new ToolStripMenuItem("Autostart", null, (_, _) => ToggleAutostart())
        {
            Checked = _autostartManager.IsEnabled()
        };
        var exitItem = new ToolStripMenuItem("Exit", null, (_, _) => ExitApplication());

        _menu = new ContextMenuStrip();
        _menu.Items.AddRange(new ToolStripItem[]
        {
            showLogItem,
            pairQrItem,
            _switchPhoneItem,
            new ToolStripSeparator(),
            _allAudioToggleItem,
            new ToolStripSeparator(),
            _micToggleItem,
            _micStatusItem,
            _pcAudioToggleItem,
            _pcAudioStatusItem,
            _phoneAudioToggleItem,
            _phoneAudioStatusItem,
            new ToolStripSeparator(),
            presetMenu,
            new ToolStripSeparator(),
            openConfigItem,
            _autostartItem,
            new ToolStripSeparator(),
            exitItem
        });
        _menu.Opening += (_, _) =>
        {
            _autostartItem.Checked = _autostartManager.IsEnabled();
            RefreshFeatureMenuItems();
            RefreshSwitchPhoneMenuItem();
        };

        _notifyIcon = new NotifyIcon
        {
            Icon = _stateIcons[ConnectionState.Idle],
            Text = "PhonePeriph: Idle",
            ContextMenuStrip = _menu,
            Visible = true
        };
        _notifyIcon.DoubleClick += (_, _) => ShowLogWindow();

        _connectionManager.StatusChanged += OnConnectionStatusChanged;
        _connectionManager.WaitingPeersChanged += OnWaitingPeersChanged;
        _orchestrator.SettingsChanged += OnOrchestratorChanged;
        _orchestrator.StatesChanged += OnOrchestratorStatesChanged;
        SystemEvents.SessionEnding += OnSessionEnding;
        ApplyConnectionStatus(_connectionManager.Status);
        RefreshFeatureMenuItems();
        RefreshSwitchPhoneMenuItem();

        if (!string.IsNullOrEmpty(_configStore.FirstRunSecret))
        {
            _notifyIcon.ShowBalloonTip(
                timeout: 5000,
                tipTitle: "PhonePeriph Agent",
                tipText: "First-run secret generated. Open 'Show log & settings' to copy it.",
                tipIcon: ToolTipIcon.Info);
        }

        _logger.LogInformation("Tray icon initialized (autostart={Autostart})", _autostartItem.Checked);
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
                _logger.LogError(ex, "Failed toggling all audio features from tray");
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

    private void ApplyPreset(SettingsPreset preset)
    {
        _ = Task.Run(async () =>
        {
            try
            {
                await _orchestrator.ApplyPresetAsync(preset).ConfigureAwait(false);
            }
            catch (Exception ex)
            {
                _logger.LogError(ex, "Failed applying preset {Preset} from tray", preset);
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
                _logger.LogError(ex, "Failed switching to waiting phone '{DeviceId}'", targetDeviceId);
            }
        });
    }

    private void OnWaitingPeersChanged() => PostToUi(RefreshSwitchPhoneMenuItem);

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
            _switchPhoneItem.Text = $"Switch to {peer.DeviceName} ({peer.RemoteIp})";
            _switchPhoneItem.Tag = peer.DeviceId;
            _switchPhoneItem.Visible = true;
            return;
        }

        _switchPhoneItem.Text = $"Switch phone ({waiting.Count} waiting)";
        _switchPhoneItem.Tag = null;
        foreach (var peer in waiting)
        {
            var item = new ToolStripMenuItem($"{peer.DeviceName} ({peer.RemoteIp})");
            string peerId = peer.DeviceId;
            item.Click += (_, _) => SwitchToWaitingPhone(peerId);
            _switchPhoneItem.DropDownItems.Add(item);
        }
        _switchPhoneItem.Visible = true;
    }

    private void OnOrchestratorChanged(SettingsDocument _) => PostToUi(RefreshFeatureMenuItems);

    private void OnOrchestratorStatesChanged() => PostToUi(() =>
    {
        RefreshFeatureMenuItems();
        SchedulePhoneActionBalloonCheck();
    });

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
                PostToUi(() =>
                {
                    if (cts.IsCancellationRequested) return;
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
                        tipText: $"Tap the PhonePeriph notification on your phone to activate {string.Join(" & ", labels)}.",
                        tipIcon: ToolTipIcon.Info);
                });
            }
            catch (OperationCanceledException)
            {
                // superseded
            }
        });
    }

    private void PostToUi(Action action)
    {
        if (_uiSyncContext is not null)
        {
            _uiSyncContext.Post(_ => action(), null);
        }
        else
        {
            action();
        }
    }

    private void RefreshFeatureMenuItems()
    {
        var settings = _orchestrator.CurrentSettings;
        var local = _orchestrator.LocalStates;
        var remote = _orchestrator.RemoteStates;

        bool allEnabled = settings.MicEnabled && settings.PcAudioEnabled && settings.PhoneAudioEnabled;
        _allAudioToggleItem.Text = allEnabled ? "Disable All Audio" : "Enable All Audio";
        _allAudioToggleItem.Checked = allEnabled;

        _micToggleItem.Checked = settings.MicEnabled;
        _micStatusItem.Text = FormatMenuStatusLine(
            local.GetValueOrDefault(MicFeature.FeatureId, FeatureState.Off),
            remote.GetValueOrDefault(MicFeature.FeatureId, FeatureState.Off));

        _pcAudioToggleItem.Checked = settings.PcAudioEnabled;
        _pcAudioStatusItem.Text = FormatMenuStatusLine(
            local.GetValueOrDefault(PcAudioFeature.FeatureId, FeatureState.Off),
            remote.GetValueOrDefault(PcAudioFeature.FeatureId, FeatureState.Off));

        _phoneAudioToggleItem.Checked = settings.PhoneAudioEnabled;
        _phoneAudioStatusItem.Text = FormatMenuStatusLine(
            local.GetValueOrDefault(PhoneAudioFeature.FeatureId, FeatureState.Off),
            remote.GetValueOrDefault(PhoneAudioFeature.FeatureId, FeatureState.Off));
    }

    private static string FormatMenuStatusLine(FeatureState local, FeatureState remote) =>
        $"  Local: {local} | Remote: {remote}";

    private void ShowLogWindow()
    {
        if (!_logForm.Visible)
        {
            _logForm.Show();
        }

        if (_logForm.WindowState == FormWindowState.Minimized)
        {
            _logForm.WindowState = FormWindowState.Normal;
        }

        _logForm.Activate();
    }

    private void ShowQrPairingWindow()
    {
        if (!_qrPairingForm.Visible)
        {
            _qrPairingForm.Show();
        }
        if (_qrPairingForm.WindowState == FormWindowState.Minimized)
        {
            _qrPairingForm.WindowState = FormWindowState.Normal;
        }
        _qrPairingForm.Activate();
    }

    private void OpenConfigFolder()
    {
        try
        {
            Directory.CreateDirectory(_paths.AppDataDir);
            Process.Start(new ProcessStartInfo
            {
                FileName = _paths.AppDataDir,
                UseShellExecute = true
            });
            _logger.LogInformation("Opened config folder: {Path}", _paths.AppDataDir);
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Failed to open config folder: {Path}", _paths.AppDataDir);
        }
    }

    private void ToggleAutostart()
    {
        try
        {
            _autostartItem.Checked = _autostartManager.Toggle();
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Failed to toggle autostart");
        }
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
        PostToUi(ExitApplication);
    }

    private void ExitApplication()
    {
        _logger.LogInformation("Exit requested from tray menu");
        _notifyIcon.Visible = false;
        _logForm.ForceClose();
        ExitThread();
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing)
        {
            SystemEvents.SessionEnding -= OnSessionEnding;
            _connectionManager.StatusChanged -= OnConnectionStatusChanged;
            _connectionManager.WaitingPeersChanged -= OnWaitingPeersChanged;
            _orchestrator.SettingsChanged -= OnOrchestratorChanged;
            _orchestrator.StatesChanged -= OnOrchestratorStatesChanged;
            _needsActionBalloonCts?.Cancel();
            _needsActionBalloonCts?.Dispose();
            _notifyIcon.Visible = false;
            _notifyIcon.Dispose();
            _menu.Dispose();
            foreach (var icon in _stateIcons.Values)
            {
                var handle = icon.Handle;
                icon.Dispose();
                DestroyIcon(handle);
            }
            _stateIcons.Clear();
            if (!_logForm.IsDisposed)
            {
                _logForm.Dispose();
            }
            if (!_qrPairingForm.IsDisposed)
            {
                _qrPairingForm.Dispose();
            }
        }

        base.Dispose(disposing);
    }

    private void OnConnectionStatusChanged(ConnectionStatus status) =>
        PostToUi(() => ApplyConnectionStatus(status));

    private void ApplyConnectionStatus(ConnectionStatus status)
    {
        if (_stateIcons.TryGetValue(status.State, out var icon))
        {
            _notifyIcon.Icon = icon;
        }

        string transportTag = status.ResolverId ?? status.TransportId ?? "tcp";
        string text = status.State switch
        {
            ConnectionState.Idle => "PhonePeriph: Idle",
            ConnectionState.Connecting => "PhonePeriph: Discovering...",
            ConnectionState.Authenticating => $"PhonePeriph: Auth ({status.PhoneHost})",
            ConnectionState.Connected => status.RttStats?.LastMs is double rtt
                ? $"PhonePeriph: {status.PeerName} [{transportTag}] {rtt:F1}ms"
                : $"PhonePeriph: {status.PeerName} [{transportTag}]",
            ConnectionState.Reconnecting => $"PhonePeriph: Reconnecting ({status.PhoneHost ?? "auto"})",
            _ => "PhonePeriph"
        };

        _notifyIcon.Text = text.Length <= 63 ? text : text[..63];
        RefreshSwitchPhoneMenuItem();
    }

    private static Icon CreateCircleIcon(Color color)
    {
        using var bmp = new Bitmap(16, 16);
        using var g = Graphics.FromImage(bmp);
        g.SmoothingMode = System.Drawing.Drawing2D.SmoothingMode.AntiAlias;
        g.Clear(Color.Transparent);
        using var brush = new SolidBrush(color);
        using var pen = new Pen(Color.FromArgb(40, 40, 40), 1.2f);
        g.FillEllipse(brush, 2, 2, 12, 12);
        g.DrawEllipse(pen, 2, 2, 12, 12);
        IntPtr hIcon = bmp.GetHicon();
        return Icon.FromHandle(hIcon);
    }
}
