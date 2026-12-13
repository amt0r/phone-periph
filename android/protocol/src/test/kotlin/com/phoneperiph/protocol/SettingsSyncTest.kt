package com.phoneperiph.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsSyncTest {
    private data class SyncCase(
        val name: String,
        val local: SettingsDocument,
        val remote: SettingsDocument,
        val expectedDecision: SettingsMergeDecision,
        val expectedWinningVersion: Long,
        val expectedWinningUpdatedBy: String,
        val expectedMicEnabled: Boolean,
    )

    private fun doc(
        version: Long,
        updatedBy: String,
        micEnabled: Boolean = false,
        sensitivity: Double = 1.0,
        rawOverride: String? = null,
    ): SettingsDocument {
        if (rawOverride != null) {
            val obj = Json.parseToJsonElement(rawOverride).jsonObject
            return SettingsDocument(version, updatedBy, SettingsDocument.normalizeContentDoc(obj))
        }
        return SettingsDocument.default(version, updatedBy).let { base ->
            val updated = SettingsDocument.normalizeContentDoc(
                Json.parseToJsonElement(
                    """
                    {
                      "features": {
                        "mic": { "enabled": $micEnabled, "source": "MIC", "gain": 1.0 },
                        "pcAudio": { "enabled": false },
                        "phoneAudio": { "enabled": false }
                      },
                      "mouse": { "sensitivity": $sensitivity, "deadzone": 0.05 },
                      "keyboard": {}
                    }
                    """.trimIndent()
                ).jsonObject
            )
            base.copy(contentDoc = updated)
        }
    }

    @Test
    fun mergeRule_tableDrivenCases() {
        val reorderedContentA = """
            {
              "keyboard": {},
              "mouse": { "deadzone": 0.05, "sensitivity": 1 },
              "features": {
                "phoneAudio": { "enabled": false },
                "pcAudio": { "enabled": false },
                "mic": { "gain": 1, "source": "MIC", "enabled": true }
              }
            }
        """.trimIndent()

        val cases = listOf(
            SyncCase(
                name = "1. remote.version > local.version, different content -> ADOPT_REMOTE",
                local = doc(version = 2, updatedBy = "phone-z", micEnabled = false),
                remote = doc(version = 3, updatedBy = "pc-a", micEnabled = true),
                expectedDecision = SettingsMergeDecision.ADOPT_REMOTE,
                expectedWinningVersion = 3,
                expectedWinningUpdatedBy = "pc-a",
                expectedMicEnabled = true,
            ),
            SyncCase(
                name = "2. remote.version > local.version, same content -> ADOPT_REMOTE",
                local = doc(version = 2, updatedBy = "phone-z", micEnabled = true),
                remote = doc(version = 5, updatedBy = "pc-a", micEnabled = true),
                expectedDecision = SettingsMergeDecision.ADOPT_REMOTE,
                expectedWinningVersion = 5,
                expectedWinningUpdatedBy = "pc-a",
                expectedMicEnabled = true,
            ),
            SyncCase(
                name = "3. remote.version < local.version, different content -> KEEP_LOCAL",
                local = doc(version = 4, updatedBy = "pc-a", micEnabled = true),
                remote = doc(version = 3, updatedBy = "phone-z", micEnabled = false),
                expectedDecision = SettingsMergeDecision.KEEP_LOCAL,
                expectedWinningVersion = 4,
                expectedWinningUpdatedBy = "pc-a",
                expectedMicEnabled = true,
            ),
            SyncCase(
                name = "4. remote.version < local.version, same content -> KEEP_LOCAL",
                local = doc(version = 4, updatedBy = "pc-a", micEnabled = false),
                remote = doc(version = 1, updatedBy = "phone-z", micEnabled = false),
                expectedDecision = SettingsMergeDecision.KEEP_LOCAL,
                expectedWinningVersion = 4,
                expectedWinningUpdatedBy = "pc-a",
                expectedMicEnabled = false,
            ),
            SyncCase(
                name = "5. same version, identical content, same updatedBy -> NO_CHANGE",
                local = doc(version = 7, updatedBy = "pc-a", micEnabled = true),
                remote = doc(version = 7, updatedBy = "pc-a", micEnabled = true),
                expectedDecision = SettingsMergeDecision.NO_CHANGE,
                expectedWinningVersion = 7,
                expectedWinningUpdatedBy = "pc-a",
                expectedMicEnabled = true,
            ),
            SyncCase(
                name = "6. same version, identical content (reordered keys & 1 vs 1.0), different updatedBy -> NO_CHANGE",
                local = doc(version = 7, updatedBy = "pc-a", micEnabled = true, sensitivity = 1.0),
                remote = doc(version = 7, updatedBy = "phone-z", rawOverride = reorderedContentA),
                expectedDecision = SettingsMergeDecision.NO_CHANGE,
                expectedWinningVersion = 7,
                expectedWinningUpdatedBy = "pc-a",
                expectedMicEnabled = true,
            ),
            SyncCase(
                name = "7. same version, different content, remote.updatedBy > local.updatedBy -> ADOPT_REMOTE",
                local = doc(version = 7, updatedBy = "pc-a", micEnabled = false),
                remote = doc(version = 7, updatedBy = "phone-z", micEnabled = true),
                expectedDecision = SettingsMergeDecision.ADOPT_REMOTE,
                expectedWinningVersion = 7,
                expectedWinningUpdatedBy = "phone-z",
                expectedMicEnabled = true,
            ),
            SyncCase(
                name = "8. same version, different content, remote.updatedBy < local.updatedBy -> KEEP_LOCAL",
                local = doc(version = 7, updatedBy = "phone-z", micEnabled = true),
                remote = doc(version = 7, updatedBy = "pc-a", micEnabled = false),
                expectedDecision = SettingsMergeDecision.KEEP_LOCAL,
                expectedWinningVersion = 7,
                expectedWinningUpdatedBy = "phone-z",
                expectedMicEnabled = true,
            ),
            SyncCase(
                name = "9. same version, different content, equal updatedBy -> KEEP_LOCAL",
                local = doc(version = 7, updatedBy = "same-id", micEnabled = true),
                remote = doc(version = 7, updatedBy = "same-id", micEnabled = false),
                expectedDecision = SettingsMergeDecision.KEEP_LOCAL,
                expectedWinningVersion = 7,
                expectedWinningUpdatedBy = "same-id",
                expectedMicEnabled = true,
            ),
        )

        for (c in cases) {
            val result = SettingsSync.merge(c.local, c.remote)
            assertEquals(c.name, c.expectedDecision, result.decision)
            assertEquals(c.name, c.expectedWinningVersion, result.winning.version)
            assertEquals(c.name, c.expectedWinningUpdatedBy, result.winning.updatedBy)
            assertEquals(c.name, c.expectedMicEnabled, result.winning.micEnabled)
        }
    }

    @Test
    fun localEdit_incrementsVersionSetsUpdatedByAndPreservesUnknownFieldsAtAllLevels() {
        val rawStorage = """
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
        """.trimIndent()

        val initial = SettingsDocument.fromStorageJsonString(rawStorage)
        val edited = initial.localEdit("phone-b") {
            micEnabled = true
            micSource = "VOICE_COMMUNICATION"
            micGain = 1.5
            pcAudioEnabled = true
            mouseSensitivity = 2.25
            mouseDeadzone = 0.08
        }

        assertEquals(4L, edited.version)
        assertEquals("phone-b", edited.updatedBy)
        assertTrue(edited.micEnabled)
        assertEquals("VOICE_COMMUNICATION", edited.micSource)
        assertEquals(1.5, edited.micGain, 1e-9)
        assertTrue(edited.pcAudioEnabled)
        assertFalse(edited.phoneAudioEnabled)
        assertEquals(2.25, edited.mouseSensitivity, 1e-9)
        assertEquals(0.08, edited.mouseDeadzone, 1e-9)

        // Unknown fields at every nesting level must survive localEdit and storage serialization
        val reparsed = SettingsDocument.fromStorageJsonString(edited.toStorageJsonString())
        val content = reparsed.contentDoc
        assertEquals(Json.parseToJsonElement("""{"nested":[1,2,3]}"""), content["extraRoot"])
        val features = content["features"]!!.jsonObject
        assertEquals(true, features["extraFeature"]!!.jsonObject["flag"]!!.jsonPrimitive.boolean)
        assertEquals("keep-mic", features["mic"]!!.jsonObject["micCustom"]!!.jsonPrimitive.content)
        assertEquals(42, features["pcAudio"]!!.jsonObject["pcCustom"]!!.jsonPrimitive.content.toInt())
        assertEquals("keep-phone", features["phoneAudio"]!!.jsonObject["phoneCustom"]!!.jsonPrimitive.content)
        assertEquals("off", content["mouse"]!!.jsonObject["accel"]!!.jsonPrimitive.content)
        assertEquals("us", content["keyboard"]!!.jsonObject["layout"]!!.jsonPrimitive.content)
        assertEquals(35, content["keyboard"]!!.jsonObject["repeatMs"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun disconnectedEdits_mergeSymmetricallyOnReconnect() {
        val base = SettingsDocument.default(version = 5, updatedBy = "pc-a")

        // Scenario A: only phone edited while disconnected -> higher version wins on both sides
        val phoneOnly = base.withFeatureEnabled("phone-b", SettingsDocument.FEATURE_MIC, true)
        assertEquals(SettingsMergeDecision.ADOPT_REMOTE, SettingsSync.merge(base, phoneOnly).decision)
        assertEquals(SettingsMergeDecision.KEEP_LOCAL, SettingsSync.merge(phoneOnly, base).decision)

        // Scenario B: both edited once offline from v5 -> both at v6, lexicographically larger updatedBy wins symmetrically
        val pcOffline = base.withMouseSensitivity("device-a", 1.8)
        val phoneOffline = base.withFeatureEnabled("device-z", SettingsDocument.FEATURE_PHONE_AUDIO, true)

        val pcView = SettingsSync.merge(pcOffline, phoneOffline)
        val phoneView = SettingsSync.merge(phoneOffline, pcOffline)

        assertEquals(SettingsMergeDecision.ADOPT_REMOTE, pcView.decision)
        assertEquals(SettingsMergeDecision.KEEP_LOCAL, phoneView.decision)
        assertEquals(pcView.winning, phoneView.winning)
        assertEquals(6L, pcView.winning.version)
        assertEquals("device-z", pcView.winning.updatedBy)
        assertTrue(pcView.winning.phoneAudioEnabled)
        assertEquals(1.0, pcView.winning.mouseSensitivity, 1e-9)
    }

    @Test
    fun wireRoundTrip_preservesKnownAndUnknownFields() {
        val original = SettingsDocument.fromStorageJsonString(
            """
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
            """.trimIndent()
        )

        val wireBytes = ControlJson.encode(original.toControlMessage())
        val decodedMsg = ControlJson.decode(wireBytes) as ControlMessage.Settings
        val roundtripped = SettingsDocument.fromControlMessage(decodedMsg)

        assertEquals(9L, roundtripped.version)
        assertEquals("pc-win11", roundtripped.updatedBy)
        assertTrue(roundtripped.micEnabled)
        assertEquals("VOICE_COMMUNICATION", roundtripped.micSource)
        assertEquals(1.25, roundtripped.micGain, 1e-9)
        assertTrue(roundtripped.pcAudioEnabled)
        assertFalse(roundtripped.phoneAudioEnabled)
        assertEquals(1.75, roundtripped.mouseSensitivity, 1e-9)
        assertEquals(0.02, roundtripped.mouseDeadzone, 1e-9)
        assertEquals(JsonPrimitive("hello"), roundtripped.contentDoc["customRoot"])
        assertEquals(
            7,
            roundtripped.contentDoc["features"]!!.jsonObject["mic"]!!.jsonObject["extra"]!!.jsonPrimitive.content.toInt()
        )
        assertEquals(
            true,
            roundtripped.contentDoc["keyboard"]!!.jsonObject["future"]!!.jsonPrimitive.boolean
        )
    }

    @Test
    fun audioTransportMouseExtendedSettings_normalizeClampPresetsAndPreserveUnknownFields() {
        val raw = """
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
        """.trimIndent()

        val normalized = SettingsDocument.fromStorageJsonString(raw)
        assertEquals("pcm16", normalized.audioCodec)
        assertEquals(20, normalized.audioFrameDurationMs) // 15 -> fallback 20
        assertEquals(128, normalized.micBitrateKbps) // clamped 16..128
        assertEquals(32, normalized.audioBitrateKbps) // clamped 32..256
        assertEquals(10, normalized.opusComplexity) // clamped 0..10
        assertFalse(normalized.opusFec)
        assertEquals(20, normalized.jitterTargetMs) // clamped 20..160
        assertFalse(normalized.transportPreferUdpMedia)
        assertEquals(4, normalized.mousePollIntervalMs) // clamped 4..32

        val wireBytes = ControlJson.encode(normalized.toControlMessage())
        val roundtripped = SettingsDocument.fromControlMessage(ControlJson.decode(wireBytes) as ControlMessage.Settings)
        assertEquals("keep-audio", roundtripped.contentDoc["audio"]!!.jsonObject["customAudio"]!!.jsonPrimitive.content)
        assertEquals(123, roundtripped.contentDoc["transport"]!!.jsonObject["customTransport"]!!.jsonPrimitive.content.toInt())

        val lowLat = roundtripped.withPreset("pc-01", SettingsPreset.LOW_LATENCY)
        assertEquals(13L, lowLat.version)
        assertEquals("opus", lowLat.audioCodec)
        assertEquals(10, lowLat.audioFrameDurationMs)
        assertEquals(48, lowLat.micBitrateKbps)
        assertEquals(128, lowLat.audioBitrateKbps)
        assertEquals(5, lowLat.opusComplexity)
        assertFalse(lowLat.opusFec)
        assertEquals(20, lowLat.jitterTargetMs)
        assertTrue(lowLat.transportPreferUdpMedia)
        assertEquals(4, lowLat.mousePollIntervalMs)

        val hq = lowLat.withPreset("pc-01", SettingsPreset.HIGH_QUALITY)
        assertEquals("opus", hq.audioCodec)
        assertEquals(20, hq.audioFrameDurationMs)
        assertEquals(96, hq.micBitrateKbps)
        assertEquals(256, hq.audioBitrateKbps)
        assertEquals(10, hq.opusComplexity)
        assertTrue(hq.opusFec)
        assertEquals(60, hq.jitterTargetMs)
        assertEquals(8, hq.mousePollIntervalMs)

        val pcm = hq.withPreset("phone-01", SettingsPreset.LOSSLESS_PCM16)
        assertEquals("pcm16", pcm.audioCodec)
        assertEquals(40, pcm.jitterTargetMs)

        val balanced = pcm.withPreset("phone-01", SettingsPreset.BALANCED)
        assertEquals("opus", balanced.audioCodec)
        assertEquals(32, balanced.micBitrateKbps)
        assertEquals(96, balanced.audioBitrateKbps)
        assertEquals(60, balanced.jitterTargetMs)
    }
}
