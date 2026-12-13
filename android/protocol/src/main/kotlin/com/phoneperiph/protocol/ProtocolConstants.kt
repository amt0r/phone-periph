package com.phoneperiph.protocol

/**
 * Protocol-wide constants defined by docs/PROTOCOL.md.
 */
object ProtocolConstants {
    const val PROTOCOL_VERSION: Int = 2
    const val MIN_PROTOCOL_VERSION: Int = 1

    const val HEADER_SIZE: Int = 16
    const val MAX_PAYLOAD_LENGTH: Int = 1024 * 1024 // 1 MiB

    const val NONCE_LENGTH: Int = 16
    const val SECRET_LENGTH: Int = 32
    const val AUTH_PROOF_LENGTH: Int = 32
    const val AUTH_DOMAIN: String = "phoneperiph-v1"
    const val UDP_KDF_DOMAIN: String = "phoneperiph-udp-v2"
    const val USB_WAKE_MAGIC: String = "PPW2"

    const val AUTH_FAIL_REASON_BUSY: String = "busy"
    const val BYE_REASON_SWITCHED_TO_OTHER_DEVICE: String = "switched_to_other_device"
    const val BYE_REASON_PC_SHUTDOWN: String = "pc_shutdown"
    const val BYE_REASON_AGENT_STOPPED: String = "agent_stopped"

    fun isPcShutdownByeReason(reason: String?): Boolean =
        reason == BYE_REASON_PC_SHUTDOWN || reason == BYE_REASON_AGENT_STOPPED

    fun formatBusyAuthFailReason(activePeerName: String?): String {
        val trimmed = activePeerName?.trim()
        return if (trimmed.isNullOrEmpty()) {
            AUTH_FAIL_REASON_BUSY
        } else {
            "$AUTH_FAIL_REASON_BUSY:$trimmed"
        }
    }

    fun isBusyAuthFailReason(reason: String?): Boolean =
        !reason.isNullOrEmpty() &&
            (reason == AUTH_FAIL_REASON_BUSY || reason.startsWith("$AUTH_FAIL_REASON_BUSY:"))

    fun extractBusyPeerName(reason: String?): String? {
        if (reason.isNullOrEmpty() || !reason.startsWith("$AUTH_FAIL_REASON_BUSY:")) {
            return null
        }
        val peerName = reason.substring(AUTH_FAIL_REASON_BUSY.length + 1).trim()
        return peerName.ifEmpty { null }
    }

    /** Header flag bit 0: audio gap/silence marker (payload may be empty). */
    const val FLAG_GAP_OR_SILENCE: Int = 0x0001

    /** Header flag bit 1: sender hint to transmit frame over reliable TLS TCP instead of UDP. */
    const val FLAG_RELIABLE: Int = 0x0002

    const val AUDIO_FRAME_DURATION_MS: Int = 20

    const val DEFAULT_LEGACY_PHONE_PORT: Int = 47800
    const val DEFAULT_PC_TLS_PORT: Int = 47801
    const val DEFAULT_UDP_MEDIA_PORT: Int = 47802
    const val DEFAULT_USB_WAKE_PORT: Int = 47803
    const val MAX_UDP_FRAME_BYTES: Int = 1200
    const val BLE_PRESENCE_SERVICE_UUID: String = "7b8f4c10-9a2e-4f3b-8c1d-5e6a7b8c9d01"
    const val BLE_MANUFACTURER_ID: Int = 0x1337
    const val BLE_PRESENCE_PAYLOAD: String = "PhonePeriph"

    val DEFAULT_V2_CAPS: List<String> = listOf(
        "mic",
        "pcAudio",
        "phoneAudio",
        "mouse",
        "keyboard",
        "opus",
        "udp",
        "tls",
        "reverse",
    )
}

object FrameKinds {
    const val DEFAULT: Int = 0
    const val AUDIO_OPUS: Int = 1
    const val UDP_PROBE: Int = 2
    const val UDP_PROBE_ACK: Int = 3
}

/**
 * Logical channel numbers (0..255). Unknown channels must be ignored, never fatal.
 */
object Channels {
    const val CONTROL: Int = 0
    const val MIC: Int = 1
    const val PC_AUDIO: Int = 2
    const val PHONE_AUDIO: Int = 3
    const val MOUSE: Int = 4
    const val KEYBOARD: Int = 5
    const val FIRST_VIDEO_CHANNEL: Int = 16

    fun isKnownMvpChannel(channel: Int): Boolean = channel in CONTROL..KEYBOARD

    fun isAudioChannel(channel: Int): Boolean = channel in MIC..PHONE_AUDIO

    fun isVideoReserved(channel: Int): Boolean = channel >= FIRST_VIDEO_CHANNEL
}

/**
 * Raised on fatal wire-protocol violations (e.g., payload > 1 MiB, malformed control JSON, invalid handshake inputs).
 */
class ProtocolException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
