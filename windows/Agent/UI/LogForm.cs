using System.Drawing;
using Microsoft.Extensions.Logging;
using PhonePeriph.Agent.Config;
using PhonePeriph.Agent.Features;
using PhonePeriph.Agent.Logging;
using PhonePeriph.Agent.Session;
using PhonePeriph.Protocol;

namespace PhonePeriph.Agent.UI;

public sealed class LogForm : Form
{
    private readonly LogBuffer _logBuffer;
    private readonly AgentConfigStore _configStore;
    private readonly ConnectionManager _connectionManager;
    private readonly FeatureOrchestrator _orchestrator;
    private readonly QrPairingForm _qrPairingForm;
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
    private readonly ComboBox _mousePollCombo;
    private readonly ComboBox _audioCodecCombo;
    private readonly ComboBox _frameDurationCombo;
    private readonly ComboBox _mediaTransportCombo;
    private readonly ComboBox _micBitrateCombo;
    private readonly ComboBox _audioBitrateCombo;
    private readonly NumericUpDown _jitterTargetNumeric;
    private readonly NumericUpDown _opusComplexityNumeric;
    private readonly CheckBox _opusFecCheckBox;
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
        ILogger<LogForm> logger)
    {
        _logBuffer = logBuffer;
        _configStore = configStore;
        _connectionManager = connectionManager;
        _orchestrator = orchestrator;
        _qrPairingForm = qrPairingForm;
        _logger = logger;

        Text = "PhonePeriph Agent — Log & Settings";
        Size = new Size(980, 660);
        MinimumSize = new Size(760, 480);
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

        var mousePollLabel = new Label { Text = "Mouse Poll (ms):", AutoSize = true, Margin = new Padding(12, 5, 4, 0) };
        _mousePollCombo = new ComboBox
        {
            DropDownStyle = ComboBoxStyle.DropDownList,
            Width = 64
        };
        _mousePollCombo.Items.AddRange([4, 8, 16]);
        _mousePollCombo.SelectedIndexChanged += (_, _) =>
        {
            if (_suppressUiEvents || _mousePollCombo.SelectedItem is not int ms) return;
            _ = RunSettingsUpdateAsync(() => _orchestrator.SetMousePollIntervalMsAsync(ms));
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
        mouseBar.Controls.Add(mousePollLabel);
        mouseBar.Controls.Add(_mousePollCombo);
        mouseBar.Controls.Add(pairQrButton);
        mouseBar.Controls.Add(_switchPhoneButton);
        stack.Controls.Add(mouseBar);

        var qualityPresetBar = new FlowLayoutPanel
        {
            AutoSize = true,
            FlowDirection = FlowDirection.LeftToRight,
            WrapContents = false,
            Margin = new Padding(0, 2, 0, 2)
        };

        var presetLabel = new Label { Text = "Presets:", AutoSize = true, Margin = new Padding(0, 5, 4, 0) };
        var lowLatBtn = new Button { Text = "Low Latency", AutoSize = true, Margin = new Padding(0, 1, 4, 0) };
        lowLatBtn.Click += (_, _) => _ = RunSettingsUpdateAsync(() => _orchestrator.ApplyPresetAsync(SettingsPreset.LowLatency));
        var balancedBtn = new Button { Text = "Balanced", AutoSize = true, Margin = new Padding(0, 1, 4, 0) };
        balancedBtn.Click += (_, _) => _ = RunSettingsUpdateAsync(() => _orchestrator.ApplyPresetAsync(SettingsPreset.Balanced));
        var hqBtn = new Button { Text = "High Quality", AutoSize = true, Margin = new Padding(0, 1, 4, 0) };
        hqBtn.Click += (_, _) => _ = RunSettingsUpdateAsync(() => _orchestrator.ApplyPresetAsync(SettingsPreset.HighQuality));
        var pcmBtn = new Button { Text = "Lossless PCM16", AutoSize = true, Margin = new Padding(0, 1, 10, 0) };
        pcmBtn.Click += (_, _) => _ = RunSettingsUpdateAsync(() => _orchestrator.ApplyPresetAsync(SettingsPreset.LosslessPcm16));

        var codecLabel = new Label { Text = "Codec:", AutoSize = true, Margin = new Padding(4, 5, 4, 0) };
        _audioCodecCombo = new ComboBox { DropDownStyle = ComboBoxStyle.DropDownList, Width = 72 };
        _audioCodecCombo.Items.AddRange(["opus", "pcm16"]);
        _audioCodecCombo.SelectedIndexChanged += (_, _) =>
        {
            if (_suppressUiEvents || _audioCodecCombo.SelectedItem is not string codec) return;
            _ = RunSettingsUpdateAsync(() => _orchestrator.SetAudioCodecAsync(codec));
        };

        var frameLabel = new Label { Text = "Frame:", AutoSize = true, Margin = new Padding(8, 5, 4, 0) };
        _frameDurationCombo = new ComboBox { DropDownStyle = ComboBoxStyle.DropDownList, Width = 72 };
        _frameDurationCombo.Items.AddRange(["10 ms", "20 ms", "40 ms"]);
        _frameDurationCombo.SelectedIndexChanged += (_, _) =>
        {
            if (_suppressUiEvents || _frameDurationCombo.SelectedItem is not string label) return;
            int ms = label.StartsWith("10", StringComparison.Ordinal) ? 10 : label.StartsWith("40", StringComparison.Ordinal) ? 40 : 20;
            _ = RunSettingsUpdateAsync(() => _orchestrator.SetAudioFrameDurationMsAsync(ms));
        };

        var mediaLabel = new Label { Text = "Media:", AutoSize = true, Margin = new Padding(8, 5, 4, 0) };
        _mediaTransportCombo = new ComboBox { DropDownStyle = ComboBoxStyle.DropDownList, Width = 66 };
        _mediaTransportCombo.Items.AddRange(["UDP", "TCP"]);
        _mediaTransportCombo.SelectedIndexChanged += (_, _) =>
        {
            if (_suppressUiEvents || _mediaTransportCombo.SelectedItem is not string mode) return;
            _ = RunSettingsUpdateAsync(() => _orchestrator.SetPreferUdpMediaAsync(string.Equals(mode, "UDP", StringComparison.Ordinal)));
        };

        qualityPresetBar.Controls.Add(presetLabel);
        qualityPresetBar.Controls.Add(lowLatBtn);
        qualityPresetBar.Controls.Add(balancedBtn);
        qualityPresetBar.Controls.Add(hqBtn);
        qualityPresetBar.Controls.Add(pcmBtn);
        qualityPresetBar.Controls.Add(codecLabel);
        qualityPresetBar.Controls.Add(_audioCodecCombo);
        qualityPresetBar.Controls.Add(frameLabel);
        qualityPresetBar.Controls.Add(_frameDurationCombo);
        qualityPresetBar.Controls.Add(mediaLabel);
        qualityPresetBar.Controls.Add(_mediaTransportCombo);
        stack.Controls.Add(qualityPresetBar);

        var audioTuningBar = new FlowLayoutPanel
        {
            AutoSize = true,
            FlowDirection = FlowDirection.LeftToRight,
            WrapContents = false,
            Margin = new Padding(0, 2, 0, 2)
        };

        var micBrLabel = new Label { Text = "Mic kbps:", AutoSize = true, Margin = new Padding(0, 5, 4, 0) };
        _micBitrateCombo = new ComboBox { DropDownStyle = ComboBoxStyle.DropDownList, Width = 64 };
        _micBitrateCombo.Items.AddRange([24, 32, 48, 64, 96, 128]);
        _micBitrateCombo.SelectedIndexChanged += (_, _) =>
        {
            if (_suppressUiEvents || _micBitrateCombo.SelectedItem is not int kbps) return;
            _ = RunSettingsUpdateAsync(() => _orchestrator.SetMicBitrateKbpsAsync(kbps));
        };

        var audioBrLabel = new Label { Text = "Audio kbps:", AutoSize = true, Margin = new Padding(10, 5, 4, 0) };
        _audioBitrateCombo = new ComboBox { DropDownStyle = ComboBoxStyle.DropDownList, Width = 68 };
        _audioBitrateCombo.Items.AddRange([64, 96, 128, 192, 256]);
        _audioBitrateCombo.SelectedIndexChanged += (_, _) =>
        {
            if (_suppressUiEvents || _audioBitrateCombo.SelectedItem is not int kbps) return;
            _ = RunSettingsUpdateAsync(() => _orchestrator.SetAudioBitrateKbpsAsync(kbps));
        };

        var jbLabel = new Label { Text = "Jitter (ms):", AutoSize = true, Margin = new Padding(10, 5, 4, 0) };
        _jitterTargetNumeric = new NumericUpDown
        {
            Minimum = SettingsDocument.MinJitterTargetMs,
            Maximum = SettingsDocument.MaxJitterTargetMs,
            Increment = 10,
            Width = 64
        };
        _jitterTargetNumeric.ValueChanged += (_, _) =>
        {
            if (_suppressUiEvents) return;
            int ms = (int)_jitterTargetNumeric.Value;
            _ = RunSettingsUpdateAsync(() => _orchestrator.SetJitterTargetMsAsync(ms));
        };

        var compLabel = new Label { Text = "Complexity:", AutoSize = true, Margin = new Padding(10, 5, 4, 0) };
        _opusComplexityNumeric = new NumericUpDown
        {
            Minimum = SettingsDocument.MinOpusComplexity,
            Maximum = SettingsDocument.MaxOpusComplexity,
            Increment = 1,
            Width = 54
        };
        _opusComplexityNumeric.ValueChanged += (_, _) =>
        {
            if (_suppressUiEvents) return;
            int comp = (int)_opusComplexityNumeric.Value;
            _ = RunSettingsUpdateAsync(() => _orchestrator.SetOpusComplexityAsync(comp));
        };

        _opusFecCheckBox = new CheckBox { Text = "Opus FEC", AutoSize = true, Margin = new Padding(10, 4, 0, 0) };
        _opusFecCheckBox.CheckedChanged += (_, _) =>
        {
            if (_suppressUiEvents) return;
            bool fec = _opusFecCheckBox.Checked;
            _ = RunSettingsUpdateAsync(() => _orchestrator.SetOpusFecAsync(fec));
        };

        audioTuningBar.Controls.Add(micBrLabel);
        audioTuningBar.Controls.Add(_micBitrateCombo);
        audioTuningBar.Controls.Add(audioBrLabel);
        audioTuningBar.Controls.Add(_audioBitrateCombo);
        audioTuningBar.Controls.Add(jbLabel);
        audioTuningBar.Controls.Add(_jitterTargetNumeric);
        audioTuningBar.Controls.Add(compLabel);
        audioTuningBar.Controls.Add(_opusComplexityNumeric);
        audioTuningBar.Controls.Add(_opusFecCheckBox);
        stack.Controls.Add(audioTuningBar);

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
                $"State: {st.State} [{transport}/{secTag}]{peerTag}  |  Host: {host}  |  Name: {cfg.DeviceName}  |  Settings v{settings.Version} (by {shortBy})";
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

            SelectComboValueOrClosest(_mousePollCombo, settings.MousePollIntervalMs);

            int codecIdx = _audioCodecCombo.Items.IndexOf(settings.AudioCodec);
            _audioCodecCombo.SelectedIndex = codecIdx >= 0 ? codecIdx : 0;

            string frameLabel = $"{settings.AudioFrameDurationMs} ms";
            int frameIdx = _frameDurationCombo.Items.IndexOf(frameLabel);
            _frameDurationCombo.SelectedIndex = frameIdx >= 0 ? frameIdx : 1;

            _mediaTransportCombo.SelectedIndex = settings.TransportPreferUdpMedia ? 0 : 1;

            SelectComboValueOrClosest(_micBitrateCombo, settings.MicBitrateKbps);
            SelectComboValueOrClosest(_audioBitrateCombo, settings.AudioBitrateKbps);
            _jitterTargetNumeric.Value = ClampDecimal(settings.JitterTargetMs, _jitterTargetNumeric.Minimum, _jitterTargetNumeric.Maximum);
            _opusComplexityNumeric.Value = ClampDecimal(settings.OpusComplexity, _opusComplexityNumeric.Minimum, _opusComplexityNumeric.Maximum);
            _opusFecCheckBox.Checked = settings.OpusFec;

            bool isOpus = string.Equals(settings.AudioCodec, AudioParams.CodecOpus, StringComparison.OrdinalIgnoreCase);
            _micBitrateCombo.Enabled = isOpus;
            _audioBitrateCombo.Enabled = isOpus;
            _opusComplexityNumeric.Enabled = isOpus;
            _opusFecCheckBox.Enabled = isOpus;
        }
        finally
        {
            _suppressUiEvents = false;
        }
    }

    private static void SelectComboValueOrClosest(ComboBox combo, int target)
    {
        int bestIdx = 0;
        int bestDiff = int.MaxValue;
        for (int i = 0; i < combo.Items.Count; i++)
        {
            if (combo.Items[i] is int val)
            {
                int diff = Math.Abs(val - target);
                if (diff < bestDiff)
                {
                    bestDiff = diff;
                    bestIdx = i;
                }
            }
        }
        combo.SelectedIndex = bestIdx;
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
