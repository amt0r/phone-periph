using System.Text.Json;
using System.Windows;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging.Abstractions;
using PhonePeriph.Agent.Config;
using PhonePeriph.Agent.Features;
using PhonePeriph.Agent.Logging;
using PhonePeriph.Agent.UI;
using Xunit;

namespace PhonePeriph.Agent.Tests;

public sealed class UiAndPairingStateTests : IDisposable
{
    private readonly string _tempDir;

    public UiAndPairingStateTests()
    {
        _tempDir = Path.Combine(Path.GetTempPath(), "PhonePeriph.UiPairingTests", Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(_tempDir);
    }

    public void Dispose()
    {
        if (Directory.Exists(_tempDir))
        {
            Directory.Delete(_tempDir, recursive: true);
        }
    }

    [Fact]
    public async Task ConfigStore_TracksHasPairedPhone_AndResetsOnRegenerateSecret()
    {
        var paths = new AgentPaths(_tempDir);
        var store = new AgentConfigStore(paths, NullLogger<AgentConfigStore>.Instance);

        var initial = await store.LoadOrCreateAsync();
        Assert.False(initial.HasPairedPhone);
        Assert.Equal(string.Empty, initial.LastPairedDeviceName);

        await store.SaveLastKnownEndpointAsync("192.168.1.45", 47801, "phone-abc", "OnePlus 11");

        var reloadStore = new AgentConfigStore(paths, NullLogger<AgentConfigStore>.Instance);
        var reloaded = await reloadStore.LoadOrCreateAsync();
        Assert.True(reloaded.HasPairedPhone);
        Assert.Equal("OnePlus 11", reloaded.LastPairedDeviceName);
        Assert.Equal("phone-abc", reloaded.LastKnownDeviceId);

        var regen = await reloadStore.RegenerateSecretAsync();
        Assert.False(regen.HasPairedPhone);
        Assert.Equal(string.Empty, regen.LastPairedDeviceName);
        Assert.Equal(string.Empty, regen.LastKnownDeviceId);
    }

    [Fact]
    public async Task ConfigStore_UpgradesLegacyLastKnownDeviceId_ToHasPairedPhoneTrue()
    {
        var paths = new AgentPaths(_tempDir);
        Directory.CreateDirectory(paths.AppDataDir);
        var legacyJson = JsonSerializer.Serialize(new
        {
            deviceId = "pc-1",
            deviceName = "MyPC",
            secret = Convert.ToBase64String(new byte[32]),
            lastKnownHost = "10.0.0.5",
            lastKnownPort = 47801,
            lastKnownDeviceId = "legacy-phone-id"
        });
        await File.WriteAllTextAsync(paths.ConfigFilePath, legacyJson);

        var store = new AgentConfigStore(paths, NullLogger<AgentConfigStore>.Instance);
        var loaded = await store.LoadOrCreateAsync();

        Assert.True(loaded.HasPairedPhone);
    }

    [Fact]
    public void FeatureDisplayStatusResolver_ResolvesOffEnabledWorkingVbCableAndNeedsAction()
    {
        var off = FeatureDisplayStatusResolver.ResolveAudioFeature(
            PcAudioFeature.FeatureId,
            enabled: false,
            connected: true,
            FeatureState.Off,
            FeatureState.Off,
            vbCableAvailable: true,
            useWavFileSink: false);
        Assert.Equal("Off", off.BadgeText);
        Assert.Equal(WindowsFeatureTone.Neutral, off.Tone);

        var enabledWaiting = FeatureDisplayStatusResolver.ResolveAudioFeature(
            PcAudioFeature.FeatureId,
            enabled: true,
            connected: false,
            FeatureState.Off,
            FeatureState.Off,
            vbCableAvailable: true,
            useWavFileSink: false);
        Assert.Equal("Enabled", enabledWaiting.BadgeText);
        Assert.Equal(WindowsFeatureTone.Info, enabledWaiting.Tone);

        var working = FeatureDisplayStatusResolver.ResolveAudioFeature(
            PcAudioFeature.FeatureId,
            enabled: true,
            connected: true,
            FeatureState.Active,
            FeatureState.Active,
            vbCableAvailable: true,
            useWavFileSink: false);
        Assert.Equal("Working", working.BadgeText);
        Assert.Equal(WindowsFeatureTone.Active, working.Tone);

        var vbMissing = FeatureDisplayStatusResolver.ResolveAudioFeature(
            MicFeature.FeatureId,
            enabled: true,
            connected: true,
            FeatureState.Off,
            FeatureState.Off,
            vbCableAvailable: false,
            useWavFileSink: false);
        Assert.Equal("VB-Cable required", vbMissing.BadgeText);
        Assert.Equal(WindowsFeatureTone.Warning, vbMissing.Tone);
        Assert.True(vbMissing.NeedsVbCable);

        var phoneConfirm = FeatureDisplayStatusResolver.ResolveAudioFeature(
            PhoneAudioFeature.FeatureId,
            enabled: true,
            connected: true,
            FeatureState.Active,
            FeatureState.NeedsUserAction(UserActionReason.MEDIA_PROJECTION_CONSENT),
            vbCableAvailable: true,
            useWavFileSink: false);
        Assert.Equal("Confirm on phone", phoneConfirm.BadgeText);
        Assert.Equal(WindowsFeatureTone.Warning, phoneConfirm.Tone);
        Assert.True(phoneConfirm.NeedsPhoneConfirmation);
    }

    [Fact]
    public void WpfWindows_ConstructCleanlyOnStaThread_WithFreshConfig()
    {
        Exception? threadEx = null;
        var staThread = new Thread(() =>
        {
            try
            {
                if (System.Windows.Application.Current is null)
                {
                    var app = new App();
                    app.InitializeComponent();
                    app.ApplySystemThemeOnStartup();
                }

                var services = new ServiceCollection();
                services.AddLogging();
                Program.ConfigureServices(services, new AgentPaths(_tempDir), new LogBuffer());
                var provider = services.BuildServiceProvider();
                try
                {
                    var qr = provider.GetRequiredService<QrPairingWindow>();
                    var settings = provider.GetRequiredService<SettingsWindow>();
                    var main = provider.GetRequiredService<MainWindow>();

                    main.ForceClose();
                    settings.ForceClose();
                    qr.ForceClose();
                }
                finally
                {
                    provider.DisposeAsync().AsTask().GetAwaiter().GetResult();
                }
            }
            catch (Exception ex)
            {
                threadEx = ex;
            }
        });
        staThread.SetApartmentState(ApartmentState.STA);
        staThread.Start();
        staThread.Join();

        Assert.Null(threadEx);
    }
}
