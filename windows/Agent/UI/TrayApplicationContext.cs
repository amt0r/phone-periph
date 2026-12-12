using System.Diagnostics;
using System.Drawing;
using System.Runtime.InteropServices;
using Microsoft.Extensions.Logging;
using PhonePeriph.Agent.Config;
using PhonePeriph.Agent.Features;
using PhonePeriph.Agent.Session;
using PhonePeriph.Agent.SystemIntegration;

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
    private readonly MicFeature _micFeature;
    private readonly PcAudioFeature _pcAudioFeature;
    private readonly PhoneAudioFeature _phoneAudioFeature;
    private readonly LogForm _logForm;
    private readonly ILogger<TrayApplicationContext> _logger;
    private readonly SynchronizationContext? _uiSyncContext;

    private readonly NotifyIcon _notifyIcon;
    private readonly ContextMenuStrip _menu;
    private readonly ToolStripMenuItem _autostartItem;
    private readonly Dictionary<ConnectionState, Icon> _stateIcons;

    public TrayApplicationContext(
        AgentPaths paths,
        AgentConfigStore configStore,
        AutostartManager autostartManager,
        ConnectionManager connectionManager,
        MicFeature micFeature,
        PcAudioFeature pcAudioFeature,
        PhoneAudioFeature phoneAudioFeature,
        LogForm logForm,
        ILogger<TrayApplicationContext> logger)
    {
        _paths = paths;
        _configStore = configStore;
        _autostartManager = autostartManager;
        _connectionManager = connectionManager;
        _micFeature = micFeature;
        _pcAudioFeature = pcAudioFeature;
        _phoneAudioFeature = phoneAudioFeature;
        _logForm = logForm;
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

        var showLogItem = new ToolStripMenuItem("Show log", null, (_, _) => ShowLogWindow());
        var startMicItem = new ToolStripMenuItem("Start Mic", null, async (_, _) => await _micFeature.RequestStartMicAsync());
        var stopMicItem = new ToolStripMenuItem("Stop Mic", null, async (_, _) => await _micFeature.RequestStopMicAsync());
        var startPcAudioItem = new ToolStripMenuItem("Start PC Audio", null, async (_, _) => await _pcAudioFeature.RequestStartPcAudioAsync());
        var stopPcAudioItem = new ToolStripMenuItem("Stop PC Audio", null, async (_, _) => await _pcAudioFeature.RequestStopPcAudioAsync());
        var startPhoneAudioItem = new ToolStripMenuItem("Start Phone Audio", null, async (_, _) => await _phoneAudioFeature.RequestStartPhoneAudioAsync());
        var stopPhoneAudioItem = new ToolStripMenuItem("Stop Phone Audio", null, async (_, _) => await _phoneAudioFeature.RequestStopPhoneAudioAsync());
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
            new ToolStripSeparator(),
            startMicItem,
            stopMicItem,
            new ToolStripSeparator(),
            startPcAudioItem,
            stopPcAudioItem,
            new ToolStripSeparator(),
            startPhoneAudioItem,
            stopPhoneAudioItem,
            new ToolStripSeparator(),
            openConfigItem,
            _autostartItem,
            new ToolStripSeparator(),
            exitItem
        });
        _menu.Opening += (_, _) => _autostartItem.Checked = _autostartManager.IsEnabled();

        _notifyIcon = new NotifyIcon
        {
            Icon = _stateIcons[ConnectionState.Idle],
            Text = "PhonePeriph: Idle",
            ContextMenuStrip = _menu,
            Visible = true
        };
        _notifyIcon.DoubleClick += (_, _) => ShowLogWindow();

        _connectionManager.StatusChanged += OnConnectionStatusChanged;
        ApplyConnectionStatus(_connectionManager.Status);

        if (!string.IsNullOrEmpty(_configStore.FirstRunSecret))
        {
            _notifyIcon.ShowBalloonTip(
                timeout: 5000,
                tipTitle: "PhonePeriph Agent",
                tipText: "First-run secret generated. Open 'Show log' to copy it.",
                tipIcon: ToolTipIcon.Info);
        }

        _logger.LogInformation("Tray icon initialized (autostart={Autostart})", _autostartItem.Checked);
    }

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
            _connectionManager.StatusChanged -= OnConnectionStatusChanged;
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
        }

        base.Dispose(disposing);
    }

    private void OnConnectionStatusChanged(ConnectionStatus status)
    {
        if (_uiSyncContext is not null)
        {
            _uiSyncContext.Post(_ => ApplyConnectionStatus(status), null);
        }
        else
        {
            ApplyConnectionStatus(status);
        }
    }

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
