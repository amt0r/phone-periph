namespace PhonePeriph.Protocol;

/// <summary>
/// Protocol-wide constants defined by docs/PROTOCOL.md.
/// </summary>
public static class ProtocolConstants
{
    public const int ProtocolVersion = 2;
    public const int MinProtocolVersion = 1;

    public const int HeaderSize = 16;
    public const int MaxPayloadLength = 1024 * 1024; // 1 MiB

    public const int NonceLength = 16;
    public const int SecretLength = 32;
    public const int AuthProofLength = 32;
    public const string AuthDomain = "phoneperiph-v1";
    public const string UdpKdfDomain = "phoneperiph-udp-v2";
    public const string UsbWakeMagic = "PPW2";

    public const string AuthFailReasonBusy = "busy";
    public const string ByeReasonSwitchedToOtherDevice = "switched_to_other_device";
    public const string ByeReasonPcShutdown = "pc_shutdown";
    public const string ByeReasonAgentStopped = "agent_stopped";

    public static bool IsPcShutdownByeReason(string? reason) =>
        string.Equals(reason, ByeReasonPcShutdown, StringComparison.Ordinal) ||
        string.Equals(reason, ByeReasonAgentStopped, StringComparison.Ordinal);

    public static string FormatBusyAuthFailReason(string? activePeerName) =>
        string.IsNullOrWhiteSpace(activePeerName)
            ? AuthFailReasonBusy
            : $"{AuthFailReasonBusy}:{activePeerName.Trim()}";

    public static bool IsBusyAuthFailReason(string? reason) =>
        !string.IsNullOrEmpty(reason) &&
        (string.Equals(reason, AuthFailReasonBusy, StringComparison.Ordinal) ||
         reason.StartsWith(AuthFailReasonBusy + ":", StringComparison.Ordinal));

    public static string? ExtractBusyPeerName(string? reason)
    {
        if (string.IsNullOrEmpty(reason) || !reason.StartsWith(AuthFailReasonBusy + ":", StringComparison.Ordinal))
        {
            return null;
        }
        string peerName = reason[(AuthFailReasonBusy.Length + 1)..].Trim();
        return peerName.Length > 0 ? peerName : null;
    }

    /// <summary>Header flag bit 0: audio gap/silence marker (payload may be empty).</summary>
    public const ushort FlagGapOrSilence = 0x0001;

    /// <summary>Header flag bit 1: sender hint to transmit frame over reliable TLS TCP instead of UDP.</summary>
    public const ushort FlagReliable = 0x0002;

    public const int AudioFrameDurationMs = 20;

    public const int DefaultLegacyPhonePort = 47800;
    public const int DefaultPcTlsPort = 47801;
    public const int DefaultUdpMediaPort = 47802;
    public const int DefaultUsbWakePort = 47803;
    public const int MaxUdpFrameBytes = 1200;
    public static readonly Guid BlePresenceServiceUuid = new("7b8f4c10-9a2e-4f3b-8c1d-5e6a7b8c9d01");
    public const ushort BleManufacturerId = 0x1337;
    public const string BlePresencePayload = "PhonePeriph";

    public static readonly IReadOnlyList<string> DefaultV2Caps =
    [
        "mic",
        "pcAudio",
        "phoneAudio",
        "mouse",
        "keyboard",
        "opus",
        "udp",
        "tls",
        "reverse"
    ];
}

public static class FrameKinds
{
    public const byte Default = 0;
    public const byte AudioOpus = 1;
    public const byte UdpProbe = 2;
    public const byte UdpProbeAck = 3;
}

/// <summary>
/// Logical channel numbers (0..255). Unknown channels must be ignored, never fatal.
/// </summary>
public static class Channels
{
    public const byte Control = 0;
    public const byte Mic = 1;
    public const byte PcAudio = 2;
    public const byte PhoneAudio = 3;
    public const byte Mouse = 4;
    public const byte Keyboard = 5;
    public const byte FirstVideoChannel = 16;

    public static bool IsKnownMvpChannel(byte channel) => channel <= Keyboard;

    public static bool IsAudioChannel(byte channel) => channel is >= Mic and <= PhoneAudio;

    public static bool IsVideoReserved(byte channel) => channel >= FirstVideoChannel;
}

/// <summary>
/// Raised on fatal wire-protocol violations (e.g., payload > 1 MiB, malformed control JSON, invalid handshake inputs).
/// </summary>
public sealed class ProtocolException : Exception
{
    public ProtocolException(string message) : base(message) { }

    public ProtocolException(string message, Exception innerException) : base(message, innerException) { }
}
