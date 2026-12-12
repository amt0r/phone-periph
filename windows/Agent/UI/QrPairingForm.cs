using System.Drawing;
using Microsoft.Extensions.Logging;
using PhonePeriph.Agent.Config;
using PhonePeriph.Agent.Security;
using PhonePeriph.Agent.Session;
using PhonePeriph.Protocol;
using QRCoder;

namespace PhonePeriph.Agent.UI;

public sealed class QrPairingForm : Form
{
    private readonly AgentConfigStore _configStore;
    private readonly TlsCertificateManager _certManager;
    private readonly ConnectionManager _connectionManager;
    private readonly ILogger<QrPairingForm> _logger;

    private readonly PictureBox _qrBox;
    private readonly Label _infoLabel;
    private readonly Label _statusLabel;
    private readonly TextBox _uriBox;
    private readonly Button _copyUriButton;
    private readonly Button _refreshButton;
    private readonly Button _regenSecretButton;

    public QrPairingForm(
        AgentConfigStore configStore,
        TlsCertificateManager certManager,
        ConnectionManager connectionManager,
        ILogger<QrPairingForm> logger)
    {
        _configStore = configStore;
        _certManager = certManager;
        _connectionManager = connectionManager;
        _logger = logger;

        Text = "PhonePeriph — Pair Phone (QR + TLS Pinning)";
        AutoScaleMode = AutoScaleMode.Dpi;
        ClientSize = new Size(540, 680);
        MinimumSize = new Size(460, 580);
        StartPosition = FormStartPosition.CenterScreen;
        FormBorderStyle = FormBorderStyle.Sizable;
        MaximizeBox = true;

        var layout = new TableLayoutPanel
        {
            Dock = DockStyle.Fill,
            Padding = new Padding(14),
            ColumnCount = 1,
            RowCount = 5
        };
        layout.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100f));
        layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        layout.RowStyles.Add(new RowStyle(SizeType.Percent, 100f));
        layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));

        _statusLabel = new Label
        {
            Dock = DockStyle.Fill,
            AutoSize = true,
            Font = new Font("Segoe UI", 9.5f, FontStyle.Bold),
            Text = "Loading pairing info...",
            Margin = new Padding(0, 0, 0, 8)
        };

        _qrBox = new PictureBox
        {
            Dock = DockStyle.Fill,
            SizeMode = PictureBoxSizeMode.Zoom,
            MinimumSize = new Size(280, 280),
            Padding = new Padding(8),
            BackColor = Color.White,
            BorderStyle = BorderStyle.FixedSingle,
            Margin = new Padding(0, 4, 0, 8)
        };

        _infoLabel = new Label
        {
            Dock = DockStyle.Fill,
            AutoSize = true,
            Font = new Font("Consolas", 8.5f),
            Margin = new Padding(0, 0, 0, 8)
        };

        _uriBox = new TextBox
        {
            Dock = DockStyle.Fill,
            ReadOnly = true,
            Font = new Font("Consolas", 8.5f),
            Margin = new Padding(0, 0, 0, 8)
        };

        var buttons = new FlowLayoutPanel
        {
            Dock = DockStyle.Fill,
            AutoSize = true,
            FlowDirection = FlowDirection.LeftToRight,
            WrapContents = true
        };

        void UpdateLabelMaxWidths()
        {
            int maxWidth = Math.Max(200, layout.ClientSize.Width - layout.Padding.Horizontal - 8);
            var max = new Size(maxWidth, 0);
            _statusLabel.MaximumSize = max;
            _infoLabel.MaximumSize = max;
        }
        layout.SizeChanged += (_, _) => UpdateLabelMaxWidths();
        layout.Layout += (_, _) => UpdateLabelMaxWidths();

        _copyUriButton = new Button { Text = "Copy Pairing URI", AutoSize = true };
        _copyUriButton.Click += (_, _) =>
        {
            if (!string.IsNullOrEmpty(_uriBox.Text))
            {
                Clipboard.SetText(_uriBox.Text);
                _copyUriButton.Text = "Copied!";
            }
        };

        _refreshButton = new Button { Text = "Refresh QR", AutoSize = true };
        _refreshButton.Click += async (_, _) => await RefreshQrAsync();

        _regenSecretButton = new Button { Text = "Regenerate Secret", AutoSize = true };
        _regenSecretButton.Click += async (_, _) =>
        {
            var confirm = MessageBox.Show(
                this,
                "Regenerating the secret disconnects any currently paired phone until you scan the new QR code. Continue?",
                "Regenerate Secret",
                MessageBoxButtons.YesNo,
                MessageBoxIcon.Warning);
            if (confirm == DialogResult.Yes)
            {
                await _configStore.RegenerateSecretAsync();
                await RefreshQrAsync();
            }
        };

        buttons.Controls.Add(_copyUriButton);
        buttons.Controls.Add(_refreshButton);
        buttons.Controls.Add(_regenSecretButton);

        layout.Controls.Add(_statusLabel, 0, 0);
        layout.Controls.Add(_qrBox, 0, 1);
        layout.Controls.Add(_infoLabel, 0, 2);
        layout.Controls.Add(_uriBox, 0, 3);
        layout.Controls.Add(buttons, 0, 4);
        Controls.Add(layout);

        _connectionManager.StatusChanged += OnConnectionStatusChanged;
        Load += async (_, _) =>
        {
            UpdateStatus(_connectionManager.Status);
            await RefreshQrAsync();
        };
    }

    protected override void OnFormClosing(FormClosingEventArgs e)
    {
        if (e.CloseReason == CloseReason.UserClosing)
        {
            e.Cancel = true;
            Hide();
            return;
        }
        _connectionManager.StatusChanged -= OnConnectionStatusChanged;
        _qrBox.Image?.Dispose();
        _qrBox.Image = null;
        base.OnFormClosing(e);
    }

    protected override void OnVisibleChanged(EventArgs e)
    {
        base.OnVisibleChanged(e);
        if (Visible)
        {
            _copyUriButton.Text = "Copy Pairing URI";
            UpdateStatus(_connectionManager.Status);
            _ = RefreshQrAsync();
        }
    }

    private void OnConnectionStatusChanged(ConnectionStatus status)
    {
        if (IsDisposed || !IsHandleCreated) return;
        if (InvokeRequired)
        {
            BeginInvoke(() => UpdateStatus(status));
        }
        else
        {
            UpdateStatus(status);
        }
    }

    private void UpdateStatus(ConnectionStatus status)
    {
        if (status.State == ConnectionState.Connected)
        {
            _statusLabel.ForeColor = Color.DarkGreen;
            _statusLabel.Text = $"Connected: {status.PeerName} via {status.ResolverId ?? status.TransportId} ({status.TlsProtocol ?? "TLS"})";
        }
        else
        {
            _statusLabel.ForeColor = Color.DarkBlue;
            _statusLabel.Text = $"Scan this QR in PhonePeriph app ({status.Detail ?? status.State.ToString()})";
        }
    }

    private async Task RefreshQrAsync()
    {
        try
        {
            var config = await _configStore.LoadOrCreateAsync();
            PairingPayload payload = _certManager.BuildPairingPayload(config);
            string uri = payload.ToUriString();

            using var qrGen = new QRCodeGenerator();
            using var qrData = qrGen.CreateQrCode(uri, QRCodeGenerator.ECCLevel.M);
            using var qrPng = new PngByteQRCode(qrData);
            byte[] pngBytes = qrPng.GetGraphic(pixelsPerModule: 8);

            using var ms = new MemoryStream(pngBytes);
            using var tempBmp = new Bitmap(ms);
            var finalBmp = new Bitmap(tempBmp);

            _qrBox.Image?.Dispose();
            _qrBox.Image = finalBmp;
            _uriBox.Text = uri;
            _copyUriButton.Text = "Copy Pairing URI";

            string fpColon = PairingPayload.FormatFingerprintColon(payload.CertFingerprintSha256);
            string shortFp = fpColon.Length > 47 ? $"{fpColon[..23]}\n    {fpColon[24..47]}..." : fpColon;
            _infoLabel.Text =
                $"PC:    {payload.DeviceName} ({payload.DeviceId[..Math.Min(8, payload.DeviceId.Length)]})\n" +
                $"Hosts: {string.Join(", ", payload.AllCandidateHosts)} :{payload.Port}\n" +
                $"Pin:   {shortFp}";
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Failed generating pairing QR");
            _statusLabel.ForeColor = Color.DarkRed;
            _statusLabel.Text = $"QR error: {ex.Message}";
        }
    }
}
