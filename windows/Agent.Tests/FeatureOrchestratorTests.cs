using System.Collections.Concurrent;
using System.Runtime.CompilerServices;
using System.Threading.Channels;
using Microsoft.Extensions.Logging.Abstractions;
using PhonePeriph.Agent.Config;
using PhonePeriph.Agent.Features;
using PhonePeriph.Agent.Session;
using PhonePeriph.Agent.Transport;
using PhonePeriph.Protocol;
using Xunit;

namespace PhonePeriph.Agent.Tests;

public sealed class FeatureOrchestratorTests
{
    private sealed class InMemorySettingsStore : ISettingsStore
    {
        private SettingsDocument _doc;

        public InMemorySettingsStore(SettingsDocument? initial = null)
        {
            _doc = initial ?? SettingsDocument.Default();
        }

        public event Action<SettingsSnapshot>? SettingsChanged;
        public event Action<SettingsDocument>? SharedSettingsChanged;

        public Task<SettingsSnapshot> GetSettingsAsync(CancellationToken ct = default) =>
            Task.FromResult(new SettingsSnapshot(_doc.Version, _doc.ContentDoc));

        public Task SaveSettingsAsync(long version, System.Text.Json.Nodes.JsonObject doc, CancellationToken ct = default) =>
            SaveSharedSettingsAsync(new SettingsDocument(version, _doc.UpdatedBy, doc), ct);

        public Task<SettingsDocument> GetSharedSettingsAsync(CancellationToken ct = default) =>
            Task.FromResult(_doc);

        public Task SaveSharedSettingsAsync(SettingsDocument document, CancellationToken ct = default)
        {
            _doc = document;
            SharedSettingsChanged?.Invoke(document);
            SettingsChanged?.Invoke(new SettingsSnapshot(document.Version, document.ContentDoc));
            return Task.CompletedTask;
        }
    }

    private sealed class FakeFeature : IFeature
    {
        private readonly Func<FeatureState> _onStart;
        public FakeFeature(string id, Func<FeatureState>? onStart = null)
        {
            Id = id;
            _onStart = onStart ?? (() => FeatureState.Active);
        }

        public string Id { get; }
        public FeatureState State { get; private set; } = FeatureState.Off;
        public event Action<FeatureState>? StateChanged;
        public int StartCount { get; private set; }
        public int StopCount { get; private set; }

        public Task StartAsync(ISession session, CancellationToken ct = default)
        {
            StartCount++;
            SetState(FeatureState.Starting);
            SetState(_onStart());
            return Task.CompletedTask;
        }

        public Task StopAsync(CancellationToken ct = default)
        {
            StopCount++;
            SetState(FeatureState.Off);
            return Task.CompletedTask;
        }

        private void SetState(FeatureState next)
        {
            State = next;
            StateChanged?.Invoke(next);
        }
    }

    private sealed class FakeSession : ISession
    {
        private readonly Channel<Frame> _incomingControl = Channel.CreateUnbounded<Frame>();

        public string SessionId { get; } = Guid.NewGuid().ToString("N");
        public SessionState State => SessionState.Authenticated("phone-01", "Phone");
        public RttStats RttStats => new();
        public ConcurrentQueue<ControlMessage> SentControlMessages { get; } = new();

        public event Action<SessionState>? StateChanged { add { } remove { } }
        public event Action<RttStats>? RttStatsChanged { add { } remove { } }

        public Task SendFrameAsync(Frame frame, CancellationToken ct = default)
        {
            if (frame.Channel == Channels.Control && frame.Kind == 0)
            {
                SentControlMessages.Enqueue(ControlJson.Decode(frame.Payload));
            }
            return Task.CompletedTask;
        }

        public async IAsyncEnumerable<Frame> IncomingFramesAsync(byte channel, [EnumeratorCancellation] CancellationToken ct = default)
        {
            if (channel != Channels.Control) yield break;
            await foreach (var f in _incomingControl.Reader.ReadAllAsync(ct))
            {
                yield return f;
            }
        }

        public Task PushIncomingControlAsync(ControlMessage msg)
        {
            var payload = ControlJson.Encode(msg);
            return _incomingControl.Writer.WriteAsync(new Frame(Channels.Control, 0, 0, 1, payload)).AsTask();
        }

        public Task CloseAsync(string reason = "closed", CancellationToken ct = default)
        {
            _incomingControl.Writer.TryComplete();
            return Task.CompletedTask;
        }
    }

    private sealed class PipeTransport : ITransport
    {
        private readonly Channel<byte[]> _inbound;
        private readonly Channel<byte[]> _outbound;
        private int _closed;
        private byte[]? _chunk;
        private int _offset;

        public PipeTransport(Channel<byte[]> inbound, Channel<byte[]> outbound, string id)
        {
            _inbound = inbound;
            _outbound = outbound;
            Id = id;
        }

        public string Id { get; }
        public TransportState State => TransportState.Disconnected;
        public event Action<TransportState>? StateChanged { add { } remove { } }

        public Task OpenAsync(Endpoint endpoint, CancellationToken ct = default) => Task.CompletedTask;

        public async Task<int> ReadAsync(Memory<byte> buffer, CancellationToken ct = default)
        {
            if (Volatile.Read(ref _closed) != 0) return 0;
            if (_chunk is null || _offset >= _chunk.Length)
            {
                if (!await _inbound.Reader.WaitToReadAsync(ct).ConfigureAwait(false)) return 0;
                if (!_inbound.Reader.TryRead(out _chunk)) return 0;
                _offset = 0;
            }
            int toCopy = Math.Min(_chunk.Length - _offset, buffer.Length);
            _chunk.AsSpan(_offset, toCopy).CopyTo(buffer.Span);
            _offset += toCopy;
            if (_offset >= _chunk.Length)
            {
                _chunk = null;
                _offset = 0;
            }
            return toCopy;
        }

        public async Task WriteAsync(ReadOnlyMemory<byte> data, CancellationToken ct = default)
        {
            if (Volatile.Read(ref _closed) != 0) throw new IOException("Closed");
            await _outbound.Writer.WriteAsync(data.ToArray(), ct).ConfigureAwait(false);
        }

        public Task CloseAsync(CancellationToken ct = default)
        {
            if (Interlocked.Exchange(ref _closed, 1) == 0)
            {
                _inbound.Writer.TryComplete();
                _outbound.Writer.TryComplete();
            }
            return Task.CompletedTask;
        }
    }

    private static (FeatureOrchestrator Orchestrator, Dictionary<string, FakeFeature> Features, InMemorySettingsStore Store)
        CreateOrchestrator(SettingsDocument? initial = null)
    {
        var store = new InMemorySettingsStore(initial);
        var mic = new FakeFeature(MicFeature.FeatureId);
        var pcAudio = new FakeFeature(PcAudioFeature.FeatureId);
        var phoneAudio = new FakeFeature(PhoneAudioFeature.FeatureId);
        var mouse = new FakeFeature(MouseFeature.FeatureId);
        var keyboard = new FakeFeature(KeyboardFeature.FeatureId);
        var features = new Dictionary<string, FakeFeature>
        {
            [mic.Id] = mic,
            [pcAudio.Id] = pcAudio,
            [phoneAudio.Id] = phoneAudio,
            [mouse.Id] = mouse,
            [keyboard.Id] = keyboard,
        };
        var registry = new FeatureRegistry(features.Values, NullLogger<FeatureRegistry>.Instance);
        var orchestrator = new FeatureOrchestrator(
            registry,
            store,
            _ => Task.FromResult("pc-01"),
            NullLogger<FeatureOrchestrator>.Instance);
        return (orchestrator, features, store);
    }

    [Fact]
    public async Task DesiredEqualsEnabledAndConnected_StartsStopsAndAutoRestartsOnReconnect()
    {
        var (orchestrator, features, store) = CreateOrchestrator();
        var mic = features[MicFeature.FeatureId];
        var pcAudio = features[PcAudioFeature.FeatureId];

        await orchestrator.InitializeAsync();

        // Enable mic while disconnected -> stays Off, version increments
        await orchestrator.SetFeatureEnabledAsync(MicFeature.FeatureId, true);
        Assert.Equal(1L, orchestrator.CurrentSettings.Version);
        Assert.True(orchestrator.CurrentSettings.MicEnabled);
        Assert.Equal(FeatureStatus.Off, mic.State.Status);
        Assert.Equal(0, mic.StartCount);

        // Connect -> mic starts automatically
        var s1 = new FakeSession();
        await orchestrator.OnSessionConnectedAsync(s1);
        Assert.Equal(FeatureStatus.Active, mic.State.Status);
        Assert.Equal(FeatureStatus.Off, pcAudio.State.Status);
        Assert.Equal(1, mic.StartCount);
        Assert.Contains(s1.SentControlMessages, m => m is ControlMessage.Settings s && s.Version == 1L);

        // Disconnect -> stops all features
        await orchestrator.OnSessionDisconnectedAsync();
        Assert.Equal(FeatureStatus.Off, mic.State.Status);
        Assert.Equal(1, mic.StopCount);

        // Offline edit -> enable pcAudio
        await orchestrator.SetFeatureEnabledAsync(PcAudioFeature.FeatureId, true);
        Assert.Equal(2L, (await store.GetSharedSettingsAsync()).Version);

        // Reconnect -> both mic and pcAudio restart without manual action
        var s2 = new FakeSession();
        await orchestrator.OnSessionConnectedAsync(s2);
        Assert.Equal(FeatureStatus.Active, mic.State.Status);
        Assert.Equal(FeatureStatus.Active, pcAudio.State.Status);
        Assert.Equal(2, mic.StartCount);
        Assert.Equal(1, pcAudio.StartCount);

        await orchestrator.DisposeAsync();
    }

    [Fact]
    public async Task RemoteSettingsAndFeatureStates_SyncAndTrackRemoteNeedsUserAction()
    {
        var (orchestrator, features, _) = CreateOrchestrator();
        var session = new FakeSession();
        await orchestrator.OnSessionConnectedAsync(session);

        var remoteAdopted = new TaskCompletionSource<SettingsDocument>(TaskCreationOptions.RunContinuationsAsynchronously);
        orchestrator.SettingsChanged += doc =>
        {
            if (doc.Version == 4L) remoteAdopted.TrySetResult(doc);
        };

        var remoteDoc = SettingsDocument.Default(version: 3, updatedBy: "phone-z")
            .WithFeatureEnabled("phone-z", PhoneAudioFeature.FeatureId, true);
        await session.PushIncomingControlAsync(remoteDoc.ToControlMessage());

        var adopted = await remoteAdopted.Task.WaitAsync(TimeSpan.FromSeconds(2));
        Assert.True(adopted.PhoneAudioEnabled);
        Assert.Equal(FeatureStatus.Active, features[PhoneAudioFeature.FeatureId].State.Status);

        await session.PushIncomingControlAsync(
            new ControlMessage.FeatureState(PhoneAudioFeature.FeatureId, "needs_user_action", "MEDIA_PROJECTION_CONSENT"));

        var deadline = DateTime.UtcNow.AddSeconds(2);
        while (orchestrator.RemoteStates[PhoneAudioFeature.FeatureId].Status != FeatureStatus.NeedsUserAction &&
               DateTime.UtcNow < deadline)
        {
            await Task.Delay(15);
        }

        var remoteState = orchestrator.RemoteStates[PhoneAudioFeature.FeatureId];
        Assert.Equal(FeatureStatus.NeedsUserAction, remoteState.Status);
        Assert.Equal("MEDIA_PROJECTION_CONSENT", remoteState.Detail);

        await orchestrator.OnSessionDisconnectedAsync();
        Assert.Equal(FeatureStatus.Off, orchestrator.RemoteStates[PhoneAudioFeature.FeatureId].Status);

        await orchestrator.DisposeAsync();
    }

    [Fact]
    public async Task TwoProtocolSessions_ExchangeSettingsImmediatelyOnAuthOk()
    {
        byte[] secret = AuthHelper.GenerateSecret();
        var aToB = Channel.CreateUnbounded<byte[]>();
        var bToA = Channel.CreateUnbounded<byte[]>();
        var tA = new PipeTransport(bToA, aToB, "a");
        var tB = new PipeTransport(aToB, bToA, "b");

        var pcSession = new ProtocolSession(tA, SessionRole.Initiator, "pc-a", "PC", secret, NullLogger.Instance);
        var phoneSession = new ProtocolSession(tB, SessionRole.Responder, "phone-z", "Phone", secret, NullLogger.Instance);

        var authA = pcSession.StartAndAuthenticateAsync();
        var authB = phoneSession.StartAndAuthenticateAsync();
        Assert.True(await authA);
        Assert.True(await authB);

        var (orchPc, featuresPc, _) = CreateOrchestrator(
            SettingsDocument.Default(version: 1, updatedBy: "pc-a"));
        var (orchPhone, _, _) = CreateOrchestrator(
            SettingsDocument.Default(version: 2, updatedBy: "phone-z")
                .WithFeatureEnabled("phone-z", PcAudioFeature.FeatureId, true));

        var pcAdopted = new TaskCompletionSource<SettingsDocument>(TaskCreationOptions.RunContinuationsAsynchronously);
        orchPc.SettingsChanged += doc =>
        {
            if (doc.Version == 3L && doc.PcAudioEnabled) pcAdopted.TrySetResult(doc);
        };

        await Task.WhenAll(
            orchPc.OnSessionConnectedAsync(pcSession),
            orchPhone.OnSessionConnectedAsync(phoneSession));

        var synced = await pcAdopted.Task.WaitAsync(TimeSpan.FromSeconds(2));
        Assert.True(synced.PcAudioEnabled);
        Assert.Equal(FeatureStatus.Active, featuresPc[PcAudioFeature.FeatureId].State.Status);

        await orchPc.DisposeAsync();
        await orchPhone.DisposeAsync();
        await pcSession.DisposeAsync();
        await phoneSession.DisposeAsync();
    }

    [Fact]
    public async Task OnDemandHidFeatures_StartAndStopViaRemoteControlUnder200ms()
    {
        var (orchestrator, features, _) = CreateOrchestrator();
        var mouse = features[MouseFeature.FeatureId];
        var keyboard = features[KeyboardFeature.FeatureId];
        var session = new FakeSession();

        await orchestrator.OnSessionConnectedAsync(session);
        Assert.Equal(FeatureStatus.Off, mouse.State.Status);
        Assert.Equal(FeatureStatus.Off, keyboard.State.Status);
        Assert.Equal(0, mouse.StartCount);
        Assert.Equal(0, keyboard.StartCount);

        var sw = System.Diagnostics.Stopwatch.StartNew();
        await session.PushIncomingControlAsync(new ControlMessage.StartFeature(MouseFeature.FeatureId, new System.Text.Json.Nodes.JsonObject()));
        var deadline = DateTime.UtcNow.AddMilliseconds(200);
        while (mouse.State.Status != FeatureStatus.Active && DateTime.UtcNow < deadline)
        {
            await Task.Delay(5);
        }
        sw.Stop();
        Assert.Equal(FeatureStatus.Active, mouse.State.Status);
        Assert.True(sw.ElapsedMilliseconds < 200, $"Expected <200ms start, got {sw.ElapsedMilliseconds}ms");

        await session.PushIncomingControlAsync(new ControlMessage.StopFeature(MouseFeature.FeatureId));
        deadline = DateTime.UtcNow.AddMilliseconds(200);
        while (mouse.State.Status != FeatureStatus.Off && DateTime.UtcNow < deadline)
        {
            await Task.Delay(5);
        }
        Assert.Equal(FeatureStatus.Off, mouse.State.Status);

        await session.PushIncomingControlAsync(new ControlMessage.StartFeature(KeyboardFeature.FeatureId, new System.Text.Json.Nodes.JsonObject()));
        deadline = DateTime.UtcNow.AddMilliseconds(200);
        while (keyboard.State.Status != FeatureStatus.Active && DateTime.UtcNow < deadline)
        {
            await Task.Delay(5);
        }
        Assert.Equal(FeatureStatus.Active, keyboard.State.Status);

        await session.PushIncomingControlAsync(new ControlMessage.StopFeature(KeyboardFeature.FeatureId));
        deadline = DateTime.UtcNow.AddMilliseconds(200);
        while (keyboard.State.Status != FeatureStatus.Off && DateTime.UtcNow < deadline)
        {
            await Task.Delay(5);
        }
        Assert.Equal(FeatureStatus.Off, keyboard.State.Status);

        await orchestrator.DisposeAsync();
    }

    [Fact]
    public async Task SetAllAudioEnabledAsync_UpdatesAllThreeAudioFeaturesAtomicallyInOneRevision()
    {
        var (orchestrator, features, store) = CreateOrchestrator();
        var session = new FakeSession();
        await orchestrator.OnSessionConnectedAsync(session);

        long vBefore = orchestrator.CurrentSettings.Version;
        await orchestrator.SetAllAudioEnabledAsync(true);

        var enabledSettings = orchestrator.CurrentSettings;
        Assert.Equal(vBefore + 1, enabledSettings.Version);
        Assert.True(enabledSettings.MicEnabled);
        Assert.True(enabledSettings.PcAudioEnabled);
        Assert.True(enabledSettings.PhoneAudioEnabled);
        Assert.Equal(FeatureStatus.Active, features[MicFeature.FeatureId].State.Status);
        Assert.Equal(FeatureStatus.Active, features[PcAudioFeature.FeatureId].State.Status);
        Assert.Equal(FeatureStatus.Active, features[PhoneAudioFeature.FeatureId].State.Status);

        await orchestrator.SetAllAudioEnabledAsync(false);

        var disabledSettings = await store.GetSharedSettingsAsync();
        Assert.Equal(vBefore + 2, disabledSettings.Version);
        Assert.False(disabledSettings.MicEnabled);
        Assert.False(disabledSettings.PcAudioEnabled);
        Assert.False(disabledSettings.PhoneAudioEnabled);
        Assert.Equal(FeatureStatus.Off, features[MicFeature.FeatureId].State.Status);
        Assert.Equal(FeatureStatus.Off, features[PcAudioFeature.FeatureId].State.Status);
        Assert.Equal(FeatureStatus.Off, features[PhoneAudioFeature.FeatureId].State.Status);

        await orchestrator.DisposeAsync();
    }
}
