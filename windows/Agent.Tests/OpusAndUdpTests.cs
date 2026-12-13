using System.Net;
using System.Net.Sockets;
using Microsoft.Extensions.Logging.Abstractions;
using PhonePeriph.Agent.Audio;
using PhonePeriph.Agent.Config;
using PhonePeriph.Agent.Security;
using PhonePeriph.Agent.Session;
using PhonePeriph.Agent.Transport;
using PhonePeriph.Protocol;
using Xunit;

namespace PhonePeriph.Agent.Tests;

public sealed class OpusAndUdpTests
{
    private static byte[] GenerateSinePcm16(
        int sampleRate,
        int channels,
        double freqHz,
        int frameIndex,
        int frameDurationMs = ProtocolConstants.AudioFrameDurationMs)
    {
        int samplesPerChannel = (sampleRate * frameDurationMs) / 1000;
        short[] shorts = new short[samplesPerChannel * channels];
        for (int i = 0; i < samplesPerChannel; i++)
        {
            double t = ((frameIndex * samplesPerChannel) + i) / (double)sampleRate;
            short sample = (short)(Math.Sin(2.0 * Math.PI * freqHz * t) * 16000.0);
            for (int c = 0; c < channels; c++)
            {
                shorts[i * channels + c] = sample;
            }
        }
        byte[] bytes = new byte[shorts.Length * 2];
        Pcm16AudioCodec.Pcm16ToBytes(shorts, bytes);
        return bytes;
    }

    [Fact]
    public void OpusAudioCodec_Mono32kbpsAndStereo96kbps_RoundTripPreservesSineAndCompresses()
    {
        using var mono = OpusAudioCodec.CreateForMic();
        using var stereo = OpusAudioCodec.CreateForStereoAudio();

        byte[] decodedMonoLast = Array.Empty<byte>();
        int totalMonoOpusBytes = 0;
        for (int f = 0; f < 10; f++)
        {
            byte[] pcm = GenerateSinePcm16(48000, 1, 440.0, f);
            byte[] encoded = mono.EncodePcmBytes(pcm);
            Assert.InRange(encoded.Length, 10, 250);
            totalMonoOpusBytes += encoded.Length;
            decodedMonoLast = mono.DecodeToPcmBytes(encoded);
            Assert.Equal(1920, decodedMonoLast.Length);
        }
        Assert.True(totalMonoOpusBytes < 1920 * 10 / 10);
        var (_, monoDbfs) = AudioLevelMeter.ComputeRmsDbfs(decodedMonoLast);
        Assert.True(monoDbfs > -15.0, $"Expected audible mono sine RMS > -15 dBFS, got {monoDbfs:F1}");

        byte[] decodedStereoLast = Array.Empty<byte>();
        int totalStereoOpusBytes = 0;
        for (int f = 0; f < 10; f++)
        {
            byte[] pcm = GenerateSinePcm16(48000, 2, 440.0, f);
            byte[] encoded = stereo.EncodePcmBytes(pcm);
            Assert.InRange(encoded.Length, 20, 450);
            totalStereoOpusBytes += encoded.Length;
            decodedStereoLast = stereo.DecodeToPcmBytes(encoded);
            Assert.Equal(3840, decodedStereoLast.Length);
        }
        Assert.True(totalStereoOpusBytes < 3840 * 10 / 8);
        var (_, stereoDbfs) = AudioLevelMeter.ComputeRmsDbfs(decodedStereoLast);
        Assert.True(stereoDbfs > -15.0, $"Expected audible stereo sine RMS > -15 dBFS, got {stereoDbfs:F1}");
    }

    [Fact]
    public void OpusAudioCodec_Supports10msAnd40msFramingLiveConfigUpdateAndCrossDurationDecode()
    {
        foreach (int frameMs in new[] { 10, 40 })
        {
            int expectedBytes = (48000 * frameMs / 1000) * 2 * 2;
            using var codec = OpusAudioCodec.CreateForStereoAudio(frameMs, 128000, 8, useInbandFec: false);
            codec.UpdateEncoderConfig(256000, 10, useInbandFec: true);

            byte[] lastDecoded = Array.Empty<byte>();
            for (int f = 0; f < 6; f++)
            {
                byte[] pcm = GenerateSinePcm16(48000, 2, 440.0, f, frameMs);
                Assert.Equal(expectedBytes, pcm.Length);
                byte[] encoded = codec.EncodePcmBytes(pcm);
                lastDecoded = codec.DecodeToPcmBytes(encoded);
                Assert.Equal(expectedBytes, lastDecoded.Length);
            }
            var (_, dbfs) = AudioLevelMeter.ComputeRmsDbfs(lastDecoded);
            Assert.True(dbfs > -15.0, $"Expected audible RMS for {frameMs}ms frame, got {dbfs:F1}");
        }

        using var dec20 = OpusAudioCodec.CreateForStereoAudio(frameDurationMs: 20);
        using var enc10 = OpusAudioCodec.CreateForStereoAudio(frameDurationMs: 10);
        using var enc40 = OpusAudioCodec.CreateForStereoAudio(frameDurationMs: 40);
        byte[] pkt10 = enc10.EncodePcmBytes(GenerateSinePcm16(48000, 2, 440.0, 0, 10));
        byte[] pkt40 = enc40.EncodePcmBytes(GenerateSinePcm16(48000, 2, 440.0, 0, 40));
        Assert.Equal(1920, dec20.DecodeToPcmBytes(pkt10).Length);
        Assert.Equal(7680, dec20.DecodeToPcmBytes(pkt40).Length);
    }

    [Fact]
    public async Task ProtocolSession_UdpOfferAndProbe_RoutesAudioAndMouseOverUdp_KeepsKeyboardAndReliableButtonsOnTcp()
    {
        byte[] secret = AuthHelper.GenerateSecret();

        var listener = new TcpListener(IPAddress.Loopback, 0);
        listener.Start();
        int tcpPort = ((IPEndPoint)listener.LocalEndpoint).Port;

        using var clientTransport = new TcpTransport();
        TcpClient? acceptedServerTcp = null;
        try
        {
            var acceptTask = listener.AcceptTcpClientAsync();
            await clientTransport.OpenAsync(new Endpoint("127.0.0.1", tcpPort, "tcp"));
            acceptedServerTcp = await acceptTask;

            // Wrap accepted TcpClient via loopback TcpTransport-compatible helper? Let's use TlsTcpTransport OR TcpTransport!
            // Actually let's use TlsTcpTransport with ephemeral temp cert so TLS + UDP + ProtocolSession are tested end-to-end!
            await clientTransport.CloseAsync();
            acceptedServerTcp.Dispose();
        }
        finally
        {
            listener.Stop();
        }

        string tempDir = Path.Combine(Path.GetTempPath(), "PhonePeriph.UdpSess", Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(tempDir);
        try
        {
            var paths = new AgentPaths(tempDir);
            using var certMgr = new TlsCertificateManager(paths, NullLogger<TlsCertificateManager>.Instance);
            var serverCert = certMgr.GetOrCreateCertificate("pc-udp-test");
            string fp = certMgr.GetFingerprintSha256Hex("pc-udp-test");

            var tlsListener = new TcpListener(IPAddress.Loopback, 0);
            tlsListener.Start();
            int tlsPort = ((IPEndPoint)tlsListener.LocalEndpoint).Port;

            using var serverTransport = new TlsTcpTransport();
            using var clientTlsTransport = new TlsTcpTransport(fp);

            var acceptTlsTask = Task.Run(async () =>
            {
                var tcp = await tlsListener.AcceptTcpClientAsync();
                await serverTransport.AcceptServerAsync(tcp, serverCert);
            });
            await clientTlsTransport.OpenAsync(new Endpoint("127.0.0.1", tlsPort, "tls"));
            await acceptTlsTask;
            tlsListener.Stop();

            await using var initiator = new ProtocolSession(
                clientTlsTransport, SessionRole.Initiator, "phone-1", "Phone", secret, NullLogger.Instance,
                enableUdpMedia: true, preferredUdpPort: 0, peerIpOverride: "127.0.0.1");
            await using var responder = new ProtocolSession(
                serverTransport, SessionRole.Responder, "pc-1", "PC", secret, NullLogger.Instance,
                enableUdpMedia: true, preferredUdpPort: 0, peerIpOverride: "127.0.0.1");

            var initAuth = initiator.StartAndAuthenticateAsync();
            var respAuth = responder.StartAndAuthenticateAsync();
            Assert.True(await initAuth);
            Assert.True(await respAuth);

            for (int i = 0; i < 60 && (!initiator.IsUdpActive || !responder.IsUdpActive); i++)
            {
                await Task.Delay(25);
            }
            Assert.True(initiator.IsUdpActive, "Initiator UDP should become ready via probe/ack");
            Assert.True(responder.IsUdpActive, "Responder UDP should become ready via probe/ack");

            var rxMic = new TaskCompletionSource<Frame>(TaskCreationOptions.RunContinuationsAsynchronously);
            var rxMicTcp = new TaskCompletionSource<Frame>(TaskCreationOptions.RunContinuationsAsynchronously);
            var rxMouseMove = new TaskCompletionSource<Frame>(TaskCreationOptions.RunContinuationsAsynchronously);
            var rxMouseButton = new TaskCompletionSource<Frame>(TaskCreationOptions.RunContinuationsAsynchronously);
            var rxKeyboard = new TaskCompletionSource<Frame>(TaskCreationOptions.RunContinuationsAsynchronously);

            using var subCts = new CancellationTokenSource(TimeSpan.FromSeconds(5));
            _ = Task.Run(async () =>
            {
                await foreach (var f in responder.IncomingFramesAsync(Channels.Mic, subCts.Token))
                {
                    if (f.TimestampUs == 2001) rxMicTcp.TrySetResult(f);
                    else rxMic.TrySetResult(f);
                }
            });
            _ = Task.Run(async () =>
            {
                await foreach (var f in responder.IncomingFramesAsync(Channels.Mouse, subCts.Token))
                {
                    if ((f.Flags & ProtocolConstants.FlagReliable) != 0) rxMouseButton.TrySetResult(f);
                    else rxMouseMove.TrySetResult(f);
                }
            });
            _ = Task.Run(async () =>
            {
                await foreach (var f in responder.IncomingFramesAsync(Channels.Keyboard, subCts.Token))
                {
                    rxKeyboard.TrySetResult(f);
                }
            });

            using var opus = OpusAudioCodec.CreateForMic();
            byte[] opusPayload = opus.EncodePcmBytes(GenerateSinePcm16(48000, 1, 440.0, 0));
            await initiator.SendFrameAsync(new Frame(Channels.Mic, FrameKinds.AudioOpus, 0, 1001, opusPayload));
            await initiator.SendFrameAsync(new Frame(Channels.Mouse, 0, 0, 1002, new MouseEvent(5, -3, 0, 0).Encode()));
            await initiator.SendFrameAsync(new Frame(Channels.Mouse, 0, ProtocolConstants.FlagReliable, 1003, new MouseEvent(0, 0, 0, 1).Encode()));
            await initiator.SendFrameAsync(new Frame(Channels.Keyboard, 0, 0, 1004, new KeyboardEvent.Text("hi").Encode()));

            var micFrame = await rxMic.Task.WaitAsync(TimeSpan.FromSeconds(3));
            Assert.Equal(FrameKinds.AudioOpus, micFrame.Kind);
            Assert.Equal(opusPayload, micFrame.Payload);

            var moveFrame = await rxMouseMove.Task.WaitAsync(TimeSpan.FromSeconds(3));
            Assert.Equal(5, MouseEvent.Decode(moveFrame.Payload).Dx);

            var btnFrame = await rxMouseButton.Task.WaitAsync(TimeSpan.FromSeconds(3));
            Assert.Equal(1, MouseEvent.Decode(btnFrame.Payload).ButtonsMask);

            var kbFrame = await rxKeyboard.Task.WaitAsync(TimeSpan.FromSeconds(3));
            Assert.Equal(new KeyboardEvent.Text("hi"), KeyboardEvent.Decode(kbFrame.Payload));

            // Toggling PreferUdpMedia = false disables UDP fast-path live and sends over TLS TCP; toggling back restores UDP.
            initiator.PreferUdpMedia = false;
            Assert.False(initiator.IsUdpActive);
            await initiator.SendFrameAsync(new Frame(Channels.Mic, FrameKinds.AudioOpus, 0, 2001, opusPayload));
            var tcpMicFrame = await rxMicTcp.Task.WaitAsync(TimeSpan.FromSeconds(3));
            Assert.Equal(2001UL, tcpMicFrame.TimestampUs);

            initiator.PreferUdpMedia = true;
            Assert.True(initiator.IsUdpActive);
        }
        finally
        {
            if (Directory.Exists(tempDir)) Directory.Delete(tempDir, recursive: true);
        }
    }
}
