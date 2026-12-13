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
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import java.math.BigDecimal
import kotlin.math.roundToInt

enum class SettingsPreset {
    LOW_LATENCY,
    BALANCED,
    HIGH_QUALITY,
    LOSSLESS_PCM16,
}

/**
 * Shared settings document synchronized between Phone (Room) and PC (`config.json`) via `ControlMessage.Settings`.
 *
 * Schema:
 * `{ version, updatedBy, features: { mic: {enabled, source, gain}, pcAudio: {enabled}, phoneAudio: {enabled} }, audio: {codec, frameDurationMs, micBitrateKbps, audioBitrateKbps, opusComplexity, opusFec, jitterTargetMs}, transport: {preferUdpMedia}, mouse: {sensitivity, deadzone, pollIntervalMs}, keyboard: {} }`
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

    private val audioObj: JsonObject
        get() = (contentDoc[KEY_AUDIO] as? JsonObject) ?: JsonObject(emptyMap())

    private val transportObj: JsonObject
        get() = (contentDoc[KEY_TRANSPORT] as? JsonObject) ?: JsonObject(emptyMap())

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

    val audioCodec: String
        get() = normalizeAudioCodec((audioObj[KEY_CODEC] as? JsonPrimitive)?.takeIf { it.isString }?.content)

    val audioFrameDurationMs: Int
        get() = normalizeFrameDurationMs(readInt(audioObj[KEY_FRAME_DURATION_MS], DEFAULT_AUDIO_FRAME_DURATION_MS))

    val micBitrateKbps: Int
        get() = readInt(audioObj[KEY_MIC_BITRATE_KBPS], DEFAULT_MIC_BITRATE_KBPS)
            .coerceIn(MIN_MIC_BITRATE_KBPS, MAX_MIC_BITRATE_KBPS)

    val audioBitrateKbps: Int
        get() = readInt(audioObj[KEY_AUDIO_BITRATE_KBPS], DEFAULT_AUDIO_BITRATE_KBPS)
            .coerceIn(MIN_AUDIO_BITRATE_KBPS, MAX_AUDIO_BITRATE_KBPS)

    val opusComplexity: Int
        get() = readInt(audioObj[KEY_OPUS_COMPLEXITY], DEFAULT_OPUS_COMPLEXITY)
            .coerceIn(MIN_OPUS_COMPLEXITY, MAX_OPUS_COMPLEXITY)

    val opusFec: Boolean
        get() = (audioObj[KEY_OPUS_FEC] as? JsonPrimitive)?.booleanOrNull ?: DEFAULT_OPUS_FEC

    val jitterTargetMs: Int
        get() = readInt(audioObj[KEY_JITTER_TARGET_MS], DEFAULT_JITTER_TARGET_MS)
            .coerceIn(MIN_JITTER_TARGET_MS, MAX_JITTER_TARGET_MS)

    val transportPreferUdpMedia: Boolean
        get() = (transportObj[KEY_PREFER_UDP_MEDIA] as? JsonPrimitive)?.booleanOrNull ?: DEFAULT_PREFER_UDP_MEDIA

    val mouseSensitivity: Double
        get() = (mouseObj[KEY_SENSITIVITY] as? JsonPrimitive)?.doubleOrNull ?: DEFAULT_MOUSE_SENSITIVITY

    val mouseDeadzone: Double
        get() = (mouseObj[KEY_DEADZONE] as? JsonPrimitive)?.doubleOrNull ?: DEFAULT_MOUSE_DEADZONE

    val mousePollIntervalMs: Int
        get() = readInt(mouseObj[KEY_POLL_INTERVAL_MS], DEFAULT_MOUSE_POLL_INTERVAL_MS)
            .coerceIn(MIN_MOUSE_POLL_INTERVAL_MS, MAX_MOUSE_POLL_INTERVAL_MS)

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
            audioCodec = audioCodec,
            audioFrameDurationMs = audioFrameDurationMs,
            micBitrateKbps = micBitrateKbps,
            audioBitrateKbps = audioBitrateKbps,
            opusComplexity = opusComplexity,
            opusFec = opusFec,
            jitterTargetMs = jitterTargetMs,
            transportPreferUdpMedia = transportPreferUdpMedia,
            mouseSensitivity = mouseSensitivity,
            mouseDeadzone = mouseDeadzone,
            mousePollIntervalMs = mousePollIntervalMs,
        )
        builder.transform()

        val updatedDoc = buildNormalizedDoc(
            rawDoc = contentDoc,
            micEnabled = builder.micEnabled,
            micSource = builder.micSource,
            micGain = builder.micGain,
            pcAudioEnabled = builder.pcAudioEnabled,
            phoneAudioEnabled = builder.phoneAudioEnabled,
            audioCodec = normalizeAudioCodec(builder.audioCodec),
            audioFrameDurationMs = normalizeFrameDurationMs(builder.audioFrameDurationMs),
            micBitrateKbps = builder.micBitrateKbps.coerceIn(MIN_MIC_BITRATE_KBPS, MAX_MIC_BITRATE_KBPS),
            audioBitrateKbps = builder.audioBitrateKbps.coerceIn(MIN_AUDIO_BITRATE_KBPS, MAX_AUDIO_BITRATE_KBPS),
            opusComplexity = builder.opusComplexity.coerceIn(MIN_OPUS_COMPLEXITY, MAX_OPUS_COMPLEXITY),
            opusFec = builder.opusFec,
            jitterTargetMs = builder.jitterTargetMs.coerceIn(MIN_JITTER_TARGET_MS, MAX_JITTER_TARGET_MS),
            transportPreferUdpMedia = builder.transportPreferUdpMedia,
            mouseSensitivity = builder.mouseSensitivity,
            mouseDeadzone = builder.mouseDeadzone,
            mousePollIntervalMs = builder.mousePollIntervalMs.coerceIn(MIN_MOUSE_POLL_INTERVAL_MS, MAX_MOUSE_POLL_INTERVAL_MS),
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

    fun withAudioCodec(deviceId: String, codec: String): SettingsDocument =
        localEdit(deviceId) { audioCodec = codec }

    fun withAudioFrameDurationMs(deviceId: String, frameDurationMs: Int): SettingsDocument =
        localEdit(deviceId) { audioFrameDurationMs = frameDurationMs }

    fun withMicBitrateKbps(deviceId: String, bitrateKbps: Int): SettingsDocument =
        localEdit(deviceId) { micBitrateKbps = bitrateKbps }

    fun withAudioBitrateKbps(deviceId: String, bitrateKbps: Int): SettingsDocument =
        localEdit(deviceId) { audioBitrateKbps = bitrateKbps }

    fun withOpusComplexity(deviceId: String, complexity: Int): SettingsDocument =
        localEdit(deviceId) { opusComplexity = complexity }

    fun withOpusFec(deviceId: String, enabled: Boolean): SettingsDocument =
        localEdit(deviceId) { opusFec = enabled }

    fun withJitterTargetMs(deviceId: String, targetMs: Int): SettingsDocument =
        localEdit(deviceId) { jitterTargetMs = targetMs }

    fun withPreferUdpMedia(deviceId: String, preferUdp: Boolean): SettingsDocument =
        localEdit(deviceId) { transportPreferUdpMedia = preferUdp }

    fun withMouseSensitivity(deviceId: String, sensitivity: Double): SettingsDocument =
        localEdit(deviceId) { mouseSensitivity = sensitivity }

    fun withMouseDeadzone(deviceId: String, deadzone: Double): SettingsDocument =
        localEdit(deviceId) { mouseDeadzone = deadzone }

    fun withMousePollIntervalMs(deviceId: String, pollIntervalMs: Int): SettingsDocument =
        localEdit(deviceId) { mousePollIntervalMs = pollIntervalMs }

    fun withPreset(deviceId: String, preset: SettingsPreset): SettingsDocument =
        localEdit(deviceId) { applyPreset(preset) }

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
        const val KEY_AUDIO = "audio"
        const val KEY_TRANSPORT = "transport"
        const val KEY_MOUSE = "mouse"
        const val KEY_KEYBOARD = "keyboard"
        const val KEY_ENABLED = "enabled"
        const val KEY_SOURCE = "source"
        const val KEY_GAIN = "gain"
        const val KEY_CODEC = "codec"
        const val KEY_FRAME_DURATION_MS = "frameDurationMs"
        const val KEY_MIC_BITRATE_KBPS = "micBitrateKbps"
        const val KEY_AUDIO_BITRATE_KBPS = "audioBitrateKbps"
        const val KEY_OPUS_COMPLEXITY = "opusComplexity"
        const val KEY_OPUS_FEC = "opusFec"
        const val KEY_JITTER_TARGET_MS = "jitterTargetMs"
        const val KEY_PREFER_UDP_MEDIA = "preferUdpMedia"
        const val KEY_SENSITIVITY = "sensitivity"
        const val KEY_DEADZONE = "deadzone"
        const val KEY_POLL_INTERVAL_MS = "pollIntervalMs"

        const val DEFAULT_MIC_ENABLED = false
        const val DEFAULT_MIC_SOURCE = "MIC"
        const val DEFAULT_MIC_GAIN = 1.0
        const val DEFAULT_PC_AUDIO_ENABLED = false
        const val DEFAULT_PHONE_AUDIO_ENABLED = false
        const val DEFAULT_AUDIO_CODEC = AudioParams.CODEC_OPUS
        const val DEFAULT_AUDIO_FRAME_DURATION_MS = 20
        const val DEFAULT_MIC_BITRATE_KBPS = 32
        const val DEFAULT_AUDIO_BITRATE_KBPS = 96
        const val DEFAULT_OPUS_COMPLEXITY = 5
        const val DEFAULT_OPUS_FEC = true
        const val DEFAULT_JITTER_TARGET_MS = 60
        const val DEFAULT_PREFER_UDP_MEDIA = true
        const val DEFAULT_MOUSE_SENSITIVITY = 1.0
        const val DEFAULT_MOUSE_DEADZONE = 0.05
        const val DEFAULT_MOUSE_POLL_INTERVAL_MS = 8

        const val MIN_MIC_BITRATE_KBPS = 16
        const val MAX_MIC_BITRATE_KBPS = 128
        const val MIN_AUDIO_BITRATE_KBPS = 32
        const val MAX_AUDIO_BITRATE_KBPS = 256
        const val MIN_OPUS_COMPLEXITY = 0
        const val MAX_OPUS_COMPLEXITY = 10
        const val MIN_JITTER_TARGET_MS = 20
        const val MAX_JITTER_TARGET_MS = 160
        const val MIN_MOUSE_POLL_INTERVAL_MS = 4
        const val MAX_MOUSE_POLL_INTERVAL_MS = 32

        private val storageJson = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        fun normalizeAudioCodec(codec: String?): String = when (codec?.trim()?.lowercase()) {
            AudioParams.CODEC_PCM16 -> AudioParams.CODEC_PCM16
            else -> AudioParams.CODEC_OPUS
        }

        fun normalizeFrameDurationMs(durationMs: Int): Int = when (durationMs) {
            10, 20, 40 -> durationMs
            else -> DEFAULT_AUDIO_FRAME_DURATION_MS
        }

        private fun readInt(element: JsonElement?, fallback: Int): Int {
            val prim = element as? JsonPrimitive ?: return fallback
            if (prim.isString) return fallback
            prim.intOrNull?.let { return it }
            prim.doubleOrNull?.let { d ->
                if (!d.isNaN() && !d.isInfinite()) return d.roundToInt()
            }
            return fallback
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
            val audioObj = (rawDoc[KEY_AUDIO] as? JsonObject) ?: JsonObject(emptyMap())
            val transportObj = (rawDoc[KEY_TRANSPORT] as? JsonObject) ?: JsonObject(emptyMap())
            val mouseObj = (rawDoc[KEY_MOUSE] as? JsonObject) ?: JsonObject(emptyMap())

            val micEnabled = (micObj[KEY_ENABLED] as? JsonPrimitive)?.booleanOrNull ?: DEFAULT_MIC_ENABLED
            val micSource = (micObj[KEY_SOURCE] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: DEFAULT_MIC_SOURCE
            val micGain = (micObj[KEY_GAIN] as? JsonPrimitive)?.doubleOrNull ?: DEFAULT_MIC_GAIN
            val pcAudioEnabled = (pcAudioObj[KEY_ENABLED] as? JsonPrimitive)?.booleanOrNull ?: DEFAULT_PC_AUDIO_ENABLED
            val phoneAudioEnabled = (phoneAudioObj[KEY_ENABLED] as? JsonPrimitive)?.booleanOrNull ?: DEFAULT_PHONE_AUDIO_ENABLED

            val audioCodec = normalizeAudioCodec((audioObj[KEY_CODEC] as? JsonPrimitive)?.takeIf { it.isString }?.content)
            val audioFrameDurationMs = normalizeFrameDurationMs(readInt(audioObj[KEY_FRAME_DURATION_MS], DEFAULT_AUDIO_FRAME_DURATION_MS))
            val micBitrateKbps = readInt(audioObj[KEY_MIC_BITRATE_KBPS], DEFAULT_MIC_BITRATE_KBPS)
                .coerceIn(MIN_MIC_BITRATE_KBPS, MAX_MIC_BITRATE_KBPS)
            val audioBitrateKbps = readInt(audioObj[KEY_AUDIO_BITRATE_KBPS], DEFAULT_AUDIO_BITRATE_KBPS)
                .coerceIn(MIN_AUDIO_BITRATE_KBPS, MAX_AUDIO_BITRATE_KBPS)
            val opusComplexity = readInt(audioObj[KEY_OPUS_COMPLEXITY], DEFAULT_OPUS_COMPLEXITY)
                .coerceIn(MIN_OPUS_COMPLEXITY, MAX_OPUS_COMPLEXITY)
            val opusFec = (audioObj[KEY_OPUS_FEC] as? JsonPrimitive)?.booleanOrNull ?: DEFAULT_OPUS_FEC
            val jitterTargetMs = readInt(audioObj[KEY_JITTER_TARGET_MS], DEFAULT_JITTER_TARGET_MS)
                .coerceIn(MIN_JITTER_TARGET_MS, MAX_JITTER_TARGET_MS)

            val transportPreferUdpMedia = (transportObj[KEY_PREFER_UDP_MEDIA] as? JsonPrimitive)?.booleanOrNull ?: DEFAULT_PREFER_UDP_MEDIA

            val mouseSensitivity = (mouseObj[KEY_SENSITIVITY] as? JsonPrimitive)?.doubleOrNull ?: DEFAULT_MOUSE_SENSITIVITY
            val mouseDeadzone = (mouseObj[KEY_DEADZONE] as? JsonPrimitive)?.doubleOrNull ?: DEFAULT_MOUSE_DEADZONE
            val mousePollIntervalMs = readInt(mouseObj[KEY_POLL_INTERVAL_MS], DEFAULT_MOUSE_POLL_INTERVAL_MS)
                .coerceIn(MIN_MOUSE_POLL_INTERVAL_MS, MAX_MOUSE_POLL_INTERVAL_MS)

            return buildNormalizedDoc(
                rawDoc = rawDoc,
                micEnabled = micEnabled,
                micSource = micSource,
                micGain = micGain,
                pcAudioEnabled = pcAudioEnabled,
                phoneAudioEnabled = phoneAudioEnabled,
                audioCodec = audioCodec,
                audioFrameDurationMs = audioFrameDurationMs,
                micBitrateKbps = micBitrateKbps,
                audioBitrateKbps = audioBitrateKbps,
                opusComplexity = opusComplexity,
                opusFec = opusFec,
                jitterTargetMs = jitterTargetMs,
                transportPreferUdpMedia = transportPreferUdpMedia,
                mouseSensitivity = mouseSensitivity,
                mouseDeadzone = mouseDeadzone,
                mousePollIntervalMs = mousePollIntervalMs,
            )
        }

        private fun buildNormalizedDoc(
            rawDoc: JsonObject,
            micEnabled: Boolean,
            micSource: String,
            micGain: Double,
            pcAudioEnabled: Boolean,
            phoneAudioEnabled: Boolean,
            audioCodec: String,
            audioFrameDurationMs: Int,
            micBitrateKbps: Int,
            audioBitrateKbps: Int,
            opusComplexity: Int,
            opusFec: Boolean,
            jitterTargetMs: Int,
            transportPreferUdpMedia: Boolean,
            mouseSensitivity: Double,
            mouseDeadzone: Double,
            mousePollIntervalMs: Int,
        ): JsonObject {
            val rawFeatures = (rawDoc[KEY_FEATURES] as? JsonObject) ?: JsonObject(emptyMap())
            val rawMic = (rawFeatures[FEATURE_MIC] as? JsonObject) ?: JsonObject(emptyMap())
            val rawPcAudio = (rawFeatures[FEATURE_PC_AUDIO] as? JsonObject) ?: JsonObject(emptyMap())
            val rawPhoneAudio = (rawFeatures[FEATURE_PHONE_AUDIO] as? JsonObject) ?: JsonObject(emptyMap())
            val rawAudio = (rawDoc[KEY_AUDIO] as? JsonObject) ?: JsonObject(emptyMap())
            val rawTransport = (rawDoc[KEY_TRANSPORT] as? JsonObject) ?: JsonObject(emptyMap())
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

            val audioMap = LinkedHashMap<String, JsonElement>(rawAudio)
            audioMap[KEY_CODEC] = JsonPrimitive(audioCodec)
            audioMap[KEY_FRAME_DURATION_MS] = JsonPrimitive(audioFrameDurationMs)
            audioMap[KEY_MIC_BITRATE_KBPS] = JsonPrimitive(micBitrateKbps)
            audioMap[KEY_AUDIO_BITRATE_KBPS] = JsonPrimitive(audioBitrateKbps)
            audioMap[KEY_OPUS_COMPLEXITY] = JsonPrimitive(opusComplexity)
            audioMap[KEY_OPUS_FEC] = JsonPrimitive(opusFec)
            audioMap[KEY_JITTER_TARGET_MS] = JsonPrimitive(jitterTargetMs)

            val transportMap = LinkedHashMap<String, JsonElement>(rawTransport)
            transportMap[KEY_PREFER_UDP_MEDIA] = JsonPrimitive(transportPreferUdpMedia)

            val mouseMap = LinkedHashMap<String, JsonElement>(rawMouse)
            mouseMap[KEY_SENSITIVITY] = JsonPrimitive(mouseSensitivity)
            mouseMap[KEY_DEADZONE] = JsonPrimitive(mouseDeadzone)
            mouseMap[KEY_POLL_INTERVAL_MS] = JsonPrimitive(mousePollIntervalMs)

            val keyboardMap = LinkedHashMap<String, JsonElement>(rawKeyboard)

            val docMap = LinkedHashMap<String, JsonElement>()
            for ((k, v) in rawDoc) {
                if (k != KEY_VERSION && k != KEY_UPDATED_BY) {
                    docMap[k] = v
                }
            }
            docMap[KEY_FEATURES] = JsonObject(featuresMap)
            docMap[KEY_AUDIO] = JsonObject(audioMap)
            docMap[KEY_TRANSPORT] = JsonObject(transportMap)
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
    var audioCodec: String = SettingsDocument.DEFAULT_AUDIO_CODEC,
    var audioFrameDurationMs: Int = SettingsDocument.DEFAULT_AUDIO_FRAME_DURATION_MS,
    var micBitrateKbps: Int = SettingsDocument.DEFAULT_MIC_BITRATE_KBPS,
    var audioBitrateKbps: Int = SettingsDocument.DEFAULT_AUDIO_BITRATE_KBPS,
    var opusComplexity: Int = SettingsDocument.DEFAULT_OPUS_COMPLEXITY,
    var opusFec: Boolean = SettingsDocument.DEFAULT_OPUS_FEC,
    var jitterTargetMs: Int = SettingsDocument.DEFAULT_JITTER_TARGET_MS,
    var transportPreferUdpMedia: Boolean = SettingsDocument.DEFAULT_PREFER_UDP_MEDIA,
    var mouseSensitivity: Double = SettingsDocument.DEFAULT_MOUSE_SENSITIVITY,
    var mouseDeadzone: Double = SettingsDocument.DEFAULT_MOUSE_DEADZONE,
    var mousePollIntervalMs: Int = SettingsDocument.DEFAULT_MOUSE_POLL_INTERVAL_MS,
) {
    fun setFeatureEnabled(featureId: String, enabled: Boolean) {
        when (featureId) {
            SettingsDocument.FEATURE_MIC -> micEnabled = enabled
            SettingsDocument.FEATURE_PC_AUDIO -> pcAudioEnabled = enabled
            SettingsDocument.FEATURE_PHONE_AUDIO -> phoneAudioEnabled = enabled
        }
    }

    fun applyPreset(preset: SettingsPreset) {
        when (preset) {
            SettingsPreset.LOW_LATENCY -> {
                audioCodec = AudioParams.CODEC_OPUS
                audioFrameDurationMs = 10
                micBitrateKbps = 48
                audioBitrateKbps = 128
                opusComplexity = 5
                opusFec = false
                jitterTargetMs = 20
                transportPreferUdpMedia = true
                mousePollIntervalMs = 4
            }
            SettingsPreset.BALANCED -> {
                audioCodec = AudioParams.CODEC_OPUS
                audioFrameDurationMs = 20
                micBitrateKbps = 32
                audioBitrateKbps = 96
                opusComplexity = 5
                opusFec = true
                jitterTargetMs = 60
                transportPreferUdpMedia = true
                mousePollIntervalMs = 8
            }
            SettingsPreset.HIGH_QUALITY -> {
                audioCodec = AudioParams.CODEC_OPUS
                audioFrameDurationMs = 20
                micBitrateKbps = 96
                audioBitrateKbps = 256
                opusComplexity = 10
                opusFec = true
                jitterTargetMs = 60
                transportPreferUdpMedia = true
                mousePollIntervalMs = 8
            }
            SettingsPreset.LOSSLESS_PCM16 -> {
                audioCodec = AudioParams.CODEC_PCM16
                audioFrameDurationMs = 20
                micBitrateKbps = 64
                audioBitrateKbps = 192
                opusComplexity = 5
                opusFec = true
                jitterTargetMs = 40
                transportPreferUdpMedia = true
                mousePollIntervalMs = 8
            }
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
