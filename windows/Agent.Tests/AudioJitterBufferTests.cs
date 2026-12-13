using System.Buffers.Binary;
using Microsoft.Extensions.Logging.Abstractions;
using PhonePeriph.Agent.Audio;
using PhonePeriph.Agent.Config;
using Xunit;

namespace PhonePeriph.Agent.Tests;

public sealed class AudioJitterBufferTests : IDisposable
{
    private readonly string _tempDir;

    public AudioJitterBufferTests()
    {
        _tempDir = Path.Combine(Path.GetTempPath(), "PhonePeriph.MicTests", Guid.NewGuid().ToString("N"));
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
    public void Underrun_EmptyBuffer_WritesSilenceAndIncrementsUnderruns()
    {
        var jb = new AudioJitterBuffer(frameBytes: 1920, frameDurationMs: 20, targetMs: 60, maxMs: 200);
        var outBuf = new byte[1920];
        Array.Fill(outBuf, (byte)0xAA);

        bool playedReal = jb.Dequeue(outBuf);

        Assert.False(playedReal);
        Assert.All(outBuf, b => Assert.Equal(0, b));
        var stats = jb.GetStats();
        Assert.Equal(0, stats.DepthFrames);
        Assert.Equal(1, stats.Underruns);
        Assert.Equal(0, stats.Overruns);
    }

    [Fact]
    public void SteadyState_PrimesTo60Ms_ThenDrainsInFifoOrderWithoutDrops()
    {
        var jb = new AudioJitterBuffer(frameBytes: 16, frameDurationMs: 20, targetMs: 60, maxMs: 200);
        var outBuf = new byte[16];

        // Push 2 frames (40 ms < 60 ms target): still priming, output is silence, no underrun counted.
        jb.Enqueue(MakeTaggedFrame(16, tag: 1));
        jb.Enqueue(MakeTaggedFrame(16, tag: 2));
        Assert.False(jb.Dequeue(outBuf));
        Assert.All(outBuf, b => Assert.Equal(0, b));
        Assert.Equal(0, jb.GetStats().Underruns);

        // Push 3rd frame (60 ms == target): priming completes and frame 1 plays.
        jb.Enqueue(MakeTaggedFrame(16, tag: 3));
        Assert.True(jb.Dequeue(outBuf));
        Assert.Equal(1, outBuf[0]);

        // Steady state: push 1, pop 1 for 50 frames -> zero underruns, zero overruns, depth stays 2..3.
        for (int i = 4; i <= 50; i++)
        {
            jb.Enqueue(MakeTaggedFrame(16, tag: (byte)(i & 0xFF)));
            Assert.True(jb.Dequeue(outBuf));
            Assert.Equal((byte)((i - 2) & 0xFF), outBuf[0]);
        }

        var stats = jb.GetStats();
        Assert.Equal(2, stats.DepthFrames);
        Assert.Equal(40, stats.DepthMs);
        Assert.Equal(0, stats.Underruns);
        Assert.Equal(0, stats.Overruns);
        Assert.Equal(0, stats.DroppedFrames);
        Assert.Equal(50, stats.FramesReceived);
        Assert.Equal(48, stats.FramesPlayed);
    }

    [Fact]
    public void Overflow_Exceeding200MsMax_DropsOldestFrames()
    {
        var jb = new AudioJitterBuffer(frameBytes: 16, frameDurationMs: 20, targetMs: 60, maxMs: 200);
        Assert.Equal(10, jb.MaxFrames);

        // Push 13 frames (260 ms): frames 1, 2, 3 should be dropped; frames 4..13 remain.
        for (byte i = 1; i <= 13; i++)
        {
            jb.Enqueue(MakeTaggedFrame(16, tag: i));
        }

        var stats = jb.GetStats();
        Assert.Equal(10, stats.DepthFrames);
        Assert.Equal(200, stats.DepthMs);
        Assert.Equal(3, stats.Overruns);
        Assert.Equal(3, stats.DroppedFrames);

        var outBuf = new byte[16];
        Assert.True(jb.Dequeue(outBuf));
        Assert.Equal(4, outBuf[0]);
    }

    [Fact]
    public void GapFrame_EmptyPayload_EnqueuesSilence()
    {
        var jb = new AudioJitterBuffer(frameBytes: 16, frameDurationMs: 20, targetMs: 20, maxMs: 200);
        jb.Enqueue(ReadOnlySpan<byte>.Empty);

        var outBuf = new byte[16];
        Array.Fill(outBuf, (byte)0x55);
        Assert.True(jb.Dequeue(outBuf));
        Assert.All(outBuf, b => Assert.Equal(0, b));
    }

    [Fact]
    public void AudioLevelMeter_ComputesExpectedDbfs()
    {
        var silence = new byte[1920];
        var (rms0, db0) = AudioLevelMeter.ComputeRmsDbfs(silence);
        Assert.Equal(0.0, rms0);
        Assert.Equal(AudioLevelMeter.MinDbfs, db0);

        // Full-scale square wave (+32767 / -32768) is ~0 dBFS.
        var fullScale = new byte[4];
        BinaryPrimitives.WriteInt16LittleEndian(fullScale.AsSpan(0, 2), 32767);
        BinaryPrimitives.WriteInt16LittleEndian(fullScale.AsSpan(2, 2), -32768);
        var (rmsMax, dbMax) = AudioLevelMeter.ComputeRmsDbfs(fullScale);
        Assert.True(rmsMax > 0.99);
        Assert.True(dbMax > -0.1);
    }

    [Fact]
    public async Task WavFileSink_WritesValidRiffHeaderAndSamples()
    {
        var wavPath = Path.Combine(_tempDir, "test-mic.wav");
        var paths = new AgentPaths(_tempDir);
        var store = new AgentConfigStore(paths, NullLogger<AgentConfigStore>.Instance);
        var cfg = await store.LoadOrCreateAsync();
        cfg.WavSinkOutputPath = wavPath;

        var sink = new WavFileSink(paths, store, NullLogger<WavFileSink>.Instance);
        Assert.True(sink.IsAvailable());

        await sink.OpenAsync(48000, 1);
        await sink.WriteAsync(new byte[1920]);
        await sink.CloseAsync();

        Assert.True(File.Exists(wavPath));
        byte[] bytes = await File.ReadAllBytesAsync(wavPath);
        Assert.True(bytes.Length >= 44 + 1920);
        Assert.Equal((byte)'R', bytes[0]);
        Assert.Equal((byte)'I', bytes[1]);
        Assert.Equal((byte)'F', bytes[2]);
        Assert.Equal((byte)'F', bytes[3]);
    }

    [Fact]
    public void Reconfigure_TrimsExcessFramesWhenMaxLoweredAndUpdatesTarget()
    {
        var jb = new AudioJitterBuffer(frameBytes: 16, frameDurationMs: 20, targetMs: 60, maxMs: 200);
        for (byte i = 1; i <= 8; i++)
        {
            jb.Enqueue(MakeTaggedFrame(16, tag: i));
        }
        Assert.Equal(8, jb.GetStats().DepthFrames);

        jb.Reconfigure(targetMs: 20, maxMs: 80);
        Assert.Equal(1, jb.TargetFrames);
        Assert.Equal(4, jb.MaxFrames);
        Assert.Equal(4, jb.GetStats().DepthFrames);
        Assert.Equal(4, jb.GetStats().Overruns);

        var outBuf = new byte[16];
        Assert.True(jb.Dequeue(outBuf));
        Assert.Equal(5, outBuf[0]); // frames 1..4 were trimmed

        jb.Reconfigure(targetMs: 120, maxMs: 260);
        Assert.Equal(6, jb.TargetFrames);
        Assert.Equal(13, jb.MaxFrames);
    }

    private static byte[] MakeTaggedFrame(int size, byte tag)
    {
        var buf = new byte[size];
        Array.Fill(buf, tag);
        return buf;
    }
}
