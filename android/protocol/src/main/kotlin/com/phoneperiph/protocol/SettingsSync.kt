package com.phoneperiph.protocol

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import java.math.BigDecimal

/**
 * Shared settings document synchronized between Phone (Room) and PC (`config.json`) via `ControlMessage.Settings`.
 *
 * Schema:
 * `{ version, updatedBy, features: { mic: {enabled, source, gain}, pcAudio: {enabled}, phoneAudio: {enabled} }, mouse: {sensitivity, deadzone}, keyboard: {} }`
 * Unknown fields at any nesting level are preserved across reads, local edits, and wire round-trips.
 */
data class SettingsDocument(
    val version: Long,
    val updatedBy: String,
    val contentDoc: JsonObject,
) {
    private val featuresObj: JsonObject
        get() = (contentDoc[KEY_FEATURES] as? JsonObject) ?: JsonObject(emptyMap())

    private val micObj: JsonObject
        get() = (featuresObj[FEATURE_MIC] as? JsonObject) ?: JsonObject(emptyMap())

    private val pcAudioObj: JsonObject
        get() = (featuresObj[FEATURE_PC_AUDIO] as? JsonObject) ?: JsonObject(emptyMap())

    private val phoneAudioObj: JsonObject
        get() = (featuresObj[FEATURE_PHONE_AUDIO] as? JsonObject) ?: JsonObject(emptyMap())

    private val mouseObj: JsonObject
        get() = (contentDoc[KEY_MOUSE] as? JsonObject) ?: JsonObject(emptyMap())

    val micEnabled: Boolean
        get() = (micObj[KEY_ENABLED] as? JsonPrimitive)?.booleanOrNull ?: DEFAULT_MIC_ENABLED

    val micSource: String
        get() = (micObj[KEY_SOURCE] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: DEFAULT_MIC_SOURCE

    val micGain: Double
        get() = (micObj[KEY_GAIN] as? JsonPrimitive)?.doubleOrNull ?: DEFAULT_MIC_GAIN

    val pcAudioEnabled: Boolean
        get() = (pcAudioObj[KEY_ENABLED] as? JsonPrimitive)?.booleanOrNull ?: DEFAULT_PC_AUDIO_ENABLED

    val phoneAudioEnabled: Boolean
        get() = (phoneAudioObj[KEY_ENABLED] as? JsonPrimitive)?.booleanOrNull ?: DEFAULT_PHONE_AUDIO_ENABLED

    val mouseSensitivity: Double
        get() = (mouseObj[KEY_SENSITIVITY] as? JsonPrimitive)?.doubleOrNull ?: DEFAULT_MOUSE_SENSITIVITY

    val mouseDeadzone: Double
        get() = (mouseObj[KEY_DEADZONE] as? JsonPrimitive)?.doubleOrNull ?: DEFAULT_MOUSE_DEADZONE

    fun isFeatureEnabled(featureId: String): Boolean = when (featureId) {
        FEATURE_MIC -> micEnabled
        FEATURE_PC_AUDIO -> pcAudioEnabled
        FEATURE_PHONE_AUDIO -> phoneAudioEnabled
        else -> ((featuresObj[featureId] as? JsonObject)?.get(KEY_ENABLED) as? JsonPrimitive)?.booleanOrNull ?: false
    }

    fun localEdit(deviceId: String, transform: SettingsDocumentBuilder.() -> Unit): SettingsDocument {
        val builder = SettingsDocumentBuilder(
            micEnabled = micEnabled,
            micSource = micSource,
            micGain = micGain,
            pcAudioEnabled = pcAudioEnabled,
            phoneAudioEnabled = phoneAudioEnabled,
            mouseSensitivity = mouseSensitivity,
            mouseDeadzone = mouseDeadzone,
        )
        builder.transform()

        val updatedDoc = buildNormalizedDoc(
            rawDoc = contentDoc,
            micEnabled = builder.micEnabled,
            micSource = builder.micSource,
            micGain = builder.micGain,
            pcAudioEnabled = builder.pcAudioEnabled,
            phoneAudioEnabled = builder.phoneAudioEnabled,
            mouseSensitivity = builder.mouseSensitivity,
            mouseDeadzone = builder.mouseDeadzone,
        )
        return SettingsDocument(
            version = version + 1L,
            updatedBy = deviceId,
            contentDoc = updatedDoc,
        )
    }

    fun withFeatureEnabled(deviceId: String, featureId: String, enabled: Boolean): SettingsDocument =
        localEdit(deviceId) { setFeatureEnabled(featureId, enabled) }

    fun withMicSource(deviceId: String, source: String): SettingsDocument =
        localEdit(deviceId) { micSource = source }

    fun withMicGain(deviceId: String, gain: Double): SettingsDocument =
        localEdit(deviceId) { micGain = gain }

    fun withMouseSensitivity(deviceId: String, sensitivity: Double): SettingsDocument =
        localEdit(deviceId) { mouseSensitivity = sensitivity }

    fun withMouseDeadzone(deviceId: String, deadzone: Double): SettingsDocument =
        localEdit(deviceId) { mouseDeadzone = deadzone }

    fun toControlMessage(): ControlMessage.Settings =
        ControlMessage.Settings(
            version = version,
            updatedBy = updatedBy,
            doc = contentDoc,
        )

    fun toStorageJsonObject(): JsonObject {
        val map = LinkedHashMap<String, JsonElement>()
        map[KEY_VERSION] = JsonPrimitive(version)
        map[KEY_UPDATED_BY] = JsonPrimitive(updatedBy)
        for ((k, v) in contentDoc) {
            if (k != KEY_VERSION && k != KEY_UPDATED_BY) {
                map[k] = v
            }
        }
        return JsonObject(map)
    }

    fun toStorageJsonString(): String =
        storageJson.encodeToString(JsonObject.serializer(), toStorageJsonObject())

    companion object {
        const val FEATURE_MIC = "mic"
        const val FEATURE_PC_AUDIO = "pcAudio"
        const val FEATURE_PHONE_AUDIO = "phoneAudio"

        const val KEY_VERSION = "version"
        const val KEY_UPDATED_BY = "updatedBy"
        const val KEY_FEATURES = "features"
        const val KEY_MOUSE = "mouse"
        const val KEY_KEYBOARD = "keyboard"
        const val KEY_ENABLED = "enabled"
        const val KEY_SOURCE = "source"
        const val KEY_GAIN = "gain"
        const val KEY_SENSITIVITY = "sensitivity"
        const val KEY_DEADZONE = "deadzone"

        const val DEFAULT_MIC_ENABLED = false
        const val DEFAULT_MIC_SOURCE = "MIC"
        const val DEFAULT_MIC_GAIN = 1.0
        const val DEFAULT_PC_AUDIO_ENABLED = false
        const val DEFAULT_PHONE_AUDIO_ENABLED = false
        const val DEFAULT_MOUSE_SENSITIVITY = 1.0
        const val DEFAULT_MOUSE_DEADZONE = 0.05

        private val storageJson = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        fun default(version: Long = 0L, updatedBy: String = ""): SettingsDocument =
            SettingsDocument(
                version = version,
                updatedBy = updatedBy,
                contentDoc = normalizeContentDoc(JsonObject(emptyMap())),
            )

        fun fromControlMessage(msg: ControlMessage.Settings): SettingsDocument =
            SettingsDocument(
                version = msg.version,
                updatedBy = msg.updatedBy,
                contentDoc = normalizeContentDoc(msg.doc),
            )

        fun fromStorageJsonString(jsonText: String): SettingsDocument {
            val root = try {
                storageJson.parseToJsonElement(jsonText)
            } catch (e: SerializationException) {
                throw ProtocolException("Malformed settings JSON", e)
            } catch (e: IllegalArgumentException) {
                throw ProtocolException("Malformed settings JSON", e)
            }
            if (root !is JsonObject) {
                throw ProtocolException("Settings JSON root must be an object")
            }
            return fromStorageJsonObject(root)
        }

        fun fromStorageJsonObject(root: JsonObject): SettingsDocument {
            val version = (root[KEY_VERSION] as? JsonPrimitive)?.longOrNull ?: 0L
            val updatedBy = (root[KEY_UPDATED_BY] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""

            val contentMap = LinkedHashMap<String, JsonElement>()
            val legacyDoc = root["doc"] as? JsonObject
            if (legacyDoc != null && KEY_FEATURES !in root) {
                for ((k, v) in legacyDoc) {
                    if (k != KEY_VERSION && k != KEY_UPDATED_BY) {
                        contentMap[k] = v
                    }
                }
            }
            for ((k, v) in root) {
                if (k == KEY_VERSION || k == KEY_UPDATED_BY) continue
                if (k == "doc" && legacyDoc != null && KEY_FEATURES !in root) continue
                contentMap[k] = v
            }

            return SettingsDocument(
                version = version,
                updatedBy = updatedBy,
                contentDoc = normalizeContentDoc(JsonObject(contentMap)),
            )
        }

        fun normalizeContentDoc(rawDoc: JsonObject): JsonObject {
            val featuresObj = (rawDoc[KEY_FEATURES] as? JsonObject) ?: JsonObject(emptyMap())
            val micObj = (featuresObj[FEATURE_MIC] as? JsonObject) ?: JsonObject(emptyMap())
            val pcAudioObj = (featuresObj[FEATURE_PC_AUDIO] as? JsonObject) ?: JsonObject(emptyMap())
            val phoneAudioObj = (featuresObj[FEATURE_PHONE_AUDIO] as? JsonObject) ?: JsonObject(emptyMap())
            val mouseObj = (rawDoc[KEY_MOUSE] as? JsonObject) ?: JsonObject(emptyMap())

            val micEnabled = (micObj[KEY_ENABLED] as? JsonPrimitive)?.booleanOrNull ?: DEFAULT_MIC_ENABLED
            val micSource = (micObj[KEY_SOURCE] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: DEFAULT_MIC_SOURCE
            val micGain = (micObj[KEY_GAIN] as? JsonPrimitive)?.doubleOrNull ?: DEFAULT_MIC_GAIN
            val pcAudioEnabled = (pcAudioObj[KEY_ENABLED] as? JsonPrimitive)?.booleanOrNull ?: DEFAULT_PC_AUDIO_ENABLED
            val phoneAudioEnabled = (phoneAudioObj[KEY_ENABLED] as? JsonPrimitive)?.booleanOrNull ?: DEFAULT_PHONE_AUDIO_ENABLED
            val mouseSensitivity = (mouseObj[KEY_SENSITIVITY] as? JsonPrimitive)?.doubleOrNull ?: DEFAULT_MOUSE_SENSITIVITY
            val mouseDeadzone = (mouseObj[KEY_DEADZONE] as? JsonPrimitive)?.doubleOrNull ?: DEFAULT_MOUSE_DEADZONE

            return buildNormalizedDoc(
                rawDoc = rawDoc,
                micEnabled = micEnabled,
                micSource = micSource,
                micGain = micGain,
                pcAudioEnabled = pcAudioEnabled,
                phoneAudioEnabled = phoneAudioEnabled,
                mouseSensitivity = mouseSensitivity,
                mouseDeadzone = mouseDeadzone,
            )
        }

        private fun buildNormalizedDoc(
            rawDoc: JsonObject,
            micEnabled: Boolean,
            micSource: String,
            micGain: Double,
            pcAudioEnabled: Boolean,
            phoneAudioEnabled: Boolean,
            mouseSensitivity: Double,
            mouseDeadzone: Double,
        ): JsonObject {
            val rawFeatures = (rawDoc[KEY_FEATURES] as? JsonObject) ?: JsonObject(emptyMap())
            val rawMic = (rawFeatures[FEATURE_MIC] as? JsonObject) ?: JsonObject(emptyMap())
            val rawPcAudio = (rawFeatures[FEATURE_PC_AUDIO] as? JsonObject) ?: JsonObject(emptyMap())
            val rawPhoneAudio = (rawFeatures[FEATURE_PHONE_AUDIO] as? JsonObject) ?: JsonObject(emptyMap())
            val rawMouse = (rawDoc[KEY_MOUSE] as? JsonObject) ?: JsonObject(emptyMap())
            val rawKeyboard = (rawDoc[KEY_KEYBOARD] as? JsonObject) ?: JsonObject(emptyMap())

            val micMap = LinkedHashMap<String, JsonElement>(rawMic)
            micMap[KEY_ENABLED] = JsonPrimitive(micEnabled)
            micMap[KEY_SOURCE] = JsonPrimitive(micSource)
            micMap[KEY_GAIN] = JsonPrimitive(micGain)

            val pcAudioMap = LinkedHashMap<String, JsonElement>(rawPcAudio)
            pcAudioMap[KEY_ENABLED] = JsonPrimitive(pcAudioEnabled)

            val phoneAudioMap = LinkedHashMap<String, JsonElement>(rawPhoneAudio)
            phoneAudioMap[KEY_ENABLED] = JsonPrimitive(phoneAudioEnabled)

            val featuresMap = LinkedHashMap<String, JsonElement>(rawFeatures)
            featuresMap[FEATURE_MIC] = JsonObject(micMap)
            featuresMap[FEATURE_PC_AUDIO] = JsonObject(pcAudioMap)
            featuresMap[FEATURE_PHONE_AUDIO] = JsonObject(phoneAudioMap)

            val mouseMap = LinkedHashMap<String, JsonElement>(rawMouse)
            mouseMap[KEY_SENSITIVITY] = JsonPrimitive(mouseSensitivity)
            mouseMap[KEY_DEADZONE] = JsonPrimitive(mouseDeadzone)

            val keyboardMap = LinkedHashMap<String, JsonElement>(rawKeyboard)

            val docMap = LinkedHashMap<String, JsonElement>()
            for ((k, v) in rawDoc) {
                if (k != KEY_VERSION && k != KEY_UPDATED_BY) {
                    docMap[k] = v
                }
            }
            docMap[KEY_FEATURES] = JsonObject(featuresMap)
            docMap[KEY_MOUSE] = JsonObject(mouseMap)
            docMap[KEY_KEYBOARD] = JsonObject(keyboardMap)

            return JsonObject(docMap)
        }
    }
}

class SettingsDocumentBuilder(
    var micEnabled: Boolean,
    var micSource: String,
    var micGain: Double,
    var pcAudioEnabled: Boolean,
    var phoneAudioEnabled: Boolean,
    var mouseSensitivity: Double,
    var mouseDeadzone: Double,
) {
    fun setFeatureEnabled(featureId: String, enabled: Boolean) {
        when (featureId) {
            SettingsDocument.FEATURE_MIC -> micEnabled = enabled
            SettingsDocument.FEATURE_PC_AUDIO -> pcAudioEnabled = enabled
            SettingsDocument.FEATURE_PHONE_AUDIO -> phoneAudioEnabled = enabled
        }
    }
}

enum class SettingsMergeDecision {
    KEEP_LOCAL,
    ADOPT_REMOTE,
    NO_CHANGE,
}

data class SettingsMergeResult(
    val decision: SettingsMergeDecision,
    val winning: SettingsDocument,
)

object SettingsSync {
    fun merge(local: SettingsDocument, remote: SettingsDocument): SettingsMergeResult {
        val normalizedRemote = SettingsDocument(
            version = remote.version,
            updatedBy = remote.updatedBy,
            contentDoc = SettingsDocument.normalizeContentDoc(remote.contentDoc),
        )
        return when {
            normalizedRemote.version > local.version ->
                SettingsMergeResult(SettingsMergeDecision.ADOPT_REMOTE, normalizedRemote)
            normalizedRemote.version < local.version ->
                SettingsMergeResult(SettingsMergeDecision.KEEP_LOCAL, local)
            contentEquals(local, normalizedRemote) ->
                SettingsMergeResult(SettingsMergeDecision.NO_CHANGE, local)
            normalizedRemote.updatedBy > local.updatedBy ->
                SettingsMergeResult(SettingsMergeDecision.ADOPT_REMOTE, normalizedRemote)
            else ->
                SettingsMergeResult(SettingsMergeDecision.KEEP_LOCAL, local)
        }
    }

    fun contentEquals(a: SettingsDocument, b: SettingsDocument): Boolean =
        jsonEquals(a.contentDoc, b.contentDoc)

    fun jsonEquals(a: JsonElement, b: JsonElement): Boolean {
        if (a === b) return true
        return when {
            a is JsonNull && b is JsonNull -> true
            a is JsonObject && b is JsonObject -> {
                if (a.size != b.size || a.keys != b.keys) return false
                a.all { (k, v) ->
                    val other = b[k] ?: return@all false
                    jsonEquals(v, other)
                }
            }
            a is JsonArray && b is JsonArray -> {
                if (a.size != b.size) return false
                for (i in a.indices) {
                    if (!jsonEquals(a[i], b[i])) return false
                }
                true
            }
            a is JsonPrimitive && b is JsonPrimitive -> primitivesEqual(a, b)
            else -> false
        }
    }

    private fun primitivesEqual(a: JsonPrimitive, b: JsonPrimitive): Boolean {
        if (a.isString != b.isString) return false
        if (a.isString) return a.content == b.content

        val boolA = a.booleanOrNull
        val boolB = b.booleanOrNull
        if (boolA != null || boolB != null) {
            return boolA != null && boolA == boolB
        }

        val numA = parseBigDecimal(a.content)
        val numB = parseBigDecimal(b.content)
        if (numA != null && numB != null) {
            return numA.compareTo(numB) == 0
        }

        val doubleA = a.doubleOrNull
        val doubleB = b.doubleOrNull
        if (doubleA != null && doubleB != null) {
            return doubleA == doubleB
        }

        return a.content == b.content
    }

    private fun parseBigDecimal(raw: String): BigDecimal? = try {
        BigDecimal(raw)
    } catch (_: NumberFormatException) {
        null
    }
}
