using System.Text.Json.Nodes;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;
using Microsoft.Extensions.Logging.Abstractions;
using PhonePeriph.Agent.Config;
using PhonePeriph.Agent.Features;
using PhonePeriph.Agent.Logging;
using PhonePeriph.Agent.Session;
using PhonePeriph.Protocol;
using Xunit;

namespace PhonePeriph.Agent.Tests;

public sealed class AgentSkeletonTests : IDisposable
{
    private readonly string _tempDir;

    public AgentSkeletonTests()
    {
        _tempDir = Path.Combine(Path.GetTempPath(), "PhonePeriph.Agent.Tests", Guid.NewGuid().ToString("N"));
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
    public async Task ConfigStore_GeneratesSecretOnce_AndPersistsAcrossReload()
    {
        var paths = new AgentPaths(_tempDir);
        var store1 = new AgentConfigStore(paths, NullLogger<AgentConfigStore>.Instance);

        var first = await store1.LoadOrCreateAsync();

        Assert.False(string.IsNullOrWhiteSpace(first.DeviceId));
        Assert.False(string.IsNullOrWhiteSpace(first.DeviceName));
        Assert.Equal(first.Secret, store1.FirstRunSecret);

        var rawSecret = Convert.FromBase64String(first.Secret);
        Assert.Equal(32, rawSecret.Length);
        var initialShared = SettingsDocument.FromStorageJsonObject(first.Settings);
        Assert.Equal(0L, initialShared.Version);
        Assert.False(initialShared.MicEnabled);
        Assert.True(File.Exists(paths.ConfigFilePath));

        var store2 = new AgentConfigStore(paths, NullLogger<AgentConfigStore>.Instance);
        var second = await store2.LoadOrCreateAsync();

        Assert.Equal(first.DeviceId, second.DeviceId);
        Assert.Equal(first.Secret, second.Secret);
        Assert.Null(store2.FirstRunSecret);
    }

    [Fact]
    public async Task SettingsStore_SavesAndReloadsSharedSchemaAndPreservesUnknownFields()
    {
        var paths = new AgentPaths(_tempDir);
        var store = new AgentConfigStore(paths, NullLogger<AgentConfigStore>.Instance);
        await store.LoadOrCreateAsync();

        var doc = JsonNode.Parse("""
            {
              "version": 4,
              "updatedBy": "pc-test",
              "extraRoot": "keep-me",
              "features": {
                "mic": { "enabled": true, "source": "VOICE_COMMUNICATION", "gain": 1.4, "customMic": 9 },
                "pcAudio": { "enabled": true },
                "phoneAudio": { "enabled": false }
              },
              "mouse": { "sensitivity": 2.1, "deadzone": 0.08 },
              "keyboard": { "extraKb": true }
            }
            """)!.AsObject();
        var shared = SettingsDocument.FromStorageJsonObject(doc);
        await store.SaveSharedSettingsAsync(shared);

        var reloadStore = new AgentConfigStore(paths, NullLogger<AgentConfigStore>.Instance);
        var reloaded = await reloadStore.GetSharedSettingsAsync();

        Assert.Equal(4L, reloaded.Version);
        Assert.Equal("pc-test", reloaded.UpdatedBy);
        Assert.True(reloaded.MicEnabled);
        Assert.Equal("VOICE_COMMUNICATION", reloaded.MicSource);
        Assert.Equal(1.4, reloaded.MicGain, 9);
        Assert.True(reloaded.PcAudioEnabled);
        Assert.False(reloaded.PhoneAudioEnabled);
        Assert.Equal(2.1, reloaded.MouseSensitivity, 9);
        Assert.Equal(0.08, reloaded.MouseDeadzone, 9);
        Assert.Equal("keep-me", reloaded.ContentDoc["extraRoot"]!.GetValue<string>());
        Assert.Equal(9, reloaded.ContentDoc["features"]!["mic"]!["customMic"]!.GetValue<int>());
        Assert.True(reloaded.ContentDoc["keyboard"]!["extraKb"]!.GetValue<bool>());
    }

    [Fact]
    public async Task DiRegistration_ResolvesFeatureRegistryWithEchoFeature()
    {
        var services = new ServiceCollection();
        services.AddLogging();
        Program.ConfigureServices(services, new AgentPaths(_tempDir), new LogBuffer());

        using var provider = services.BuildServiceProvider();
        var registry = provider.GetRequiredService<IFeatureRegistry>();
        var session = provider.GetRequiredService<ISession>();

        Assert.True(registry.Features.ContainsKey(EchoFeature.FeatureId));
        Assert.Equal(FeatureStatus.Off, registry.Get(EchoFeature.FeatureId)!.State.Status);

        await registry.StartAllAsync(session);
        Assert.Equal(FeatureStatus.Active, registry.States[EchoFeature.FeatureId].Status);

        await registry.StopAllAsync();
        Assert.Equal(FeatureStatus.Off, registry.States[EchoFeature.FeatureId].Status);
    }

    [Fact]
    public void RollingFileLogger_WritesToBufferAndDisk()
    {
        var paths = new AgentPaths(_tempDir);
        var buffer = new LogBuffer(capacity: 100);

        using (var provider = new RollingFileLoggerProvider(paths.LogsDir, buffer))
        {
            var logger = provider.CreateLogger("TestCategory");
            logger.LogInformation("Hello Stage 2B {Value}", 42);
        }

        var lines = buffer.Snapshot();
        Assert.Single(lines);
        Assert.Contains("Hello Stage 2B 42", lines[0]);

        var logFiles = Directory.GetFiles(paths.LogsDir, "agent-*.log");
        Assert.Single(logFiles);
        var content = File.ReadAllText(logFiles[0]);
        Assert.Contains("Hello Stage 2B 42", content);
    }
}
