using System.Globalization;
using System.Text.Json;
using System.Text.Json.Nodes;

namespace PhonePeriph.Protocol;

public enum SettingsPreset
{
    LowLatency,
    Balanced,
    HighQuality,
    LosslessPcm16,
}

/// <summary>
/// Shared settings document synchronized between PC (<c>config.json</c>) and Phone (Room) via <see cref="ControlMessage.Settings"/>.
///
/// Schema:
/// <c>{ version, updatedBy, features: { mic: {enabled, source, gain}, pcAudio: {enabled}, phoneAudio: {enabled} }, audio: {codec, frameDurationMs, micBitrateKbps, audioBitrateKbps, opusComplexity, opusFec, jitterTargetMs}, transport: {preferUdpMedia}, mouse: {sensitivity, deadzone, pollIntervalMs}, keyboard: {} }</c>
/// Unknown fields at every nesting level are preserved across reads, local edits, and wire round-trips.
/// </summary>
public sealed class SettingsDocument : IEquatable<SettingsDocument>
{
    public const string FeatureMic = "mic";
    public const string FeaturePcAudio = "pcAudio";
    public const string FeaturePhoneAudio = "phoneAudio";

    public const string KeyVersion = "version";
    public const string KeyUpdatedBy = "updatedBy";
    public const string KeyFeatures = "features";
    public const string KeyAudio = "audio";
    public const string KeyTransport = "transport";
    public const string KeyMouse = "mouse";
    public const string KeyKeyboard = "keyboard";
    public const string KeyEnabled = "enabled";
    public const string KeySource = "source";
    public const string KeyGain = "gain";
    public const string KeyCodec = "codec";
    public const string KeyFrameDurationMs = "frameDurationMs";
    public const string KeyMicBitrateKbps = "micBitrateKbps";
    public const string KeyAudioBitrateKbps = "audioBitrateKbps";
    public const string KeyOpusComplexity = "opusComplexity";
    public const string KeyOpusFec = "opusFec";
    public const string KeyJitterTargetMs = "jitterTargetMs";
    public const string KeyPreferUdpMedia = "preferUdpMedia";
    public const string KeySensitivity = "sensitivity";
    public const string KeyDeadzone = "deadzone";
    public const string KeyPollIntervalMs = "pollIntervalMs";

    public const bool DefaultMicEnabled = false;
    public const string DefaultMicSource = "MIC";
    public const double DefaultMicGain = 1.0;
    public const bool DefaultPcAudioEnabled = false;
    public const bool DefaultPhoneAudioEnabled = false;
    public const string DefaultAudioCodec = AudioParams.CodecOpus;
    public const int DefaultAudioFrameDurationMs = 20;
    public const int DefaultMicBitrateKbps = 32;
    public const int DefaultAudioBitrateKbps = 96;
    public const int DefaultOpusComplexity = 5;
    public const bool DefaultOpusFec = true;
    public const int DefaultJitterTargetMs = 60;
    public const bool DefaultPreferUdpMedia = true;
    public const double DefaultMouseSensitivity = 1.0;
    public const double DefaultMouseDeadzone = 0.05;
    public const int DefaultMousePollIntervalMs = 8;

    public const int MinMicBitrateKbps = 16;
    public const int MaxMicBitrateKbps = 128;
    public const int MinAudioBitrateKbps = 32;
    public const int MaxAudioBitrateKbps = 256;
    public const int MinOpusComplexity = 0;
    public const int MaxOpusComplexity = 10;
    public const int MinJitterTargetMs = 20;
    public const int MaxJitterTargetMs = 160;
    public const int MinMousePollIntervalMs = 4;
    public const int MaxMousePollIntervalMs = 32;

    private readonly JsonObject _contentDoc;

    public SettingsDocument(long version, string updatedBy, JsonObject contentDoc)
    {
        Version = version;
        UpdatedBy = updatedBy ?? string.Empty;
        _contentDoc = (JsonObject)(contentDoc ?? throw new ArgumentNullException(nameof(contentDoc))).DeepClone();
    }

    public long Version { get; }
    public string UpdatedBy { get; }
    public JsonObject ContentDoc => (JsonObject)_contentDoc.DeepClone();

    private JsonObject FeaturesObj => _contentDoc[KeyFeatures] as JsonObject ?? new JsonObject();
    private JsonObject MicObj => FeaturesObj[FeatureMic] as JsonObject ?? new JsonObject();
    private JsonObject PcAudioObj => FeaturesObj[FeaturePcAudio] as JsonObject ?? new JsonObject();
    private JsonObject PhoneAudioObj => FeaturesObj[FeaturePhoneAudio] as JsonObject ?? new JsonObject();
    private JsonObject AudioObj => _contentDoc[KeyAudio] as JsonObject ?? new JsonObject();
    private JsonObject TransportObj => _contentDoc[KeyTransport] as JsonObject ?? new JsonObject();
    private JsonObject MouseObj => _contentDoc[KeyMouse] as JsonObject ?? new JsonObject();

    public bool MicEnabled => ReadBool(MicObj[KeyEnabled], DefaultMicEnabled);
    public string MicSource => ReadString(MicObj[KeySource], DefaultMicSource);
    public double MicGain => ReadDouble(MicObj[KeyGain], DefaultMicGain);
    public bool PcAudioEnabled => ReadBool(PcAudioObj[KeyEnabled], DefaultPcAudioEnabled);
    public bool PhoneAudioEnabled => ReadBool(PhoneAudioObj[KeyEnabled], DefaultPhoneAudioEnabled);
    public string AudioCodec => NormalizeAudioCodec(ReadString(AudioObj[KeyCodec], DefaultAudioCodec));
    public int AudioFrameDurationMs => NormalizeFrameDurationMs(ReadInt(AudioObj[KeyFrameDurationMs], DefaultAudioFrameDurationMs));
    public int MicBitrateKbps => Math.Clamp(ReadInt(AudioObj[KeyMicBitrateKbps], DefaultMicBitrateKbps), MinMicBitrateKbps, MaxMicBitrateKbps);
    public int AudioBitrateKbps => Math.Clamp(ReadInt(AudioObj[KeyAudioBitrateKbps], DefaultAudioBitrateKbps), MinAudioBitrateKbps, MaxAudioBitrateKbps);
    public int OpusComplexity => Math.Clamp(ReadInt(AudioObj[KeyOpusComplexity], DefaultOpusComplexity), MinOpusComplexity, MaxOpusComplexity);
    public bool OpusFec => ReadBool(AudioObj[KeyOpusFec], DefaultOpusFec);
    public int JitterTargetMs => Math.Clamp(ReadInt(AudioObj[KeyJitterTargetMs], DefaultJitterTargetMs), MinJitterTargetMs, MaxJitterTargetMs);
    public bool TransportPreferUdpMedia => ReadBool(TransportObj[KeyPreferUdpMedia], DefaultPreferUdpMedia);
    public double MouseSensitivity => ReadDouble(MouseObj[KeySensitivity], DefaultMouseSensitivity);
    public double MouseDeadzone => ReadDouble(MouseObj[KeyDeadzone], DefaultMouseDeadzone);
    public int MousePollIntervalMs => Math.Clamp(ReadInt(MouseObj[KeyPollIntervalMs], DefaultMousePollIntervalMs), MinMousePollIntervalMs, MaxMousePollIntervalMs);

    public bool IsFeatureEnabled(string featureId) => featureId switch
    {
        FeatureMic => MicEnabled,
        FeaturePcAudio => PcAudioEnabled,
        FeaturePhoneAudio => PhoneAudioEnabled,
        _ => FeaturesObj[featureId] is JsonObject obj && ReadBool(obj[KeyEnabled], false),
    };

    public SettingsDocument LocalEdit(string deviceId, Action<SettingsDocumentBuilder> transform)
    {
        ArgumentNullException.ThrowIfNull(transform);
        var builder = new SettingsDocumentBuilder(
            micEnabled: MicEnabled,
            micSource: MicSource,
            micGain: MicGain,
            pcAudioEnabled: PcAudioEnabled,
            phoneAudioEnabled: PhoneAudioEnabled,
            audioCodec: AudioCodec,
            audioFrameDurationMs: AudioFrameDurationMs,
            micBitrateKbps: MicBitrateKbps,
            audioBitrateKbps: AudioBitrateKbps,
            opusComplexity: OpusComplexity,
            opusFec: OpusFec,
            jitterTargetMs: JitterTargetMs,
            transportPreferUdpMedia: TransportPreferUdpMedia,
            mouseSensitivity: MouseSensitivity,
            mouseDeadzone: MouseDeadzone,
            mousePollIntervalMs: MousePollIntervalMs);
        transform(builder);

        var updatedDoc = BuildNormalizedDoc(
            rawDoc: _contentDoc,
            micEnabled: builder.MicEnabled,
            micSource: builder.MicSource,
            micGain: builder.MicGain,
            pcAudioEnabled: builder.PcAudioEnabled,
            phoneAudioEnabled: builder.PhoneAudioEnabled,
            audioCodec: NormalizeAudioCodec(builder.AudioCodec),
            audioFrameDurationMs: NormalizeFrameDurationMs(builder.AudioFrameDurationMs),
            micBitrateKbps: Math.Clamp(builder.MicBitrateKbps, MinMicBitrateKbps, MaxMicBitrateKbps),
            audioBitrateKbps: Math.Clamp(builder.AudioBitrateKbps, MinAudioBitrateKbps, MaxAudioBitrateKbps),
            opusComplexity: Math.Clamp(builder.OpusComplexity, MinOpusComplexity, MaxOpusComplexity),
            opusFec: builder.OpusFec,
            jitterTargetMs: Math.Clamp(builder.JitterTargetMs, MinJitterTargetMs, MaxJitterTargetMs),
            transportPreferUdpMedia: builder.TransportPreferUdpMedia,
            mouseSensitivity: builder.MouseSensitivity,
            mouseDeadzone: builder.MouseDeadzone,
            mousePollIntervalMs: Math.Clamp(builder.MousePollIntervalMs, MinMousePollIntervalMs, MaxMousePollIntervalMs));

        return new SettingsDocument(Version + 1L, deviceId, updatedDoc);
    }

    public SettingsDocument WithFeatureEnabled(string deviceId, string featureId, bool enabled) =>
        LocalEdit(deviceId, b => b.SetFeatureEnabled(featureId, enabled));

    public SettingsDocument WithMicSource(string deviceId, string source) =>
        LocalEdit(deviceId, b => b.MicSource = source);

    public SettingsDocument WithMicGain(string deviceId, double gain) =>
        LocalEdit(deviceId, b => b.MicGain = gain);

    public SettingsDocument WithAudioCodec(string deviceId, string codec) =>
        LocalEdit(deviceId, b => b.AudioCodec = codec);

    public SettingsDocument WithAudioFrameDurationMs(string deviceId, int frameDurationMs) =>
        LocalEdit(deviceId, b => b.AudioFrameDurationMs = frameDurationMs);

    public SettingsDocument WithMicBitrateKbps(string deviceId, int bitrateKbps) =>
        LocalEdit(deviceId, b => b.MicBitrateKbps = bitrateKbps);

    public SettingsDocument WithAudioBitrateKbps(string deviceId, int bitrateKbps) =>
        LocalEdit(deviceId, b => b.AudioBitrateKbps = bitrateKbps);

    public SettingsDocument WithOpusComplexity(string deviceId, int complexity) =>
        LocalEdit(deviceId, b => b.OpusComplexity = complexity);

    public SettingsDocument WithOpusFec(string deviceId, bool enabled) =>
        LocalEdit(deviceId, b => b.OpusFec = enabled);

    public SettingsDocument WithJitterTargetMs(string deviceId, int targetMs) =>
        LocalEdit(deviceId, b => b.JitterTargetMs = targetMs);

    public SettingsDocument WithPreferUdpMedia(string deviceId, bool preferUdp) =>
        LocalEdit(deviceId, b => b.TransportPreferUdpMedia = preferUdp);

    public SettingsDocument WithMouseSensitivity(string deviceId, double sensitivity) =>
        LocalEdit(deviceId, b => b.MouseSensitivity = sensitivity);

    public SettingsDocument WithMouseDeadzone(string deviceId, double deadzone) =>
        LocalEdit(deviceId, b => b.MouseDeadzone = deadzone);

    public SettingsDocument WithMousePollIntervalMs(string deviceId, int pollIntervalMs) =>
        LocalEdit(deviceId, b => b.MousePollIntervalMs = pollIntervalMs);

    public SettingsDocument WithPreset(string deviceId, SettingsPreset preset) =>
        LocalEdit(deviceId, b => b.ApplyPreset(preset));

    public ControlMessage.Settings ToControlMessage() =>
        new(Version, UpdatedBy, ContentDoc);

    public JsonObject ToStorageJsonObject()
    {
        var obj = new JsonObject
        {
            [KeyVersion] = Version,
            [KeyUpdatedBy] = UpdatedBy,
        };
        foreach (var kvp in _contentDoc)
        {
            if (kvp.Key is KeyVersion or KeyUpdatedBy) continue;
            obj[kvp.Key] = kvp.Value?.DeepClone();
        }
        return obj;
    }

    public string ToStorageJsonString() => ToStorageJsonObject().ToJsonString();

    public static SettingsDocument Default(long version = 0L, string updatedBy = "") =>
        new(version, updatedBy, NormalizeContentDoc(new JsonObject()));

    public static SettingsDocument FromControlMessage(ControlMessage.Settings msg)
    {
        ArgumentNullException.ThrowIfNull(msg);
        return new SettingsDocument(msg.Version, msg.UpdatedBy, NormalizeContentDoc(msg.Doc));
    }

    public static SettingsDocument FromStorageJsonString(string jsonText)
    {
        ArgumentNullException.ThrowIfNull(jsonText);
        JsonNode? root;
        try
        {
            root = JsonNode.Parse(jsonText);
        }
        catch (JsonException ex)
        {
            throw new ProtocolException("Malformed settings JSON", ex);
        }
        if (root is not JsonObject obj)
        {
            throw new ProtocolException("Settings JSON root must be an object");
        }
        return FromStorageJsonObject(obj);
    }

    public static SettingsDocument FromStorageJsonObject(JsonObject root)
    {
        ArgumentNullException.ThrowIfNull(root);
        long version = ReadInt64(root[KeyVersion], 0L);
        string updatedBy = ReadString(root[KeyUpdatedBy], string.Empty);

        var content = new JsonObject();
        var legacyDoc = root["doc"] as JsonObject;
        bool unwrapLegacy = legacyDoc is not null && !root.ContainsKey(KeyFeatures);
        if (unwrapLegacy)
        {
            foreach (var kvp in legacyDoc!)
            {
                if (kvp.Key is KeyVersion or KeyUpdatedBy) continue;
                content[kvp.Key] = kvp.Value?.DeepClone();
            }
        }
        foreach (var kvp in root)
        {
            if (kvp.Key is KeyVersion or KeyUpdatedBy) continue;
            if (unwrapLegacy && kvp.Key == "doc") continue;
            content[kvp.Key] = kvp.Value?.DeepClone();
        }

        return new SettingsDocument(version, updatedBy, NormalizeContentDoc(content));
    }

    public static string NormalizeAudioCodec(string? codec) =>
        string.Equals(codec?.Trim(), AudioParams.CodecPcm16, StringComparison.OrdinalIgnoreCase)
            ? AudioParams.CodecPcm16
            : AudioParams.CodecOpus;

    public static int NormalizeFrameDurationMs(int durationMs) => durationMs switch
    {
        10 or 20 or 40 => durationMs,
        _ => DefaultAudioFrameDurationMs,
    };

    public static JsonObject NormalizeContentDoc(JsonObject rawDoc)
    {
        ArgumentNullException.ThrowIfNull(rawDoc);
        var featuresObj = rawDoc[KeyFeatures] as JsonObject ?? new JsonObject();
        var micObj = featuresObj[FeatureMic] as JsonObject ?? new JsonObject();
        var pcAudioObj = featuresObj[FeaturePcAudio] as JsonObject ?? new JsonObject();
        var phoneAudioObj = featuresObj[FeaturePhoneAudio] as JsonObject ?? new JsonObject();
        var audioObj = rawDoc[KeyAudio] as JsonObject ?? new JsonObject();
        var transportObj = rawDoc[KeyTransport] as JsonObject ?? new JsonObject();
        var mouseObj = rawDoc[KeyMouse] as JsonObject ?? new JsonObject();

        return BuildNormalizedDoc(
            rawDoc: rawDoc,
            micEnabled: ReadBool(micObj[KeyEnabled], DefaultMicEnabled),
            micSource: ReadString(micObj[KeySource], DefaultMicSource),
            micGain: ReadDouble(micObj[KeyGain], DefaultMicGain),
            pcAudioEnabled: ReadBool(pcAudioObj[KeyEnabled], DefaultPcAudioEnabled),
            phoneAudioEnabled: ReadBool(phoneAudioObj[KeyEnabled], DefaultPhoneAudioEnabled),
            audioCodec: NormalizeAudioCodec(ReadString(audioObj[KeyCodec], DefaultAudioCodec)),
            audioFrameDurationMs: NormalizeFrameDurationMs(ReadInt(audioObj[KeyFrameDurationMs], DefaultAudioFrameDurationMs)),
            micBitrateKbps: Math.Clamp(ReadInt(audioObj[KeyMicBitrateKbps], DefaultMicBitrateKbps), MinMicBitrateKbps, MaxMicBitrateKbps),
            audioBitrateKbps: Math.Clamp(ReadInt(audioObj[KeyAudioBitrateKbps], DefaultAudioBitrateKbps), MinAudioBitrateKbps, MaxAudioBitrateKbps),
            opusComplexity: Math.Clamp(ReadInt(audioObj[KeyOpusComplexity], DefaultOpusComplexity), MinOpusComplexity, MaxOpusComplexity),
            opusFec: ReadBool(audioObj[KeyOpusFec], DefaultOpusFec),
            jitterTargetMs: Math.Clamp(ReadInt(audioObj[KeyJitterTargetMs], DefaultJitterTargetMs), MinJitterTargetMs, MaxJitterTargetMs),
            transportPreferUdpMedia: ReadBool(transportObj[KeyPreferUdpMedia], DefaultPreferUdpMedia),
            mouseSensitivity: ReadDouble(mouseObj[KeySensitivity], DefaultMouseSensitivity),
            mouseDeadzone: ReadDouble(mouseObj[KeyDeadzone], DefaultMouseDeadzone),
            mousePollIntervalMs: Math.Clamp(ReadInt(mouseObj[KeyPollIntervalMs], DefaultMousePollIntervalMs), MinMousePollIntervalMs, MaxMousePollIntervalMs));
    }

    private static JsonObject BuildNormalizedDoc(
        JsonObject rawDoc,
        bool micEnabled,
        string micSource,
        double micGain,
        bool pcAudioEnabled,
        bool phoneAudioEnabled,
        string audioCodec,
        int audioFrameDurationMs,
        int micBitrateKbps,
        int audioBitrateKbps,
        int opusComplexity,
        bool opusFec,
        int jitterTargetMs,
        bool transportPreferUdpMedia,
        double mouseSensitivity,
        double mouseDeadzone,
        int mousePollIntervalMs)
    {
        var rawFeatures = rawDoc[KeyFeatures] as JsonObject ?? new JsonObject();
        var micObj = CloneObject(rawFeatures[FeatureMic] as JsonObject);
        micObj[KeyEnabled] = micEnabled;
        micObj[KeySource] = micSource;
        micObj[KeyGain] = micGain;

        var pcAudioObj = CloneObject(rawFeatures[FeaturePcAudio] as JsonObject);
        pcAudioObj[KeyEnabled] = pcAudioEnabled;

        var phoneAudioObj = CloneObject(rawFeatures[FeaturePhoneAudio] as JsonObject);
        phoneAudioObj[KeyEnabled] = phoneAudioEnabled;

        var featuresObj = CloneObject(rawFeatures);
        featuresObj[FeatureMic] = micObj;
        featuresObj[FeaturePcAudio] = pcAudioObj;
        featuresObj[FeaturePhoneAudio] = phoneAudioObj;

        var audioObj = CloneObject(rawDoc[KeyAudio] as JsonObject);
        audioObj[KeyCodec] = audioCodec;
        audioObj[KeyFrameDurationMs] = audioFrameDurationMs;
        audioObj[KeyMicBitrateKbps] = micBitrateKbps;
        audioObj[KeyAudioBitrateKbps] = audioBitrateKbps;
        audioObj[KeyOpusComplexity] = opusComplexity;
        audioObj[KeyOpusFec] = opusFec;
        audioObj[KeyJitterTargetMs] = jitterTargetMs;

        var transportObj = CloneObject(rawDoc[KeyTransport] as JsonObject);
        transportObj[KeyPreferUdpMedia] = transportPreferUdpMedia;

        var mouseObj = CloneObject(rawDoc[KeyMouse] as JsonObject);
        mouseObj[KeySensitivity] = mouseSensitivity;
        mouseObj[KeyDeadzone] = mouseDeadzone;
        mouseObj[KeyPollIntervalMs] = mousePollIntervalMs;

        var keyboardObj = CloneObject(rawDoc[KeyKeyboard] as JsonObject);

        var result = new JsonObject();
        foreach (var kvp in rawDoc)
        {
            if (kvp.Key is KeyVersion or KeyUpdatedBy) continue;
            result[kvp.Key] = kvp.Value?.DeepClone();
        }
        result[KeyFeatures] = featuresObj;
        result[KeyAudio] = audioObj;
        result[KeyTransport] = transportObj;
        result[KeyMouse] = mouseObj;
        result[KeyKeyboard] = keyboardObj;
        return result;
    }

    private static JsonObject CloneObject(JsonObject? source) =>
        source is null ? new JsonObject() : (JsonObject)source.DeepClone();

    private static bool ReadBool(JsonNode? node, bool fallback) =>
        node is JsonValue val && val.TryGetValue(out bool b) ? b : fallback;

    private static string ReadString(JsonNode? node, string fallback) =>
        node is JsonValue val && val.TryGetValue(out string? s) && s is not null ? s : fallback;

    private static long ReadInt64(JsonNode? node, long fallback) =>
        node is JsonValue val && val.TryGetValue(out long l) ? l : fallback;

    private static int ReadInt(JsonNode? node, int fallback)
    {
        if (node is not JsonValue val) return fallback;
        if (val.TryGetValue(out string? _)) return fallback;
        if (val.TryGetValue(out int i)) return i;
        if (val.TryGetValue(out long l) && l >= int.MinValue && l <= int.MaxValue) return (int)l;
        if (val.TryGetValue(out double d) && !double.IsNaN(d) && !double.IsInfinity(d)) return (int)Math.Round(d);
        return fallback;
    }

    private static double ReadDouble(JsonNode? node, double fallback)
    {
        if (node is not JsonValue val) return fallback;
        if (val.TryGetValue(out double d) && !double.IsNaN(d) && !double.IsInfinity(d)) return d;
        if (val.TryGetValue(out decimal dec)) return (double)dec;
        if (val.TryGetValue(out long l)) return l;
        return fallback;
    }

    public bool Equals(SettingsDocument? other)
    {
        if (other is null) return false;
        if (ReferenceEquals(this, other)) return true;
        return Version == other.Version
            && string.Equals(UpdatedBy, other.UpdatedBy, StringComparison.Ordinal)
            && SettingsSync.JsonEquals(_contentDoc, other._contentDoc);
    }

    public override bool Equals(object? obj) => Equals(obj as SettingsDocument);

    public override int GetHashCode() => HashCode.Combine(Version, UpdatedBy, _contentDoc.ToJsonString());
}

public sealed class SettingsDocumentBuilder
{
    public SettingsDocumentBuilder(
        bool micEnabled,
        string micSource,
        double micGain,
        bool pcAudioEnabled,
        bool phoneAudioEnabled,
        string audioCodec = SettingsDocument.DefaultAudioCodec,
        int audioFrameDurationMs = SettingsDocument.DefaultAudioFrameDurationMs,
        int micBitrateKbps = SettingsDocument.DefaultMicBitrateKbps,
        int audioBitrateKbps = SettingsDocument.DefaultAudioBitrateKbps,
        int opusComplexity = SettingsDocument.DefaultOpusComplexity,
        bool opusFec = SettingsDocument.DefaultOpusFec,
        int jitterTargetMs = SettingsDocument.DefaultJitterTargetMs,
        bool transportPreferUdpMedia = SettingsDocument.DefaultPreferUdpMedia,
        double mouseSensitivity = SettingsDocument.DefaultMouseSensitivity,
        double mouseDeadzone = SettingsDocument.DefaultMouseDeadzone,
        int mousePollIntervalMs = SettingsDocument.DefaultMousePollIntervalMs)
    {
        MicEnabled = micEnabled;
        MicSource = micSource;
        MicGain = micGain;
        PcAudioEnabled = pcAudioEnabled;
        PhoneAudioEnabled = phoneAudioEnabled;
        AudioCodec = audioCodec;
        AudioFrameDurationMs = audioFrameDurationMs;
        MicBitrateKbps = micBitrateKbps;
        AudioBitrateKbps = audioBitrateKbps;
        OpusComplexity = opusComplexity;
        OpusFec = opusFec;
        JitterTargetMs = jitterTargetMs;
        TransportPreferUdpMedia = transportPreferUdpMedia;
        MouseSensitivity = mouseSensitivity;
        MouseDeadzone = mouseDeadzone;
        MousePollIntervalMs = mousePollIntervalMs;
    }

    public bool MicEnabled { get; set; }
    public string MicSource { get; set; }
    public double MicGain { get; set; }
    public bool PcAudioEnabled { get; set; }
    public bool PhoneAudioEnabled { get; set; }
    public string AudioCodec { get; set; }
    public int AudioFrameDurationMs { get; set; }
    public int MicBitrateKbps { get; set; }
    public int AudioBitrateKbps { get; set; }
    public int OpusComplexity { get; set; }
    public bool OpusFec { get; set; }
    public int JitterTargetMs { get; set; }
    public bool TransportPreferUdpMedia { get; set; }
    public double MouseSensitivity { get; set; }
    public double MouseDeadzone { get; set; }
    public int MousePollIntervalMs { get; set; }

    public void SetFeatureEnabled(string featureId, bool enabled)
    {
        switch (featureId)
        {
            case SettingsDocument.FeatureMic:
                MicEnabled = enabled;
                break;
            case SettingsDocument.FeaturePcAudio:
                PcAudioEnabled = enabled;
                break;
            case SettingsDocument.FeaturePhoneAudio:
                PhoneAudioEnabled = enabled;
                break;
        }
    }

    public void ApplyPreset(SettingsPreset preset)
    {
        switch (preset)
        {
            case SettingsPreset.LowLatency:
                AudioCodec = AudioParams.CodecOpus;
                AudioFrameDurationMs = 10;
                MicBitrateKbps = 48;
                AudioBitrateKbps = 128;
                OpusComplexity = 5;
                OpusFec = false;
                JitterTargetMs = 20;
                TransportPreferUdpMedia = true;
                MousePollIntervalMs = 4;
                break;
            case SettingsPreset.Balanced:
                AudioCodec = AudioParams.CodecOpus;
                AudioFrameDurationMs = 20;
                MicBitrateKbps = 32;
                AudioBitrateKbps = 96;
                OpusComplexity = 5;
                OpusFec = true;
                JitterTargetMs = 60;
                TransportPreferUdpMedia = true;
                MousePollIntervalMs = 8;
                break;
            case SettingsPreset.HighQuality:
                AudioCodec = AudioParams.CodecOpus;
                AudioFrameDurationMs = 20;
                MicBitrateKbps = 96;
                AudioBitrateKbps = 256;
                OpusComplexity = 10;
                OpusFec = true;
                JitterTargetMs = 60;
                TransportPreferUdpMedia = true;
                MousePollIntervalMs = 8;
                break;
            case SettingsPreset.LosslessPcm16:
                AudioCodec = AudioParams.CodecPcm16;
                AudioFrameDurationMs = 20;
                MicBitrateKbps = 64;
                AudioBitrateKbps = 192;
                OpusComplexity = 5;
                OpusFec = true;
                JitterTargetMs = 40;
                TransportPreferUdpMedia = true;
                MousePollIntervalMs = 8;
                break;
        }
    }
}

public enum SettingsMergeDecision
{
    KeepLocal,
    AdoptRemote,
    NoChange,
}

public sealed record SettingsMergeResult(SettingsMergeDecision Decision, SettingsDocument Winning);

public static class SettingsSync
{
    public static SettingsMergeResult Merge(SettingsDocument local, SettingsDocument remote)
    {
        ArgumentNullException.ThrowIfNull(local);
        ArgumentNullException.ThrowIfNull(remote);

        var normalizedRemote = new SettingsDocument(
            remote.Version,
            remote.UpdatedBy,
            SettingsDocument.NormalizeContentDoc(remote.ContentDoc));

        if (normalizedRemote.Version > local.Version)
        {
            return new SettingsMergeResult(SettingsMergeDecision.AdoptRemote, normalizedRemote);
        }

        if (normalizedRemote.Version < local.Version)
        {
            return new SettingsMergeResult(SettingsMergeDecision.KeepLocal, local);
        }

        if (ContentEquals(local, normalizedRemote))
        {
            return new SettingsMergeResult(SettingsMergeDecision.NoChange, local);
        }

        return string.CompareOrdinal(normalizedRemote.UpdatedBy, local.UpdatedBy) > 0
            ? new SettingsMergeResult(SettingsMergeDecision.AdoptRemote, normalizedRemote)
            : new SettingsMergeResult(SettingsMergeDecision.KeepLocal, local);
    }

    public static bool ContentEquals(SettingsDocument a, SettingsDocument b)
    {
        ArgumentNullException.ThrowIfNull(a);
        ArgumentNullException.ThrowIfNull(b);
        return JsonEquals(a.ContentDoc, b.ContentDoc);
    }

    public static bool JsonEquals(JsonNode? a, JsonNode? b)
    {
        if (ReferenceEquals(a, b)) return true;
        if (a is null || b is null) return false;

        if (a is JsonObject objA && b is JsonObject objB)
        {
            if (objA.Count != objB.Count) return false;
            foreach (var kvp in objA)
            {
                if (!objB.TryGetPropertyValue(kvp.Key, out var propB)) return false;
                if (!JsonEquals(kvp.Value, propB)) return false;
            }
            return true;
        }

        if (a is JsonArray arrA && b is JsonArray arrB)
        {
            if (arrA.Count != arrB.Count) return false;
            for (int i = 0; i < arrA.Count; i++)
            {
                if (!JsonEquals(arrA[i], arrB[i])) return false;
            }
            return true;
        }

        if (a is JsonValue valA && b is JsonValue valB)
        {
            return JsonValuesEqual(valA, valB);
        }

        return false;
    }

    private static bool JsonValuesEqual(JsonValue a, JsonValue b)
    {
        using var docA = JsonDocument.Parse(a.ToJsonString());
        using var docB = JsonDocument.Parse(b.ToJsonString());
        var elemA = docA.RootElement;
        var elemB = docB.RootElement;

        if (elemA.ValueKind != elemB.ValueKind)
        {
            return false;
        }

        return elemA.ValueKind switch
        {
            JsonValueKind.String => string.Equals(elemA.GetString(), elemB.GetString(), StringComparison.Ordinal),
            JsonValueKind.True or JsonValueKind.False or JsonValueKind.Null => true,
            JsonValueKind.Number => NumbersEqual(elemA.GetRawText(), elemB.GetRawText(), elemA, elemB),
            _ => string.Equals(elemA.GetRawText(), elemB.GetRawText(), StringComparison.Ordinal),
        };
    }

    private static bool NumbersEqual(string rawA, string rawB, JsonElement elemA, JsonElement elemB)
    {
        if (decimal.TryParse(rawA, NumberStyles.Float, CultureInfo.InvariantCulture, out decimal decA) &&
            decimal.TryParse(rawB, NumberStyles.Float, CultureInfo.InvariantCulture, out decimal decB))
        {
            return decA == decB;
        }

        return elemA.TryGetDouble(out double dA) && elemB.TryGetDouble(out double dB) && dA.Equals(dB);
    }
}
