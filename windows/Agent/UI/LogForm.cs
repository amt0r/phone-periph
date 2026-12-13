using System.Drawing;
using Microsoft.Extensions.Logging;
using PhonePeriph.Agent.Config;
using PhonePeriph.Agent.Features;
using PhonePeriph.Agent.Logging;
using PhonePeriph.Agent.Session;
using PhonePeriph.Agent.Transport;
using PhonePeriph.Protocol;

namespace PhonePeriph.Agent.UI;

public sealed class LogForm : Form
{
    private readonly LogBuffer _logBuffer;
    private readonly AgentConfigStore _configStore;
    private readonly ConnectionManager _connectionManager;
    private readonly FeatureOrchestrator _orchestrator;
    private readonly QrPairingForm _qrPairingForm;
    private readonly PcBleAdvertiser _bleAdvertiser;
    private readonly ILogger<LogForm> _logger;

    private readonly Label _statusLabel;
    private readonly Label _featuresLabel;
    private readonly Button _allAudioButton;
    private readonly CheckBox _micCheckBox;
    private readonly CheckBox _pcAudioCheckBox;
    private readonly CheckBox _phoneAudioCheckBox;
    private readonly ComboBox _micSourceCombo;
    private readonly NumericUpDown _micGainNumeric;
    private readonly NumericUpDown _mouseSensitivityNumeric;
    private readonly NumericUpDown _mouseDeadzoneNumeric;
    private readonly TextBox _logBox;
    private readonly Button _switchPhoneButton;
    private Panel? _secretPanel;
    private Button? _copySecretButton;
    private bool _allowClose;
    private bool _suppressUiEvents;

    public LogForm(
        LogBuffer logBuffer,
        AgentConfigStore configStore,
        ConnectionManager connectionManager,
        FeatureOrchestrator orchestrator,
        QrPairingForm qrPairingForm,
        PcBleAdvertiser bleAdvertiser,
        ILogger<LogForm> logger)
    {
        _logBuffer = logBuffer;
        _configStore = configStore;
        _connectionManager = connectionManager;
        _orchestrator = orchestrator;
        _qrPairingForm = qrPairingForm;
        _bleAdvertiser = bleAdvertiser;
        _logger = logger;

        Text = "PhonePeriph Agent — Log & Settings";
        Size = new Size(920, 600);
        MinimumSize = new Size(680, 420);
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

        var audioBar = new FlowLayoutPanel
        {
            AutoSize = true,
            FlowDirection = FlowDirection.LeftToRight,
            WrapContents = false,
            Margin = new Padding(0, 4, 0, 2)
        };

        _allAudioButton = new Button
        {
            Text = "Enable All Audio",
            AutoSize = true,
            Margin = new Padding(0, 1, 10, 0)
        };
        _allAudioButton.Click += (_, _) =>
        {
            var s = _orchestrator.CurrentSettings;
            bool enableAll = !(s.MicEnabled && s.PcAudioEnabled && s.PhoneAudioEnabled);
            _ = RunSettingsUpdateAsync(() => _orchestrator.SetAllAudioEnabledAsync(enableAll));
        };

        _micCheckBox = new CheckBox { Text = "Mic", AutoSize = true, Margin = new Padding(0, 4, 10, 0) };
        _micCheckBox.CheckedChanged += (_, _) =>
        {
            if (_suppressUiEvents) return;
            bool enabled = _micCheckBox.Checked;
            _ = RunSettingsUpdateAsync(() => _orchestrator.SetFeatureEnabledAsync(MicFeature.FeatureId, enabled));
        };

        _pcAudioCheckBox = new CheckBox { Text = "PC Audio", AutoSize = true, Margin = new Padding(0, 4, 10, 0) };
        _pcAudioCheckBox.CheckedChanged += (_, _) =>
        {
            if (_suppressUiEvents) return;
            bool enabled = _pcAudioCheckBox.Checked;
            _ = RunSettingsUpdateAsync(() => _orchestrator.SetFeatureEnabledAsync(PcAudioFeature.FeatureId, enabled));
        };

        _phoneAudioCheckBox = new CheckBox { Text = "Phone Audio", AutoSize = true, Margin = new Padding(0, 4, 14, 0) };
        _phoneAudioCheckBox.CheckedChanged += (_, _) =>
        {
            if (_suppressUiEvents) return;
            bool enabled = _phoneAudioCheckBox.Checked;
            _ = RunSettingsUpdateAsync(() => _orchestrator.SetFeatureEnabledAsync(PhoneAudioFeature.FeatureId, enabled));
        };

        var micSourceLabel = new Label { Text = "Mic Source:", AutoSize = true, Margin = new Padding(4, 5, 4, 0) };
        _micSourceCombo = new ComboBox
        {
            DropDownStyle = ComboBoxStyle.DropDownList,
            Width = 155
        };
        _micSourceCombo.Items.AddRange(["MIC", "VOICE_COMMUNICATION"]);
        _micSourceCombo.SelectedIndexChanged += (_, _) =>
        {
            if (_suppressUiEvents || _micSourceCombo.SelectedItem is not string src) return;
            _ = RunSettingsUpdateAsync(() => _orchestrator.SetMicSourceAsync(src));
        };

        var micGainLabel = new Label { Text = "Mic Gain:", AutoSize = true, Margin = new Padding(10, 5, 4, 0) };
        _micGainNumeric = new NumericUpDown
        {
            Minimum = 0.00m,
            Maximum = 4.00m,
            DecimalPlaces = 2,
            Increment = 0.10m,
            Width = 70
        };
        _micGainNumeric.ValueChanged += (_, _) =>
        {
            if (_suppressUiEvents) return;
            double gain = (double)_micGainNumeric.Value;
            _ = RunSettingsUpdateAsync(() => _orchestrator.SetMicGainAsync(gain));
        };

        audioBar.Controls.Add(_allAudioButton);
        audioBar.Controls.Add(_micCheckBox);
        audioBar.Controls.Add(_pcAudioCheckBox);
        audioBar.Controls.Add(_phoneAudioCheckBox);
        audioBar.Controls.Add(micSourceLabel);
        audioBar.Controls.Add(_micSourceCombo);
        audioBar.Controls.Add(micGainLabel);
        audioBar.Controls.Add(_micGainNumeric);
        stack.Controls.Add(audioBar);

        var mouseBar = new FlowLayoutPanel
        {
            AutoSize = true,
            FlowDirection = FlowDirection.LeftToRight,
            WrapContents = false,
            Margin = new Padding(0, 2, 0, 2)
        };

        var sensLabel = new Label { Text = "Mouse Sensitivity:", AutoSize = true, Margin = new Padding(0, 5, 4, 0) };
        _mouseSensitivityNumeric = new NumericUpDown
        {
            Minimum = 0.05m,
            Maximum = 20.00m,
            DecimalPlaces = 2,
            Increment = 0.10m,
            Width = 76
        };
        _mouseSensitivityNumeric.ValueChanged += (_, _) =>
        {
            if (_suppressUiEvents) return;
            double sens = (double)_mouseSensitivityNumeric.Value;
            _ = RunSettingsUpdateAsync(() => _orchestrator.SetMouseSensitivityAsync(sens));
        };

        var deadzoneLabel = new Label { Text = "Mouse Deadzone:", AutoSize = true, Margin = new Padding(12, 5, 4, 0) };
        _mouseDeadzoneNumeric = new NumericUpDown
        {
            Minimum = 0.000m,
            Maximum = 1.000m,
            DecimalPlaces = 3,
            Increment = 0.010m,
            Width = 76
        };
        _mouseDeadzoneNumeric.ValueChanged += (_, _) =>
        {
            if (_suppressUiEvents) return;
            double dz = (double)_mouseDeadzoneNumeric.Value;
            _ = RunSettingsUpdateAsync(() => _orchestrator.SetMouseDeadzoneAsync(dz));
        };

        var pairQrButton = new Button
        {
            Text = "Pair Phone (QR)",
            AutoSize = true,
            Margin = new Padding(16, 2, 0, 0)
        };
        pairQrButton.Click += (_, _) =>
        {
            if (!_qrPairingForm.Visible) _qrPairingForm.Show();
            if (_qrPairingForm.WindowState == FormWindowState.Minimized) _qrPairingForm.WindowState = FormWindowState.Normal;
            _qrPairingForm.Activate();
        };

        _switchPhoneButton = new Button
        {
            Text = "Switch phone",
            AutoSize = true,
            Visible = false,
            Margin = new Padding(8, 2, 0, 0)
        };
        _switchPhoneButton.Click += (_, _) =>
        {
            if (_switchPhoneButton.Tag is string targetDeviceId && !string.IsNullOrEmpty(targetDeviceId))
            {
                _ = Task.Run(async () =>
                {
                    try
                    {
                        await _connectionManager.SwitchToPeerAsync(targetDeviceId).ConfigureAwait(false);
                    }
                    catch (Exception ex)
                    {
                        _logger.LogError(ex, "Failed switching to waiting phone from LogForm");
                    }
                });
            }
        };

        mouseBar.Controls.Add(sensLabel);
        mouseBar.Controls.Add(_mouseSensitivityNumeric);
        mouseBar.Controls.Add(deadzoneLabel);
        mouseBar.Controls.Add(_mouseDeadzoneNumeric);
        mouseBar.Controls.Add(pairQrButton);
        mouseBar.Controls.Add(_switchPhoneButton);
        stack.Controls.Add(mouseBar);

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
        _connectionManager.StatusChanged += OnConnectionStatusChanged;
        _connectionManager.WaitingPeersChanged += OnWaitingPeersChanged;
        _orchestrator.SettingsChanged += OnSettingsChanged;
        _orchestrator.StatesChanged += OnOrchestratorStatesChanged;
        _bleAdvertiser.StatusChanged += OnBleStatusChanged;

        Load += async (_, _) =>
        {
            ApplySettingsToControls(_orchestrator.CurrentSettings);
            await RefreshHeaderAsync();
        };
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
        _connectionManager.StatusChanged -= OnConnectionStatusChanged;
        _connectionManager.WaitingPeersChanged -= OnWaitingPeersChanged;
        _orchestrator.SettingsChanged -= OnSettingsChanged;
        _orchestrator.StatesChanged -= OnOrchestratorStatesChanged;
        _bleAdvertiser.StatusChanged -= OnBleStatusChanged;
        base.OnFormClosing(e);
    }

    protected override void OnVisibleChanged(EventArgs e)
    {
        base.OnVisibleChanged(e);
        if (Visible)
        {
            LoadSnapshot();
            ApplySettingsToControls(_orchestrator.CurrentSettings);
            UpdateFeaturesLabel();
            _ = RefreshHeaderAsync();
        }
    }

    private async Task RunSettingsUpdateAsync(Func<Task> action)
    {
        try
        {
            await action().ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Failed updating setting from LogForm");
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
            var secTag = st.TlsProtocol is not null
                ? $"{st.TlsProtocol}{(st.UdpActive ? "+UDP" : "")}"
                : "unencrypted";
            var settings = _orchestrator.CurrentSettings;
            string shortBy = string.IsNullOrWhiteSpace(settings.UpdatedBy)
                ? "none"
                : (settings.UpdatedBy.Length <= 12 ? settings.UpdatedBy : settings.UpdatedBy[..12]);
            string peerTag = st.State == ConnectionState.Connected && !string.IsNullOrWhiteSpace(st.PeerName)
                ? $"  |  Peer: {st.PeerName}"
                : string.Empty;
            _statusLabel.Text =
                $"State: {st.State} [{transport}/{secTag}]{peerTag}  |  BLE: {_bleAdvertiser.StatusSummary}  |  Host: {host}  |  Name: {cfg.DeviceName}  |  Settings v{settings.Version} (by {shortBy})";
            UpdateFeaturesLabel();
            RefreshSwitchPhoneButton();
        }
        catch (Exception ex)
        {
            _statusLabel.Text = $"Config error: {ex.Message}";
        }
    }

    private void OnWaitingPeersChanged() => RunOnUi(RefreshSwitchPhoneButton);

    private void RefreshSwitchPhoneButton()
    {
        var st = _connectionManager.Status;
        var waiting = _connectionManager.WaitingPeers;
        if (st.State == ConnectionState.Connected && waiting.Count > 0)
        {
            var next = waiting[0];
            _switchPhoneButton.Text = $"Switch to {next.DeviceName}";
            _switchPhoneButton.Tag = next.DeviceId;
            _switchPhoneButton.Visible = true;
        }
        else
        {
            _switchPhoneButton.Visible = false;
            _switchPhoneButton.Tag = null;
        }
    }

    private void OnConnectionStatusChanged(ConnectionStatus status) =>
        RunOnUi(() => _ = RefreshHeaderAsync());

    private void OnBleStatusChanged(string statusSummary) =>
        RunOnUi(() => _ = RefreshHeaderAsync());

    private void OnSettingsChanged(SettingsDocument settings) =>
        RunOnUi(() =>
        {
            ApplySettingsToControls(settings);
            _ = RefreshHeaderAsync();
        });

    private void OnOrchestratorStatesChanged() =>
        RunOnUi(UpdateFeaturesLabel);

    private void RunOnUi(Action action)
    {
        if (IsDisposed || !IsHandleCreated) return;
        if (InvokeRequired)
        {
            BeginInvoke(action);
        }
        else
        {
            action();
        }
    }

    private void ApplySettingsToControls(SettingsDocument settings)
    {
        _suppressUiEvents = true;
        try
        {
            bool allEnabled = settings.MicEnabled && settings.PcAudioEnabled && settings.PhoneAudioEnabled;
            _allAudioButton.Text = allEnabled ? "Disable All Audio" : "Enable All Audio";
            _micCheckBox.Checked = settings.MicEnabled;
            _pcAudioCheckBox.Checked = settings.PcAudioEnabled;
            _phoneAudioCheckBox.Checked = settings.PhoneAudioEnabled;

            int idx = _micSourceCombo.Items.IndexOf(settings.MicSource);
            _micSourceCombo.SelectedIndex = idx >= 0 ? idx : 0;

            _micGainNumeric.Value = ClampDecimal((decimal)settings.MicGain, _micGainNumeric.Minimum, _micGainNumeric.Maximum);
            _mouseSensitivityNumeric.Value = ClampDecimal((decimal)settings.MouseSensitivity, _mouseSensitivityNumeric.Minimum, _mouseSensitivityNumeric.Maximum);
            _mouseDeadzoneNumeric.Value = ClampDecimal((decimal)settings.MouseDeadzone, _mouseDeadzoneNumeric.Minimum, _mouseDeadzoneNumeric.Maximum);
        }
        finally
        {
            _suppressUiEvents = false;
        }
    }

    private static decimal ClampDecimal(decimal val, decimal min, decimal max) =>
        val < min ? min : (val > max ? max : val);

    private void LoadSnapshot()
    {
        var lines = _logBuffer.Snapshot();
        _logBox.Text = lines.Count == 0
            ? string.Empty
            : string.Join(Environment.NewLine, lines) + Environment.NewLine;
        _logBox.SelectionStart = _logBox.TextLength;
        _logBox.ScrollToCaret();
    }

    private void OnLogLineAdded(string line) =>
        RunOnUi(() => AppendLineToBox(line));

    private void AppendLineToBox(string line)
    {
        if (IsDisposed) return;
        _logBox.AppendText(line + Environment.NewLine);
    }

    private void UpdateFeaturesLabel()
    {
        var local = _orchestrator.LocalStates;
        var remote = _orchestrator.RemoteStates;
        var parts = FeatureOrchestrator.ReportedFeatures.Select(id =>
        {
            var l = local.GetValueOrDefault(id, FeatureState.Off);
            var r = remote.GetValueOrDefault(id, FeatureState.Off);
            return $"{id}: L={l}/R={r}";
        });
        _featuresLabel.Text = $"Features: {string.Join("  |  ", parts)}";
    }
}
