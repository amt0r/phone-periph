using System.ComponentModel;
using System.Diagnostics;
using System.Windows;
using System.Windows.Controls;
using Microsoft.Extensions.Logging;
using PhonePeriph.Agent.Audio;
using PhonePeriph.Agent.Config;
using PhonePeriph.Agent.Features;
using PhonePeriph.Agent.Logging;
using PhonePeriph.Agent.Session;
using PhonePeriph.Agent.SystemIntegration;
using PhonePeriph.Protocol;
using Wpf.Ui.Appearance;
using Wpf.Ui.Controls;

namespace PhonePeriph.Agent.UI;

public partial class SettingsWindow : FluentWindow
{
    private readonly AgentPaths _paths;
    private readonly AgentConfigStore _configStore;
    private readonly AutostartManager _autostartManager;
    private readonly ConnectionManager _connectionManager;
    private readonly FeatureOrchestrator _orchestrator;
    private readonly LogBuffer _logBuffer;
    private readonly IVirtualMicSink _vbCableSink;
    private readonly QrPairingWindow _qrPairingWindow;
    private readonly ILogger<SettingsWindow> _logger;

    private bool _allowClose;
    private bool _suppressUiEvents;
    private readonly List<string> _allLogs = [];

    public SettingsWindow(
        AgentPaths paths,
        AgentConfigStore configStore,
        AutostartManager autostartManager,
        ConnectionManager connectionManager,
        FeatureOrchestrator orchestrator,
        LogBuffer logBuffer,
        IEnumerable<IVirtualMicSink> virtualMicSinks,
        QrPairingWindow qrPairingWindow,
        ILogger<SettingsWindow> logger)
    {
        _paths = paths;
        _configStore = configStore;
        _autostartManager = autostartManager;
        _connectionManager = connectionManager;
        _orchestrator = orchestrator;
        _logBuffer = logBuffer;
        _vbCableSink = virtualMicSinks.FirstOrDefault(s => s.Id == "vb-cable")
            ?? throw new InvalidOperationException("VbCableSink is not registered.");
        _qrPairingWindow = qrPairingWindow;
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

        MicBitrateCombo.ItemsSource = new[] { 24, 32, 48, 64, 96, 128 };
        AudioBitrateCombo.ItemsSource = new[] { 64, 96, 128, 192, 256 };

        _logBuffer.LineAdded += OnLogLineAdded;
        _connectionManager.StatusChanged += OnConnectionStatusChanged;
        _orchestrator.SettingsChanged += OnSettingsChanged;
        _orchestrator.StatesChanged += OnOrchestratorStatesChanged;
        _configStore.ConfigChanged += OnConfigChanged;

        Loaded += async (_, _) => await RefreshAllAsync();
        IsVisibleChanged += (_, _) =>
        {
            if (IsVisible)
            {
                ReloadLogSnapshot();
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

        _logBuffer.LineAdded -= OnLogLineAdded;
        _connectionManager.StatusChanged -= OnConnectionStatusChanged;
        _orchestrator.SettingsChanged -= OnSettingsChanged;
        _orchestrator.StatesChanged -= OnOrchestratorStatesChanged;
        _configStore.ConfigChanged -= OnConfigChanged;
        base.OnClosing(e);
    }

    private void OnLogLineAdded(string line) => RunOnUi(() =>
    {
        _allLogs.Add(line);
        if (_allLogs.Count > 2000)
        {
            _allLogs.RemoveAt(0);
        }

        string filter = LogSearchBox.Text.Trim();
        if (string.IsNullOrEmpty(filter) || line.Contains(filter, StringComparison.OrdinalIgnoreCase))
        {
            LogBox.AppendText(line + Environment.NewLine);
            if (AutoScrollCheckBox.IsChecked == true)
            {
                LogBox.ScrollToEnd();
            }
        }
    });

    private void OnConnectionStatusChanged(ConnectionStatus status) => RunOnUi(() => _ = RefreshTelemetryAsync());
    private void OnSettingsChanged(SettingsDocument s) => RunOnUi(() => ApplySettingsToControls(s));
    private void OnOrchestratorStatesChanged() => RunOnUi(() => _ = RefreshTelemetryAsync());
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
            _suppressUiEvents = true;
            try
            {
                AutostartToggle.IsChecked = _autostartManager.IsEnabled();
                ConfigPathText.Text = _paths.AppDataDir;
                UseWavSinkToggle.IsChecked = cfg.UseWavFileSink;
                VirtualMicNameBox.Text = cfg.VirtualMicDeviceName;
                bool vbOk = _vbCableSink.IsAvailable();
                VbCableStatusText.Text = vbOk
                    ? $"Virtual cable detected ({cfg.VirtualMicDeviceName})"
                    : $"'{cfg.VirtualMicDeviceName}' not found; WAV mode records to {_paths.AppDataDir}\\mic-capture.wav";

                string pairedLabel = cfg.HasPairedPhone
                    ? $"Paired phone: {(string.IsNullOrWhiteSpace(cfg.LastPairedDeviceName) ? "Phone" : cfg.LastPairedDeviceName)}"
                    : "No phone paired yet";
                DeviceInfoText.Text = $"PC Name: {cfg.DeviceName}   •   {pairedLabel}";
            }
            finally
            {
                _suppressUiEvents = false;
            }

            ApplySettingsToControls(_orchestrator.CurrentSettings);
            await RefreshTelemetryAsync();
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Failed refreshing SettingsWindow");
        }
    }

    private async Task RefreshTelemetryAsync()
    {
        try
        {
            var cfg = await _configStore.LoadOrCreateAsync();
            var st = _connectionManager.Status;
            var host = st.PhoneHost ?? (string.IsNullOrWhiteSpace(cfg.LastKnownHost) ? "(auto)" : cfg.LastKnownHost);
            var transport = st.ResolverId ?? st.TransportId ?? "none";
            var secTag = st.TlsProtocol is not null ? $"{st.TlsProtocol}{(st.UdpActive ? "+UDP" : "")}" : "idle";
            var s = _orchestrator.CurrentSettings;
            string rtt = st.RttStats?.LastMs is double ms ? $"{ms:F1} ms" : "--";

            var featSummary = string.Join(" | ", FeatureOrchestrator.ReportedFeatures.Select(id =>
            {
                var l = _orchestrator.LocalStates.GetValueOrDefault(id, FeatureState.Off);
                var r = _orchestrator.RemoteStates.GetValueOrDefault(id, FeatureState.Off);
                return $"{id}:{l.Status}/{r.Status}";
            }));

            TelemetrySummaryText.Text =
                $"State: {st.State} [{transport}/{secTag}]   Host: {host}   RTT: {rtt}   Settings v{s.Version}\n" +
                $"Features (L/R): {featSummary}";
        }
        catch (Exception ex)
        {
            TelemetrySummaryText.Text = $"Telemetry error: {ex.Message}";
        }
    }

    private void ApplySettingsToControls(SettingsDocument s)
    {
        _suppressUiEvents = true;
        try
        {
            MicSourceCombo.SelectedIndex = string.Equals(s.MicSource, "VOICE_COMMUNICATION", StringComparison.Ordinal) ? 1 : 0;
            MicGainSlider.Value = Math.Clamp(s.MicGain, MicGainSlider.Minimum, MicGainSlider.Maximum);
            MicGainValueText.Text = $"{MicGainSlider.Value:F1}x";

            MouseSensSlider.Value = Math.Clamp(s.MouseSensitivity, MouseSensSlider.Minimum, MouseSensSlider.Maximum);
            MouseSensValueText.Text = $"{MouseSensSlider.Value:F1}";

            MouseDeadzoneSlider.Value = Math.Clamp(s.MouseDeadzone, MouseDeadzoneSlider.Minimum, MouseDeadzoneSlider.Maximum);
            MouseDeadzoneValueText.Text = $"{MouseDeadzoneSlider.Value:F2}";

            bool isOpus = string.Equals(s.AudioCodec, AudioParams.CodecOpus, StringComparison.OrdinalIgnoreCase);
            CodecCombo.SelectedIndex = isOpus ? 0 : 1;

            FrameDurationCombo.SelectedIndex = s.AudioFrameDurationMs switch
            {
                10 => 0,
                40 => 2,
                _ => 1
            };

            MediaTransportCombo.SelectedIndex = s.TransportPreferUdpMedia ? 0 : 1;

            SelectClosestInt(MicBitrateCombo, s.MicBitrateKbps);
            SelectClosestInt(AudioBitrateCombo, s.AudioBitrateKbps);

            JitterTargetSlider.Value = Math.Clamp(s.JitterTargetMs, JitterTargetSlider.Minimum, JitterTargetSlider.Maximum);
            JitterTargetValueText.Text = $"{(int)JitterTargetSlider.Value} ms";

            OpusComplexitySlider.Value = Math.Clamp(s.OpusComplexity, OpusComplexitySlider.Minimum, OpusComplexitySlider.Maximum);
            OpusComplexityValueText.Text = $"{(int)OpusComplexitySlider.Value}";

            OpusFecToggle.IsChecked = s.OpusFec;
            MousePollCombo.SelectedIndex = s.MousePollIntervalMs switch
            {
                <= 4 => 0,
                >= 16 => 2,
                _ => 1
            };

            MicBitrateCombo.IsEnabled = isOpus;
            AudioBitrateCombo.IsEnabled = isOpus;
            OpusComplexitySlider.IsEnabled = isOpus;
            OpusFecToggle.IsEnabled = isOpus;
        }
        finally
        {
            _suppressUiEvents = false;
        }
    }

    private void ReloadLogSnapshot()
    {
        _allLogs.Clear();
        _allLogs.AddRange(_logBuffer.Snapshot());
        RenderFilteredLogs();
    }

    private void RenderFilteredLogs()
    {
        string filter = LogSearchBox.Text.Trim();
        IEnumerable<string> lines = string.IsNullOrEmpty(filter)
            ? _allLogs
            : _allLogs.Where(l => l.Contains(filter, StringComparison.OrdinalIgnoreCase));
        LogBox.Text = string.Join(Environment.NewLine, lines);
        if (AutoScrollCheckBox.IsChecked == true)
        {
            LogBox.ScrollToEnd();
        }
    }

    private static void SelectClosestInt(ComboBox combo, int target)
    {
        if (combo.ItemsSource is not IEnumerable<int> values) return;
        int best = values.OrderBy(v => Math.Abs(v - target)).FirstOrDefault();
        combo.SelectedItem = best;
    }

    private async Task RunSettingsUpdateAsync(Func<Task> action)
    {
        try
        {
            await action().ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Failed updating setting from SettingsWindow");
        }
    }

    private void AutostartToggle_Changed(object sender, RoutedEventArgs e)
    {
        if (_suppressUiEvents) return;
        try
        {
            _autostartManager.SetEnabled(AutostartToggle.IsChecked == true);
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Failed updating autostart");
        }
    }

    private void ShowQrButton_Click(object sender, RoutedEventArgs e)
    {
        if (!_qrPairingWindow.IsVisible) _qrPairingWindow.Show();
        if (_qrPairingWindow.WindowState == WindowState.Minimized) _qrPairingWindow.WindowState = WindowState.Normal;
        _qrPairingWindow.Activate();
    }

    private async void RegenerateSecretButton_Click(object sender, RoutedEventArgs e)
    {
        var confirm = System.Windows.MessageBox.Show(
            this,
            "Regenerating the pairing secret disconnects any currently paired phone until you scan the new QR code. Continue?",
            "Regenerate Secret",
            System.Windows.MessageBoxButton.YesNo,
            System.Windows.MessageBoxImage.Warning);
        if (confirm != System.Windows.MessageBoxResult.Yes) return;

        await _configStore.RegenerateSecretAsync();
        ShowQrButton_Click(sender, e);
    }

    private void OpenConfigFolderButton_Click(object sender, RoutedEventArgs e) => OpenDirectory(_paths.AppDataDir);

    private void OpenLogsFolderButton_Click(object sender, RoutedEventArgs e) => OpenDirectory(_paths.LogsDir);

    private void OpenDirectory(string dir)
    {
        try
        {
            Directory.CreateDirectory(dir);
            Process.Start(new ProcessStartInfo { FileName = dir, UseShellExecute = true });
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Failed opening directory {Dir}", dir);
        }
    }

    private void LowLatencyPreset_Click(object sender, RoutedEventArgs e) =>
        _ = RunSettingsUpdateAsync(() => _orchestrator.ApplyPresetAsync(SettingsPreset.LowLatency));

    private void BalancedPreset_Click(object sender, RoutedEventArgs e) =>
        _ = RunSettingsUpdateAsync(() => _orchestrator.ApplyPresetAsync(SettingsPreset.Balanced));

    private void HighQualityPreset_Click(object sender, RoutedEventArgs e) =>
        _ = RunSettingsUpdateAsync(() => _orchestrator.ApplyPresetAsync(SettingsPreset.HighQuality));

    private void LosslessPreset_Click(object sender, RoutedEventArgs e) =>
        _ = RunSettingsUpdateAsync(() => _orchestrator.ApplyPresetAsync(SettingsPreset.LosslessPcm16));

    private void MicSourceCombo_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_suppressUiEvents || MicSourceCombo.SelectedItem is not ComboBoxItem item) return;
        string src = item.Content?.ToString() ?? "MIC";
        _ = RunSettingsUpdateAsync(() => _orchestrator.SetMicSourceAsync(src));
    }

    private void MicGainSlider_ValueChanged(object sender, RoutedPropertyChangedEventArgs<double> e)
    {
        if (MicGainValueText is not null) MicGainValueText.Text = $"{e.NewValue:F1}x";
        if (_suppressUiEvents) return;
        double gain = Math.Round(e.NewValue, 2);
        _ = RunSettingsUpdateAsync(() => _orchestrator.SetMicGainAsync(gain));
    }

    private async void UseWavSinkToggle_Changed(object sender, RoutedEventArgs e)
    {
        if (_suppressUiEvents) return;
        await _configStore.SetVirtualMicSinkOptionsAsync(
            UseWavSinkToggle.IsChecked == true,
            VirtualMicNameBox.Text);
    }

    private async void SaveVirtualMicName_Click(object sender, RoutedEventArgs e)
    {
        await _configStore.SetVirtualMicSinkOptionsAsync(
            UseWavSinkToggle.IsChecked == true,
            VirtualMicNameBox.Text);
    }

    private void MouseSensSlider_ValueChanged(object sender, RoutedPropertyChangedEventArgs<double> e)
    {
        if (MouseSensValueText is not null) MouseSensValueText.Text = $"{e.NewValue:F1}";
        if (_suppressUiEvents) return;
        double sens = Math.Round(e.NewValue, 2);
        _ = RunSettingsUpdateAsync(() => _orchestrator.SetMouseSensitivityAsync(sens));
    }

    private void MouseDeadzoneSlider_ValueChanged(object sender, RoutedPropertyChangedEventArgs<double> e)
    {
        if (MouseDeadzoneValueText is not null) MouseDeadzoneValueText.Text = $"{e.NewValue:F2}";
        if (_suppressUiEvents) return;
        double dz = Math.Round(e.NewValue, 3);
        _ = RunSettingsUpdateAsync(() => _orchestrator.SetMouseDeadzoneAsync(dz));
    }

    private void CodecCombo_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_suppressUiEvents || CodecCombo.SelectedItem is not ComboBoxItem item) return;
        string codec = item.Content?.ToString() ?? AudioParams.CodecOpus;
        _ = RunSettingsUpdateAsync(() => _orchestrator.SetAudioCodecAsync(codec));
    }

    private void FrameDurationCombo_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_suppressUiEvents || FrameDurationCombo.SelectedItem is not ComboBoxItem item) return;
        int ms = int.TryParse(item.Tag?.ToString(), out int parsed) ? parsed : 20;
        _ = RunSettingsUpdateAsync(() => _orchestrator.SetAudioFrameDurationMsAsync(ms));
    }

    private void MediaTransportCombo_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_suppressUiEvents) return;
        bool preferUdp = MediaTransportCombo.SelectedIndex == 0;
        _ = RunSettingsUpdateAsync(() => _orchestrator.SetPreferUdpMediaAsync(preferUdp));
    }

    private void MicBitrateCombo_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_suppressUiEvents || MicBitrateCombo.SelectedItem is not int kbps) return;
        _ = RunSettingsUpdateAsync(() => _orchestrator.SetMicBitrateKbpsAsync(kbps));
    }

    private void AudioBitrateCombo_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_suppressUiEvents || AudioBitrateCombo.SelectedItem is not int kbps) return;
        _ = RunSettingsUpdateAsync(() => _orchestrator.SetAudioBitrateKbpsAsync(kbps));
    }

    private void JitterTargetSlider_ValueChanged(object sender, RoutedPropertyChangedEventArgs<double> e)
    {
        int ms = (int)Math.Round(e.NewValue);
        if (JitterTargetValueText is not null) JitterTargetValueText.Text = $"{ms} ms";
        if (_suppressUiEvents) return;
        _ = RunSettingsUpdateAsync(() => _orchestrator.SetJitterTargetMsAsync(ms));
    }

    private void OpusComplexitySlider_ValueChanged(object sender, RoutedPropertyChangedEventArgs<double> e)
    {
        int comp = (int)Math.Round(e.NewValue);
        if (OpusComplexityValueText is not null) OpusComplexityValueText.Text = $"{comp}";
        if (_suppressUiEvents) return;
        _ = RunSettingsUpdateAsync(() => _orchestrator.SetOpusComplexityAsync(comp));
    }

    private void OpusFecToggle_Changed(object sender, RoutedEventArgs e)
    {
        if (_suppressUiEvents) return;
        bool fec = OpusFecToggle.IsChecked == true;
        _ = RunSettingsUpdateAsync(() => _orchestrator.SetOpusFecAsync(fec));
    }

    private void MousePollCombo_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_suppressUiEvents || MousePollCombo.SelectedItem is not ComboBoxItem item) return;
        int ms = int.TryParse(item.Tag?.ToString(), out int parsed) ? parsed : 8;
        _ = RunSettingsUpdateAsync(() => _orchestrator.SetMousePollIntervalMsAsync(ms));
    }

    private void LogSearchBox_TextChanged(object sender, TextChangedEventArgs e)
    {
        if (_suppressUiEvents || LogBox is null) return;
        RenderFilteredLogs();
    }

    private void CopyLogsButton_Click(object sender, RoutedEventArgs e)
    {
        if (_allLogs.Count > 0)
        {
            Clipboard.SetText(string.Join(Environment.NewLine, _allLogs));
        }
    }
}
