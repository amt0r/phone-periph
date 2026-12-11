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

public sealed class PcAudioFeatureTests : IDisposable
{
    private readonly string _tempDir;

    public PcAudioFeatureTests()
    {
        _tempDir = Path.Combine(Path.GetTempPath(), "PhonePeriph.PcAudio.Tests", Guid.NewGuid().ToString("N"));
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
    public void DiRegistration_RegistersPcAudioFeatureAndLoopbackSource()
    {
        var services = new ServiceCollection();
        services.AddLogging();
        Program.ConfigureServices(services, new AgentPaths(_tempDir), new LogBuffer());

        using var provider = services.BuildServiceProvider();
        var registry = provider.GetRequiredService<IFeatureRegistry>();
        var loopback = provider.GetRequiredService<ILoopbackSource>();

        Assert.True(registry.Features.ContainsKey(PcAudioFeature.FeatureId));
        Assert.IsType<WasapiLoopbackSource>(loopback);
    }

    [Fact]
    public async Task PcAudioFeature_SendsGapMarkersWhenSilent_AndAudioFramesWhenPlaying()
    {
        var loopback = new FakeLoopbackSource();
        var feature = new PcAudioFeature(loopback, NullLogger<PcAudioFeature>.Instance);
        var session = new FakeSession();

        await feature.StartAsync(session);
        await feature.RequestStartPcAudioAsync();

        // Wait ~90 ms so at least 2 gap-marker frames are emitted at 20 ms cadence.
        await Task.Delay(90);

        var gapFrames = session.SentFrames
            .Where(f => f.Channel == Channels.PcAudio && (f.Flags & ProtocolConstants.FlagGapOrSilence) != 0)
            .ToList();
        Assert.NotEmpty(gapFrames);
        Assert.All(gapFrames, f => Assert.Empty(f.Payload));

        // Emit a real 3840-byte audio frame from loopback.
        byte[] sampleFrame = new byte[PcAudioFeature.FrameBytes];
        sampleFrame[0] = 0x12;
        sampleFrame[1] = 0x34;
        loopback.EmitFrame(sampleFrame);

        await Task.Delay(60);

        var audioFrames = session.SentFrames
            .Where(f => f.Channel == Channels.PcAudio && f.Flags == 0)
            .ToList();
        Assert.Single(audioFrames);
        Assert.Equal(PcAudioFeature.FrameBytes, audioFrames[0].Payload.Length);
        Assert.Equal(0x12, audioFrames[0].Payload[0]);
        Assert.Equal(0x34, audioFrames[0].Payload[1]);

        await feature.RequestStopPcAudioAsync();
        await feature.StopAsync();
    }

    private sealed class FakeLoopbackSource : ILoopbackSource
    {
        public string Id => "fake-loopback";
        public string? CurrentDeviceName => "Fake Speakers";
        public bool IsCapturing { get; private set; }
        public event Action<ReadOnlyMemory<byte>>? FrameAvailable;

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

        public void EmitFrame(byte[] frame) => FrameAvailable?.Invoke(frame);
    }

    private sealed class FakeSession : ISession
    {
        private readonly Channel<Frame> _incomingControl = Channel.CreateUnbounded<Frame>();
        public ConcurrentQueue<Frame> SentFrames { get; } = new();

        public string SessionId => "fake-session";
        public SessionState State => SessionState.Authenticated("fake-phone", "FakePhone");
        public RttStats RttStats => new();
        public event Action<SessionState>? StateChanged;
        public event Action<RttStats>? RttStatsChanged;

        public Task SendFrameAsync(Frame frame, CancellationToken ct = default)
        {
            SentFrames.Enqueue(frame);
            return Task.CompletedTask;
        }

        public async IAsyncEnumerable<Frame> IncomingFramesAsync(byte channel, [EnumeratorCancellation] CancellationToken ct = default)
        {
            if (channel != Channels.Control)
            {
                yield break;
            }

            await foreach (var f in _incomingControl.Reader.ReadAllAsync(ct))
            {
                yield return f;
            }
        }

        public Task CloseAsync(string reason = "closed", CancellationToken ct = default)
        {
            StateChanged?.Invoke(SessionState.Closed(reason));
            RttStatsChanged?.Invoke(RttStats);
            _incomingControl.Writer.TryComplete();
            return Task.CompletedTask;
        }
    }
}
