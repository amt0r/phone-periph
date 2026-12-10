using System.Diagnostics;
using System.Drawing;
using Microsoft.Extensions.Logging;
using PhonePeriph.Agent.Config;
using PhonePeriph.Agent.SystemIntegration;

namespace PhonePeriph.Agent.UI;

public sealed class TrayApplicationContext : ApplicationContext
{
    private readonly AgentPaths _paths;
    private readonly AgentConfigStore _configStore;
    private readonly AutostartManager _autostartManager;
    private readonly LogForm _logForm;
    private readonly ILogger<TrayApplicationContext> _logger;

    private readonly NotifyIcon _notifyIcon;
    private readonly ContextMenuStrip _menu;
    private readonly ToolStripMenuItem _autostartItem;

    public TrayApplicationContext(
        AgentPaths paths,
        AgentConfigStore configStore,
        AutostartManager autostartManager,
        LogForm logForm,
        ILogger<TrayApplicationContext> logger)
    {
        _paths = paths;
        _configStore = configStore;
        _autostartManager = autostartManager;
        _logForm = logForm;
        _logger = logger;

        var showLogItem = new ToolStripMenuItem("Show log", null, (_, _) => ShowLogWindow());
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
            openConfigItem,
            _autostartItem,
            new ToolStripSeparator(),
            exitItem
        });
        _menu.Opening += (_, _) => _autostartItem.Checked = _autostartManager.IsEnabled();

        _notifyIcon = new NotifyIcon
        {
            Icon = SystemIcons.Application,
            Text = "PhonePeriph Agent",
            ContextMenuStrip = _menu,
            Visible = true
        };
        _notifyIcon.DoubleClick += (_, _) => ShowLogWindow();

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
            _notifyIcon.Visible = false;
            _notifyIcon.Dispose();
            _menu.Dispose();
            if (!_logForm.IsDisposed)
            {
                _logForm.Dispose();
            }
        }

        base.Dispose(disposing);
    }
}
