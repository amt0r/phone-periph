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
}
