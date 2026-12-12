using System.Drawing;
using Microsoft.Extensions.Logging;
using PhonePeriph.Agent.Config;
using PhonePeriph.Agent.Features;
using PhonePeriph.Agent.Logging;
using PhonePeriph.Agent.Session;

namespace PhonePeriph.Agent.UI;

public sealed class LogForm : Form
{
    private readonly LogBuffer _logBuffer;
    private readonly AgentConfigStore _configStore;
    private readonly ConnectionManager _connectionManager;
    private readonly IFeatureRegistry _featureRegistry;
    private readonly MicFeature _micFeature;
    private readonly PcAudioFeature _pcAudioFeature;
    private readonly PhoneAudioFeature _phoneAudioFeature;
    private readonly ILogger<LogForm> _logger;

    private readonly Label _statusLabel;
    private readonly Label _featuresLabel;
    private readonly TextBox _logBox;
    private Panel? _secretPanel;
    private Button? _copySecretButton;
    private bool _allowClose;

    public LogForm(
        LogBuffer logBuffer,
        AgentConfigStore configStore,
        ConnectionManager connectionManager,
        IFeatureRegistry featureRegistry,
        MicFeature micFeature,
        PcAudioFeature pcAudioFeature,
        PhoneAudioFeature phoneAudioFeature,
        ILogger<LogForm> logger)
    {
        _logBuffer = logBuffer;
        _configStore = configStore;
        _connectionManager = connectionManager;
        _featureRegistry = featureRegistry;
        _micFeature = micFeature;
        _pcAudioFeature = pcAudioFeature;
        _phoneAudioFeature = phoneAudioFeature;
        _logger = logger;

        Text = "PhonePeriph Agent — Log & State";
        Size = new Size(860, 560);
        MinimumSize = new Size(640, 400);
        StartPosition = FormStartPosition.CenterScreen;

        var topPanel = new Panel
        {
            Dock = DockStyle.Top,
            AutoSize = true,
            Padding = new Padding(8)
        };

        var stack = new FlowLayoutPanel
        {
            Dock = DockStyle.Top,
            FlowDirection = FlowDirection.TopDown,
            WrapContents = false,
            AutoSize = true
        };

        _statusLabel = new Label
        {
            AutoSize = true,
            Font = new Font("Segoe UI", 9.5f, FontStyle.Bold),
            Text = "Loading config..."
        };

        _featuresLabel = new Label
        {
            AutoSize = true,
            Font = new Font("Segoe UI", 9f),
            Text = "Features: (loading)"
        };

        stack.Controls.Add(_statusLabel);
        stack.Controls.Add(_featuresLabel);

        var controlsBar = new FlowLayoutPanel
        {
            AutoSize = true,
            FlowDirection = FlowDirection.LeftToRight,
            WrapContents = false,
            Margin = new Padding(0, 4, 0, 2)
        };
        var startMicButton = new Button { Text = "Start Mic", AutoSize = true };
        startMicButton.Click += async (_, _) => await _micFeature.RequestStartMicAsync();
        var stopMicButton = new Button { Text = "Stop Mic", AutoSize = true };
        stopMicButton.Click += async (_, _) => await _micFeature.RequestStopMicAsync();
        var startPcAudioButton = new Button { Text = "Start PC Audio", AutoSize = true };
        startPcAudioButton.Click += async (_, _) => await _pcAudioFeature.RequestStartPcAudioAsync();
        var stopPcAudioButton = new Button { Text = "Stop PC Audio", AutoSize = true };
        stopPcAudioButton.Click += async (_, _) => await _pcAudioFeature.RequestStopPcAudioAsync();
        var startPhoneAudioButton = new Button { Text = "Start Phone Audio", AutoSize = true };
        startPhoneAudioButton.Click += async (_, _) => await _phoneAudioFeature.RequestStartPhoneAudioAsync();
        var stopPhoneAudioButton = new Button { Text = "Stop Phone Audio", AutoSize = true };
        stopPhoneAudioButton.Click += async (_, _) => await _phoneAudioFeature.RequestStopPhoneAudioAsync();
        controlsBar.Controls.Add(startMicButton);
        controlsBar.Controls.Add(stopMicButton);
        controlsBar.Controls.Add(startPcAudioButton);
        controlsBar.Controls.Add(stopPcAudioButton);
        controlsBar.Controls.Add(startPhoneAudioButton);
        controlsBar.Controls.Add(stopPhoneAudioButton);
        stack.Controls.Add(controlsBar);

        if (!string.IsNullOrEmpty(_configStore.FirstRunSecret))
        {
            _secretPanel = BuildFirstRunSecretPanel(_configStore.FirstRunSecret);
            stack.Controls.Add(_secretPanel);
        }

        topPanel.Controls.Add(stack);

        _logBox = new TextBox
        {
            Dock = DockStyle.Fill,
            Multiline = true,
            ReadOnly = true,
            ScrollBars = ScrollBars.Both,
            WordWrap = false,
            Font = new Font("Consolas", 9.5f),
            BackColor = Color.FromArgb(20, 20, 20),
            ForeColor = Color.FromArgb(220, 220, 220)
        };

        Controls.Add(_logBox);
        Controls.Add(topPanel);

        _logBuffer.LineAdded += OnLogLineAdded;
        _featureRegistry.FeatureStateChanged += OnFeatureStateChanged;
        _connectionManager.StatusChanged += OnConnectionStatusChanged;

        Load += async (_, _) => await RefreshHeaderAsync();
    }

    public void ForceClose()
    {
        _allowClose = true;
        Close();
    }

    protected override void OnFormClosing(FormClosingEventArgs e)
    {
        if (!_allowClose && e.CloseReason == CloseReason.UserClosing)
        {
            e.Cancel = true;
            Hide();
            return;
        }

        _logBuffer.LineAdded -= OnLogLineAdded;
        _featureRegistry.FeatureStateChanged -= OnFeatureStateChanged;
        _connectionManager.StatusChanged -= OnConnectionStatusChanged;
        base.OnFormClosing(e);
    }

    protected override void OnVisibleChanged(EventArgs e)
    {
        base.OnVisibleChanged(e);
        if (Visible)
        {
            LoadSnapshot();
            UpdateFeaturesLabel();
        }
    }

    private Panel BuildFirstRunSecretPanel(string secret)
    {
        var panel = new FlowLayoutPanel
        {
            AutoSize = true,
            FlowDirection = FlowDirection.LeftToRight,
            WrapContents = false,
            Margin = new Padding(0, 6, 0, 2),
            BackColor = Color.FromArgb(255, 248, 220),
            Padding = new Padding(6)
        };

        var label = new Label
        {
            AutoSize = true,
            Text = "First-run Secret (copy now — shown once):",
            Font = new Font("Segoe UI", 9f, FontStyle.Bold),
            Anchor = AnchorStyles.Left,
            Margin = new Padding(0, 5, 6, 0)
        };

        var secretBox = new TextBox
        {
            Text = secret,
            ReadOnly = true,
            Width = 340,
            Font = new Font("Consolas", 9.5f)
        };

        _copySecretButton = new Button
        {
            Text = "Copy",
            AutoSize = true
        };
        _copySecretButton.Click += (_, _) =>
        {
            Clipboard.SetText(secret);
            _copySecretButton.Text = "Copied!";
            _logger.LogInformation("First-run secret copied to clipboard");
        };

        panel.Controls.Add(label);
        panel.Controls.Add(secretBox);
        panel.Controls.Add(_copySecretButton);
        return panel;
    }

    private async Task RefreshHeaderAsync()
    {
        try
        {
            var cfg = await _configStore.LoadOrCreateAsync();
            var st = _connectionManager.Status;
            var host = st.PhoneHost ?? (string.IsNullOrWhiteSpace(cfg.LastKnownHost)
                ? (string.IsNullOrWhiteSpace(cfg.PhoneHost) ? "(auto)" : cfg.PhoneHost)
                : cfg.LastKnownHost);
            var transport = st.ResolverId ?? st.TransportId ?? "none";
            _statusLabel.Text =
                $"State: {st.State} [{transport}]  |  Host: {host}  |  Name: {cfg.DeviceName}  |  Settings v{cfg.Settings.Version}";
            UpdateFeaturesLabel();
        }
        catch (Exception ex)
        {
            _statusLabel.Text = $"Config error: {ex.Message}";
        }
    }

    private void OnConnectionStatusChanged(ConnectionStatus status)
    {
        if (IsDisposed || !IsHandleCreated) return;
        if (InvokeRequired)
        {
            BeginInvoke(() => _ = RefreshHeaderAsync());
        }
        else
        {
            _ = RefreshHeaderAsync();
        }
    }

    private void LoadSnapshot()
    {
        var lines = _logBuffer.Snapshot();
        _logBox.Text = lines.Count == 0
            ? string.Empty
            : string.Join(Environment.NewLine, lines) + Environment.NewLine;
        _logBox.SelectionStart = _logBox.TextLength;
        _logBox.ScrollToCaret();
    }

    private void OnLogLineAdded(string line)
    {
        if (IsDisposed || !IsHandleCreated) return;

        if (InvokeRequired)
        {
            BeginInvoke(() => AppendLineToBox(line));
        }
        else
        {
            AppendLineToBox(line);
        }
    }

    private void AppendLineToBox(string line)
    {
        if (IsDisposed) return;
        _logBox.AppendText(line + Environment.NewLine);
    }

    private void OnFeatureStateChanged(string featureId, FeatureState state)
    {
        if (IsDisposed || !IsHandleCreated) return;

        if (InvokeRequired)
        {
            BeginInvoke(UpdateFeaturesLabel);
        }
        else
        {
            UpdateFeaturesLabel();
        }
    }

    private void UpdateFeaturesLabel()
    {
        var states = _featureRegistry.States;
        if (states.Count == 0)
        {
            _featuresLabel.Text = "Features: (none)";
            return;
        }

        var formatted = string.Join(", ", states.OrderBy(kv => kv.Key, StringComparer.Ordinal)
            .Select(kv => $"{kv.Key}={kv.Value}"));
        _featuresLabel.Text = $"Features: {formatted}";
    }
}
