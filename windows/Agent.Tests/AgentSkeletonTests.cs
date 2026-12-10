using System.Text.Json.Nodes;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;
using Microsoft.Extensions.Logging.Abstractions;
using PhonePeriph.Agent.Config;
using PhonePeriph.Agent.Features;
using PhonePeriph.Agent.Logging;
using PhonePeriph.Agent.Session;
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
        Assert.Equal(1, first.Settings.Version);
        Assert.True(File.Exists(paths.ConfigFilePath));

        var store2 = new AgentConfigStore(paths, NullLogger<AgentConfigStore>.Instance);
        var second = await store2.LoadOrCreateAsync();

        Assert.Equal(first.DeviceId, second.DeviceId);
        Assert.Equal(first.Secret, second.Secret);
        Assert.Null(store2.FirstRunSecret);
    }

    [Fact]
    public async Task SettingsStore_SavesAndReloadsVersionAndDoc()
    {
        var paths = new AgentPaths(_tempDir);
        var store = new AgentConfigStore(paths, NullLogger<AgentConfigStore>.Instance);
        await store.LoadOrCreateAsync();

        var doc = new JsonObject
        {
            ["micGainDb"] = 0,
            ["autoConnect"] = true
        };
        await store.SaveSettingsAsync(2, doc);

        var reloadStore = new AgentConfigStore(paths, NullLogger<AgentConfigStore>.Instance);
        var snapshot = await reloadStore.GetSettingsAsync();

        Assert.Equal(2, snapshot.Version);
        Assert.Equal(0, snapshot.Doc["micGainDb"]?.GetValue<int>());
        Assert.True(snapshot.Doc["autoConnect"]?.GetValue<bool>());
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
