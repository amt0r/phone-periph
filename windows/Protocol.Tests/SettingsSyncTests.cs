using System.Text.Json.Nodes;
using Xunit;

namespace PhonePeriph.Protocol.Tests;

public sealed class SettingsSyncTests
{
    public sealed record SyncCase(
        string Name,
        SettingsDocument Local,
        SettingsDocument Remote,
        SettingsMergeDecision ExpectedDecision,
        long ExpectedWinningVersion,
        string ExpectedWinningUpdatedBy,
        bool ExpectedMicEnabled);

    private static SettingsDocument MakeDoc(
        long version,
        string updatedBy,
        bool micEnabled = false,
        double sensitivity = 1.0,
        string? rawOverride = null)
    {
        if (rawOverride is not null)
        {
            var obj = JsonNode.Parse(rawOverride)!.AsObject();
            return new SettingsDocument(version, updatedBy, SettingsDocument.NormalizeContentDoc(obj));
        }

        var json = $$"""
            {
              "features": {
                "mic": { "enabled": {{(micEnabled ? "true" : "false")}}, "source": "MIC", "gain": 1.0 },
                "pcAudio": { "enabled": false },
                "phoneAudio": { "enabled": false }
              },
              "mouse": { "sensitivity": {{sensitivity.ToString(System.Globalization.CultureInfo.InvariantCulture)}}, "deadzone": 0.05 },
              "keyboard": {}
            }
            """;
        var parsed = JsonNode.Parse(json)!.AsObject();
        return new SettingsDocument(version, updatedBy, SettingsDocument.NormalizeContentDoc(parsed));
    }

    public static IEnumerable<object[]> SyncCases()
    {
        const string reorderedContentA = """
            {
              "keyboard": {},
              "mouse": { "deadzone": 0.05, "sensitivity": 1 },
              "features": {
                "phoneAudio": { "enabled": false },
                "pcAudio": { "enabled": false },
                "mic": { "gain": 1, "source": "MIC", "enabled": true }
              }
            }
            """;

        var cases = new[]
        {
            new SyncCase(
                "1. remote.version > local.version, different content -> AdoptRemote",
                MakeDoc(2, "phone-z", micEnabled: false),
                MakeDoc(3, "pc-a", micEnabled: true),
                SettingsMergeDecision.AdoptRemote, 3, "pc-a", true),
            new SyncCase(
                "2. remote.version > local.version, same content -> AdoptRemote",
                MakeDoc(2, "phone-z", micEnabled: true),
                MakeDoc(5, "pc-a", micEnabled: true),
                SettingsMergeDecision.AdoptRemote, 5, "pc-a", true),
            new SyncCase(
                "3. remote.version < local.version, different content -> KeepLocal",
                MakeDoc(4, "pc-a", micEnabled: true),
                MakeDoc(3, "phone-z", micEnabled: false),
                SettingsMergeDecision.KeepLocal, 4, "pc-a", true),
            new SyncCase(
                "4. remote.version < local.version, same content -> KeepLocal",
                MakeDoc(4, "pc-a", micEnabled: false),
                MakeDoc(1, "phone-z", micEnabled: false),
                SettingsMergeDecision.KeepLocal, 4, "pc-a", false),
            new SyncCase(
                "5. same version, identical content, same updatedBy -> NoChange",
                MakeDoc(7, "pc-a", micEnabled: true),
                MakeDoc(7, "pc-a", micEnabled: true),
                SettingsMergeDecision.NoChange, 7, "pc-a", true),
            new SyncCase(
                "6. same version, identical content (reordered keys & 1 vs 1.0), different updatedBy -> NoChange",
                MakeDoc(7, "pc-a", micEnabled: true, sensitivity: 1.0),
                MakeDoc(7, "phone-z", rawOverride: reorderedContentA),
                SettingsMergeDecision.NoChange, 7, "pc-a", true),
            new SyncCase(
                "7. same version, different content, remote.updatedBy > local.updatedBy -> AdoptRemote",
                MakeDoc(7, "pc-a", micEnabled: false),
                MakeDoc(7, "phone-z", micEnabled: true),
                SettingsMergeDecision.AdoptRemote, 7, "phone-z", true),
            new SyncCase(
                "8. same version, different content, remote.updatedBy < local.updatedBy -> KeepLocal",
                MakeDoc(7, "phone-z", micEnabled: true),
                MakeDoc(7, "pc-a", micEnabled: false),
                SettingsMergeDecision.KeepLocal, 7, "phone-z", true),
            new SyncCase(
                "9. same version, different content, equal updatedBy -> KeepLocal",
                MakeDoc(7, "same-id", micEnabled: true),
                MakeDoc(7, "same-id", micEnabled: false),
                SettingsMergeDecision.KeepLocal, 7, "same-id", true),
        };

        foreach (var c in cases)
        {
            yield return [c];
        }
    }

    [Theory]
    [MemberData(nameof(SyncCases))]
    public void MergeRule_TableDrivenCases(SyncCase testCase)
    {
        var result = SettingsSync.Merge(testCase.Local, testCase.Remote);

        Assert.Equal(testCase.ExpectedDecision, result.Decision);
        Assert.Equal(testCase.ExpectedWinningVersion, result.Winning.Version);
        Assert.Equal(testCase.ExpectedWinningUpdatedBy, result.Winning.UpdatedBy);
        Assert.Equal(testCase.ExpectedMicEnabled, result.Winning.MicEnabled);
    }

    [Fact]
    public void LocalEdit_IncrementsVersionSetsUpdatedByAndPreservesUnknownFieldsAtAllLevels()
    {
        const string rawStorage = """
            {
              "version": 3,
              "updatedBy": "pc-a",
              "extraRoot": { "nested": [1, 2, 3] },
              "features": {
                "extraFeature": { "flag": true },
                "mic": { "enabled": false, "source": "MIC", "gain": 1.0, "micCustom": "keep-mic" },
                "pcAudio": { "enabled": false, "pcCustom": 42 },
                "phoneAudio": { "enabled": false, "phoneCustom": "keep-phone" }
              },
              "mouse": { "sensitivity": 1.0, "deadzone": 0.05, "accel": "off" },
              "keyboard": { "layout": "us", "repeatMs": 35 }
            }
            """;

        var initial = SettingsDocument.FromStorageJsonString(rawStorage);
        var edited = initial.LocalEdit("phone-b", b =>
        {
            b.MicEnabled = true;
            b.MicSource = "VOICE_COMMUNICATION";
            b.MicGain = 1.5;
            b.PcAudioEnabled = true;
            b.MouseSensitivity = 2.25;
            b.MouseDeadzone = 0.08;
        });

        Assert.Equal(4L, edited.Version);
        Assert.Equal("phone-b", edited.UpdatedBy);
        Assert.True(edited.MicEnabled);
        Assert.Equal("VOICE_COMMUNICATION", edited.MicSource);
        Assert.Equal(1.5, edited.MicGain, 9);
        Assert.True(edited.PcAudioEnabled);
        Assert.False(edited.PhoneAudioEnabled);
        Assert.Equal(2.25, edited.MouseSensitivity, 9);
        Assert.Equal(0.08, edited.MouseDeadzone, 9);

        var reparsed = SettingsDocument.FromStorageJsonString(edited.ToStorageJsonString());
        var content = reparsed.ContentDoc;
        Assert.True(JsonNode.DeepEquals(JsonNode.Parse("""{"nested":[1,2,3]}"""), content["extraRoot"]));
        var features = content["features"]!.AsObject();
        Assert.True(features["extraFeature"]!["flag"]!.GetValue<bool>());
        Assert.Equal("keep-mic", features["mic"]!["micCustom"]!.GetValue<string>());
        Assert.Equal(42, features["pcAudio"]!["pcCustom"]!.GetValue<int>());
        Assert.Equal("keep-phone", features["phoneAudio"]!["phoneCustom"]!.GetValue<string>());
        Assert.Equal("off", content["mouse"]!["accel"]!.GetValue<string>());
        Assert.Equal("us", content["keyboard"]!["layout"]!.GetValue<string>());
        Assert.Equal(35, content["keyboard"]!["repeatMs"]!.GetValue<int>());
    }

    [Fact]
    public void DisconnectedEdits_MergeSymmetricallyOnReconnect()
    {
        var @base = SettingsDocument.Default(version: 5, updatedBy: "pc-a");

        var phoneOnly = @base.WithFeatureEnabled("phone-b", SettingsDocument.FeatureMic, true);
        Assert.Equal(SettingsMergeDecision.AdoptRemote, SettingsSync.Merge(@base, phoneOnly).Decision);
        Assert.Equal(SettingsMergeDecision.KeepLocal, SettingsSync.Merge(phoneOnly, @base).Decision);

        var pcOffline = @base.WithMouseSensitivity("device-a", 1.8);
        var phoneOffline = @base.WithFeatureEnabled("device-z", SettingsDocument.FeaturePhoneAudio, true);

        var pcView = SettingsSync.Merge(pcOffline, phoneOffline);
        var phoneView = SettingsSync.Merge(phoneOffline, pcOffline);

        Assert.Equal(SettingsMergeDecision.AdoptRemote, pcView.Decision);
        Assert.Equal(SettingsMergeDecision.KeepLocal, phoneView.Decision);
        Assert.Equal(pcView.Winning, phoneView.Winning);
        Assert.Equal(6L, pcView.Winning.Version);
        Assert.Equal("device-z", pcView.Winning.UpdatedBy);
        Assert.True(pcView.Winning.PhoneAudioEnabled);
        Assert.Equal(1.0, pcView.Winning.MouseSensitivity, 9);
    }

    [Fact]
    public void WireRoundTrip_PreservesKnownAndUnknownFields()
    {
        var original = SettingsDocument.FromStorageJsonString("""
            {
              "version": 9,
              "updatedBy": "pc-win11",
              "customRoot": "hello",
              "features": {
                "mic": { "enabled": true, "source": "VOICE_COMMUNICATION", "gain": 1.25, "extra": 7 },
                "pcAudio": { "enabled": true },
                "phoneAudio": { "enabled": false }
              },
              "mouse": { "sensitivity": 1.75, "deadzone": 0.02 },
              "keyboard": { "future": true }
            }
            """);

        byte[] wireBytes = ControlJson.Encode(original.ToControlMessage());
        var decoded = Assert.IsType<ControlMessage.Settings>(ControlJson.Decode(wireBytes));
        var roundtripped = SettingsDocument.FromControlMessage(decoded);

        Assert.Equal(9L, roundtripped.Version);
        Assert.Equal("pc-win11", roundtripped.UpdatedBy);
        Assert.True(roundtripped.MicEnabled);
        Assert.Equal("VOICE_COMMUNICATION", roundtripped.MicSource);
        Assert.Equal(1.25, roundtripped.MicGain, 9);
        Assert.True(roundtripped.PcAudioEnabled);
        Assert.False(roundtripped.PhoneAudioEnabled);
        Assert.Equal(1.75, roundtripped.MouseSensitivity, 9);
        Assert.Equal(0.02, roundtripped.MouseDeadzone, 9);
        Assert.Equal("hello", roundtripped.ContentDoc["customRoot"]!.GetValue<string>());
        Assert.Equal(7, roundtripped.ContentDoc["features"]!["mic"]!["extra"]!.GetValue<int>());
        Assert.True(roundtripped.ContentDoc["keyboard"]!["future"]!.GetValue<bool>());
    }

    [Fact]
    public void AudioTransportMouseExtendedSettings_NormalizeClampPresetsAndPreserveUnknownFields()
    {
        const string raw = """
            {
              "version": 12,
              "updatedBy": "phone-01",
              "audio": {
                "codec": "PCM16",
                "frameDurationMs": 15,
                "micBitrateKbps": 999,
                "audioBitrateKbps": 10,
                "opusComplexity": 99,
                "opusFec": false,
                "jitterTargetMs": 5,
                "customAudio": "keep-audio"
              },
              "transport": {
                "preferUdpMedia": false,
                "customTransport": 123
              },
              "mouse": {
                "sensitivity": 1.5,
                "deadzone": 0.04,
                "pollIntervalMs": 1
              }
            }
            """;

        var normalized = SettingsDocument.FromStorageJsonString(raw);
        Assert.Equal("pcm16", normalized.AudioCodec);
        Assert.Equal(20, normalized.AudioFrameDurationMs);
        Assert.Equal(128, normalized.MicBitrateKbps);
        Assert.Equal(32, normalized.AudioBitrateKbps);
        Assert.Equal(10, normalized.OpusComplexity);
        Assert.False(normalized.OpusFec);
        Assert.Equal(20, normalized.JitterTargetMs);
        Assert.False(normalized.TransportPreferUdpMedia);
        Assert.Equal(4, normalized.MousePollIntervalMs);

        byte[] wireBytes = ControlJson.Encode(normalized.ToControlMessage());
        var roundtripped = SettingsDocument.FromControlMessage(Assert.IsType<ControlMessage.Settings>(ControlJson.Decode(wireBytes)));
        Assert.Equal("keep-audio", roundtripped.ContentDoc["audio"]!["customAudio"]!.GetValue<string>());
        Assert.Equal(123, roundtripped.ContentDoc["transport"]!["customTransport"]!.GetValue<int>());

        var lowLat = roundtripped.WithPreset("pc-01", SettingsPreset.LowLatency);
        Assert.Equal(13L, lowLat.Version);
        Assert.Equal("opus", lowLat.AudioCodec);
        Assert.Equal(10, lowLat.AudioFrameDurationMs);
        Assert.Equal(48, lowLat.MicBitrateKbps);
        Assert.Equal(128, lowLat.AudioBitrateKbps);
        Assert.Equal(5, lowLat.OpusComplexity);
        Assert.False(lowLat.OpusFec);
        Assert.Equal(20, lowLat.JitterTargetMs);
        Assert.True(lowLat.TransportPreferUdpMedia);
        Assert.Equal(4, lowLat.MousePollIntervalMs);

        var hq = lowLat.WithPreset("pc-01", SettingsPreset.HighQuality);
        Assert.Equal("opus", hq.AudioCodec);
        Assert.Equal(20, hq.AudioFrameDurationMs);
        Assert.Equal(96, hq.MicBitrateKbps);
        Assert.Equal(256, hq.AudioBitrateKbps);
        Assert.Equal(10, hq.OpusComplexity);
        Assert.True(hq.OpusFec);
        Assert.Equal(60, hq.JitterTargetMs);
        Assert.Equal(8, hq.MousePollIntervalMs);

        var pcm = hq.WithPreset("phone-01", SettingsPreset.LosslessPcm16);
        Assert.Equal("pcm16", pcm.AudioCodec);
        Assert.Equal(40, pcm.JitterTargetMs);

        var balanced = pcm.WithPreset("phone-01", SettingsPreset.Balanced);
        Assert.Equal("opus", balanced.AudioCodec);
        Assert.Equal(32, balanced.MicBitrateKbps);
        Assert.Equal(96, balanced.AudioBitrateKbps);
        Assert.Equal(60, balanced.JitterTargetMs);
    }
}
