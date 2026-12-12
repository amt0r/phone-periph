using System.Runtime.CompilerServices;
using System.Runtime.InteropServices;
using System.Threading.Channels;
using Microsoft.Extensions.Logging;
using PhonePeriph.Agent.Features;
using PhonePeriph.Agent.Input;
using PhonePeriph.Agent.Logging;
using PhonePeriph.Agent.Session;
using PhonePeriph.Protocol;
using Xunit;

namespace PhonePeriph.Agent.Tests;

public sealed class HidFeaturesTests
{
    private sealed class FakeInputInjector : IInputInjector
    {
        public List<(short Dx, short Dy, short Wheel, byte PrevMask, byte NewMask)> MouseCalls { get; } = new();
        public List<string> UnicodeTexts { get; } = new();
        public List<(ushort Vk, bool IsKeyUp)> VirtualKeys { get; } = new();
        public uint ForceSentOverride { get; set; } = uint.MaxValue;

        public InputSendResult SendMouse(short dx, short dy, short wheel, byte prevButtonsMask, byte newButtonsMask)
        {
            MouseCalls.Add((dx, dy, wheel, prevButtonsMask, newButtonsMask));
            uint sent = ForceSentOverride == uint.MaxValue ? 1u : ForceSentOverride;
            return new InputSendResult(sent, 1u, 0);
        }

        public InputSendResult SendUnicodeText(string text)
        {
            UnicodeTexts.Add(text);
            uint sent = ForceSentOverride == uint.MaxValue ? (uint)(text.Length * 2) : ForceSentOverride;
            return new InputSendResult(sent, (uint)(text.Length * 2), 0);
        }

        public InputSendResult SendVirtualKey(ushort virtualKeyCode, bool isKeyUp)
        {
            VirtualKeys.Add((virtualKeyCode, isKeyUp));
            uint sent = ForceSentOverride == uint.MaxValue ? 1u : ForceSentOverride;
            return new InputSendResult(sent, 1u, 0);
        }
    }

    private sealed class FakeElevationChecker : IForegroundElevationChecker
    {
        public ForegroundWindowInfo? Current { get; set; }
        public ForegroundWindowInfo? CheckForegroundWindow() => Current;
    }

    private sealed class ChannelSession : ISession
    {
        private readonly Dictionary<byte, Channel<Frame>> _channels = new()
        {
            [Channels.Mouse] = Channel.CreateUnbounded<Frame>(),
            [Channels.Keyboard] = Channel.CreateUnbounded<Frame>(),
        };

        public string SessionId { get; } = "hid-test-session";
        public SessionState State => SessionState.Authenticated("phone-1", "OnePlus 11");
        public RttStats RttStats { get; set; } = new(LastMs: 12.0, EwmaMs: 12.0, SampleCount60s: 3, ClockOffsetUs: 1_000_000.0);

        public event Action<SessionState>? StateChanged { add { } remove { } }
        public event Action<RttStats>? RttStatsChanged { add { } remove { } }

        public Task SendFrameAsync(Frame frame, CancellationToken ct = default) => Task.CompletedTask;

        public async IAsyncEnumerable<Frame> IncomingFramesAsync(
            byte channel,
            [EnumeratorCancellation] CancellationToken ct = default)
        {
            if (!_channels.TryGetValue(channel, out var ch)) yield break;
            await foreach (var f in ch.Reader.ReadAllAsync(ct))
            {
                yield return f;
            }
        }

        public ValueTask PushAsync(Frame frame) => _channels[frame.Channel].Writer.WriteAsync(frame);

        public Task CloseAsync(string reason = "closed", CancellationToken ct = default)
        {
            foreach (var ch in _channels.Values) ch.Writer.TryComplete();
            return Task.CompletedTask;
        }
    }

    private sealed class CapturingLogger<T> : ILogger<T>
    {
        public List<(LogLevel Level, string Message)> Entries { get; } = new();
        public IDisposable BeginScope<TState>(TState state) where TState : notnull => NullScope.Instance;
        public bool IsEnabled(LogLevel logLevel) => true;

        public void Log<TState>(
            LogLevel logLevel,
            EventId eventId,
            TState state,
            Exception? exception,
            Func<TState, Exception?, string> formatter)
        {
            lock (Entries) Entries.Add((logLevel, formatter(state, exception)));
        }

        private sealed class NullScope : IDisposable
        {
            public static readonly NullScope Instance = new();
            public void Dispose() { }
        }
    }

    [Fact]
    public void Win32InputStructSize_MatchesNativeAbi()
    {
        int expected = Environment.Is64BitProcess ? 40 : 28;
        Assert.Equal(expected, Marshal.SizeOf<Win32InputInjector.INPUT>());
    }

    [Fact]
    public void Win32InputBuilders_HandleMouseButtonsUnicodeSurrogatesAndExtendedKeys()
    {
        var mouseInputs = Win32InputInjector.BuildMouseInputs(12, -8, 120, 0x00, MouseEvent.ButtonLeft);
        Assert.Equal(3, mouseInputs.Length);
        Assert.Equal(Win32InputInjector.MouseEventfMove, mouseInputs[0].u.mi.dwFlags);
        Assert.Equal(12, mouseInputs[0].u.mi.dx);
        Assert.Equal(-8, mouseInputs[0].u.mi.dy);
        Assert.Equal(Win32InputInjector.MouseEventfLeftDown, mouseInputs[1].u.mi.dwFlags);
        Assert.Equal(Win32InputInjector.MouseEventfWheel, mouseInputs[2].u.mi.dwFlags);
        Assert.Equal(120u, mouseInputs[2].u.mi.mouseData);

        // Emoji 😀 (U+1F600 -> 0xD83D, 0xDE00) must emit [high DOWN, low DOWN, high UP, low UP]
        var emojiInputs = Win32InputInjector.BuildUnicodeTextInputs("😀");
        Assert.Equal(4, emojiInputs.Length);
        Assert.Equal(0, emojiInputs[0].u.ki.wVk);
        Assert.Equal((ushort)0xD83D, emojiInputs[0].u.ki.wScan);
        Assert.Equal(Win32InputInjector.KeyEventfUnicode, emojiInputs[0].u.ki.dwFlags);

        Assert.Equal((ushort)0xDE00, emojiInputs[1].u.ki.wScan);
        Assert.Equal(Win32InputInjector.KeyEventfUnicode, emojiInputs[1].u.ki.dwFlags);

        Assert.Equal((ushort)0xD83D, emojiInputs[2].u.ki.wScan);
        Assert.Equal(Win32InputInjector.KeyEventfUnicode | Win32InputInjector.KeyEventfKeyUp, emojiInputs[2].u.ki.dwFlags);

        Assert.Equal((ushort)0xDE00, emojiInputs[3].u.ki.wScan);
        Assert.Equal(Win32InputInjector.KeyEventfUnicode | Win32InputInjector.KeyEventfKeyUp, emojiInputs[3].u.ki.dwFlags);

        // Arrow Left (VK_LEFT = 0x25) and Delete (VK_DELETE = 0x2E) must include KEYEVENTF_EXTENDEDKEY
        var leftDown = Win32InputInjector.BuildVirtualKeyInput(0x25, isKeyUp: false, scanCode: 0x4B);
        Assert.True((leftDown.u.ki.dwFlags & Win32InputInjector.KeyEventfExtendedKey) != 0);
        Assert.True((leftDown.u.ki.dwFlags & Win32InputInjector.KeyEventfKeyUp) == 0);
    }

    [Fact]
    public async Task MouseFeature_ProcessesFramesReleasesButtonsOnStop_AndLogsUipiOncePerElevatedWindow()
    {
        var injector = new FakeInputInjector();
        var elevation = new FakeElevationChecker
        {
            Current = new ForegroundWindowInfo(new IntPtr(0x1234), 999, "Task Manager", IsElevated: true, "TokenElevation=1")
        };
        var logger = new CapturingLogger<MouseFeature>();
        var feature = new MouseFeature(injector, elevation, logger);
        var session = new ChannelSession();

        await feature.StartAsync(session);
        Assert.Equal(FeatureStatus.Active, feature.State.Status);

        ulong senderTs = (ulong)Math.Max(1.0, OneWayDelayTracker.CurrentPcMonotonicUs() - session.RttStats.ClockOffsetUs!.Value - 6000.0);
        await session.PushAsync(new Frame(Channels.Mouse, 0, 0, senderTs, new MouseEvent(10, -5, 0, MouseEvent.ButtonLeft).Encode()));
        await session.PushAsync(new Frame(Channels.Mouse, 0, 0, senderTs + 8000, new MouseEvent(3, 2, 120, MouseEvent.ButtonLeft).Encode()));

        var deadline = DateTime.UtcNow.AddSeconds(2);
        while (injector.MouseCalls.Count < 2 && DateTime.UtcNow < deadline)
        {
            await Task.Delay(10);
        }

        Assert.Equal(2, injector.MouseCalls.Count);
        Assert.Equal((10, -5, 0, 0, MouseEvent.ButtonLeft), injector.MouseCalls[0]);
        Assert.Equal((3, 2, 120, MouseEvent.ButtonLeft, MouseEvent.ButtonLeft), injector.MouseCalls[1]);

        // UIPI warning logged once for hwnd 0x1234
        lock (logger.Entries)
        {
            Assert.Single(logger.Entries, e => e.Level == LogLevel.Warning && e.Message.Contains("UIPI note"));
        }

        // Stopping while Left button is held must release Left button
        await feature.StopAsync();
        Assert.Equal(FeatureStatus.Off, feature.State.Status);
        Assert.Contains(injector.MouseCalls, c => c.PrevMask == MouseEvent.ButtonLeft && c.NewMask == 0);
        await session.CloseAsync();
    }

    [Fact]
    public async Task KeyboardFeature_DispatchesTextAndKeysAndReleasesHeldKeysOnStop()
    {
        var injector = new FakeInputInjector();
        var elevation = new FakeElevationChecker();
        var logger = new CapturingLogger<KeyboardFeature>();
        var feature = new KeyboardFeature(injector, elevation, logger);
        var session = new ChannelSession();

        await feature.StartAsync(session);
        Assert.Equal(FeatureStatus.Active, feature.State.Status);

        ulong senderTs = (ulong)Math.Max(1.0, OneWayDelayTracker.CurrentPcMonotonicUs() - session.RttStats.ClockOffsetUs!.Value - 5000.0);
        await session.PushAsync(new Frame(Channels.Keyboard, 0, 0, senderTs, new KeyboardEvent.Text("Hi 😀").Encode()));
        await session.PushAsync(new Frame(Channels.Keyboard, 0, 0, senderTs + 1000, new KeyboardEvent.KeyDown(0x11).Encode())); // Ctrl down
        await session.PushAsync(new Frame(Channels.Keyboard, 0, 0, senderTs + 2000, new KeyboardEvent.Unknown(99, [1, 2]).Encode()));

        var deadline = DateTime.UtcNow.AddSeconds(2);
        while ((injector.UnicodeTexts.Count < 1 || injector.VirtualKeys.Count < 1) && DateTime.UtcNow < deadline)
        {
            await Task.Delay(10);
        }

        Assert.Equal(["Hi 😀"], injector.UnicodeTexts);
        Assert.Contains(((ushort)0x11, false), injector.VirtualKeys);

        // Stop while Ctrl (0x11) is still held must emit KeyUp(0x11)
        await feature.StopAsync();
        Assert.Contains(((ushort)0x11, true), injector.VirtualKeys);
        await session.CloseAsync();
    }
}
