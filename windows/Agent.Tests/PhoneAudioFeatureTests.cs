using System.Collections.Concurrent;
using System.Runtime.CompilerServices;
using System.Threading.Channels;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging.Abstractions;
using PhonePeriph.Agent.Audio;
using PhonePeriph.Agent.Config;
using PhonePeriph.Agent.Features;
using PhonePeriph.Agent.Logging;
using PhonePeriph.Agent.Session;
using PhonePeriph.Protocol;
using Xunit;

namespace PhonePeriph.Agent.Tests;

public sealed class PhoneAudioFeatureTests : IDisposable
{
    private readonly string _tempDir;

    public PhoneAudioFeatureTests()
    {
        _tempDir = Path.Combine(Path.GetTempPath(), "PhonePeriph.PhoneAudio.Tests", Guid.NewGuid().ToString("N"));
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
    public void DiRegistration_RegistersPhoneAudioAndBothLoopbackSources()
    {
        var services = new ServiceCollection();
        services.AddLogging();
        Program.ConfigureServices(services, new AgentPaths(_tempDir), new LogBuffer());

        using var provider = services.BuildServiceProvider();
        var registry = provider.GetRequiredService<IFeatureRegistry>();
        var loopbacks = provider.GetServices<ILoopbackSource>().ToList();

        Assert.True(registry.Features.ContainsKey(PhoneAudioFeature.FeatureId));
        Assert.Contains(loopbacks, s => s is WasapiLoopbackSource);
        Assert.Contains(loopbacks, s => s is ProcessExcludingLoopback);
    }

    [Fact]
    public async Task PhoneAudioFeature_SwitchesPcAudioLoopbackToProcessExcluding_WhileActive()
    {
        var defaultLoopback = new FakeLoopback("wasapi-loopback");
        var processLoopback = new FakeLoopback(ProcessExcludingLoopback.SourceId);
        var pcAudio = new PcAudioFeature(
            new ILoopbackSource[] { processLoopback, defaultLoopback },
            NullLogger<PcAudioFeature>.Instance);

        var renderSink = new FakeRenderSink();
        var phoneAudio = new PhoneAudioFeature(renderSink, pcAudio, NullLogger<PhoneAudioFeature>.Instance);
        var session = new FakeSession();

        await pcAudio.StartAsync(session);
        await phoneAudio.StartAsync(session);

        Assert.Equal("wasapi-loopback", pcAudio.ActiveLoopbackSourceId);

        // Start PC audio streaming with default loopback first.
        await pcAudio.RequestStartPcAudioAsync();
        Assert.True(defaultLoopback.IsCapturing);
        Assert.False(processLoopback.IsCapturing);

        // Requesting PhoneAudio switches PcAudio loopback to ProcessExcludingLoopback.
        await phoneAudio.RequestStartPhoneAudioAsync();
        Assert.Equal(ProcessExcludingLoopback.SourceId, pcAudio.ActiveLoopbackSourceId);
        Assert.False(defaultLoopback.IsCapturing);
        Assert.True(processLoopback.IsCapturing);

        // Stopping PhoneAudio switches PcAudio loopback back to default.
        await phoneAudio.RequestStopPhoneAudioAsync();
        Assert.Equal("wasapi-loopback", pcAudio.ActiveLoopbackSourceId);
        Assert.True(defaultLoopback.IsCapturing);
        Assert.False(processLoopback.IsCapturing);

        await pcAudio.RequestStopPcAudioAsync();
        await phoneAudio.StopAsync();
        await pcAudio.StopAsync();
    }

    [Fact]
    public async Task PhoneAudioFeature_PlaysChannel3FramesThroughRenderSink()
    {
        var defaultLoopback = new FakeLoopback("wasapi-loopback");
        var processLoopback = new FakeLoopback(ProcessExcludingLoopback.SourceId);
        var pcAudio = new PcAudioFeature(
            new ILoopbackSource[] { processLoopback, defaultLoopback },
            NullLogger<PcAudioFeature>.Instance);
        var renderSink = new FakeRenderSink();
        var phoneAudio = new PhoneAudioFeature(renderSink, pcAudio, NullLogger<PhoneAudioFeature>.Instance);
        var session = new FakeSession();

        await pcAudio.StartAsync(session);
        await phoneAudio.StartAsync(session);

        byte[] pcm = new byte[PhoneAudioFeature.FrameBytes];
        pcm[0] = 0x55;
        pcm[1] = 0x22;
        for (int i = 0; i < 4; i++)
        {
            await session.PushIncomingAsync(new Frame(Channels.PhoneAudio, 0, 0, (ulong)(i * 20_000), pcm));
        }

        await Task.Delay(140);

        Assert.True(renderSink.Opened);
        Assert.True(renderSink.WrittenFrames.Count >= 1);
        Assert.Equal(ProcessExcludingLoopback.SourceId, pcAudio.ActiveLoopbackSourceId);

        await phoneAudio.StopAsync();
        await pcAudio.StopAsync();
    }

    private sealed class FakeLoopback : ILoopbackSource
    {
        public FakeLoopback(string id) => Id = id;
        public string Id { get; }
        public string? CurrentDeviceName => Id;
        public bool IsCapturing { get; private set; }
        public event Action<ReadOnlyMemory<byte>>? FrameAvailable { add { } remove { } }

        public Task StartAsync(int sampleRate, int channels, CancellationToken ct = default)
        {
            IsCapturing = true;
            return Task.CompletedTask;
        }

        public Task StopAsync(CancellationToken ct = default)
        {
            IsCapturing = false;
            return Task.CompletedTask;
        }
    }

    private sealed class FakeRenderSink : IPhoneAudioRenderSink
    {
        public string? CurrentDeviceName => "Fake Speakers";
        public bool Opened { get; private set; }
        public ConcurrentQueue<byte[]> WrittenFrames { get; } = new();

        public Task OpenAsync(int sampleRate, int channels, CancellationToken ct = default)
        {
            Opened = true;
            return Task.CompletedTask;
        }

        public Task WriteAsync(ReadOnlyMemory<byte> pcm16, CancellationToken ct = default)
        {
            WrittenFrames.Enqueue(pcm16.ToArray());
            return Task.CompletedTask;
        }

        public Task CloseAsync(CancellationToken ct = default)
        {
            Opened = false;
            return Task.CompletedTask;
        }
    }

    private sealed class FakeSession : ISession
    {
        private readonly Dictionary<byte, Channel<Frame>> _incoming = new()
        {
            [Channels.Control] = Channel.CreateUnbounded<Frame>(),
            [Channels.PhoneAudio] = Channel.CreateUnbounded<Frame>(),
        };

        public string SessionId => "fake-session";
        public SessionState State => SessionState.Authenticated("fake-peer", "Fake Peer");
        public RttStats RttStats => new();
        public ConcurrentQueue<Frame> SentFrames { get; } = new();

        public event Action<SessionState>? StateChanged { add { } remove { } }
        public event Action<RttStats>? RttStatsChanged { add { } remove { } }

        public Task PushIncomingAsync(Frame frame) => _incoming[frame.Channel].Writer.WriteAsync(frame).AsTask();

        public Task SendFrameAsync(Frame frame, CancellationToken ct = default)
        {
            SentFrames.Enqueue(frame);
            return Task.CompletedTask;
        }

        public async IAsyncEnumerable<Frame> IncomingFramesAsync(byte channel, [EnumeratorCancellation] CancellationToken ct = default)
        {
            if (!_incoming.TryGetValue(channel, out var ch)) yield break;
            await foreach (var frame in ch.Reader.ReadAllAsync(ct))
            {
                yield return frame;
            }
        }

        public Task CloseAsync(string reason = "closed", CancellationToken ct = default) => Task.CompletedTask;
        public ValueTask DisposeAsync() => ValueTask.CompletedTask;
    }
}
