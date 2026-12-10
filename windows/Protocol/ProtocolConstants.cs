namespace PhonePeriph.Protocol;

/// <summary>
/// Protocol-wide constants defined by docs/PROTOCOL.md.
/// </summary>
public static class ProtocolConstants
{
    public const int ProtocolVersion = 1;
    public const int MinProtocolVersion = 1;

    public const int HeaderSize = 16;
    public const int MaxPayloadLength = 1024 * 1024; // 1 MiB

    public const int NonceLength = 16;
    public const int SecretLength = 32;
    public const int AuthProofLength = 32;
    public const string AuthDomain = "phoneperiph-v1";

    /// <summary>Header flag bit 0: audio gap/silence marker (payload may be empty).</summary>
    public const ushort FlagGapOrSilence = 0x0001;

    public const int AudioFrameDurationMs = 20;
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
