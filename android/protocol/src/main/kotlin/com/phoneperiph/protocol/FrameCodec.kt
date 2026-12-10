package com.phoneperiph.protocol

/**
 * Parsed 16-byte little-endian frame header.
 */
data class FrameHeader(
    val payloadLength: Int,
    val channel: Int,
    val kind: Int,
    val flags: Int,
    val timestampUs: Long,
) {
    init {
        require(payloadLength in 0..ProtocolConstants.MAX_PAYLOAD_LENGTH) {
            "payloadLength out of range: $payloadLength"
        }
        require(channel in 0..0xFF) { "channel out of range: $channel" }
        require(kind in 0..0xFF) { "kind out of range: $kind" }
        require(flags in 0..0xFFFF) { "flags out of range: $flags" }
    }

    val isGapOrSilence: Boolean
        get() = (flags and ProtocolConstants.FLAG_GAP_OR_SILENCE) != 0
}

/**
 * Complete protocol frame consisting of header fields and raw payload bytes.
 */
data class Frame(
    val channel: Int,
    val kind: Int = 0,
    val flags: Int = 0,
    val timestampUs: Long = 0L,
    val payload: ByteArray = ByteArray(0),
) {
    init {
        require(channel in 0..0xFF) { "channel out of range: $channel" }
        require(kind in 0..0xFF) { "kind out of range: $kind" }
        require(flags in 0..0xFFFF) { "flags out of range: $flags" }
        if (payload.size > ProtocolConstants.MAX_PAYLOAD_LENGTH) {
            throw ProtocolException(
                "Payload length ${payload.size} exceeds max ${ProtocolConstants.MAX_PAYLOAD_LENGTH}"
            )
        }
    }

    val isGapOrSilence: Boolean
        get() = (flags and ProtocolConstants.FLAG_GAP_OR_SILENCE) != 0

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Frame) return false
        return channel == other.channel &&
            kind == other.kind &&
            flags == other.flags &&
            timestampUs == other.timestampUs &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = channel
        result = 31 * result + kind
        result = 31 * result + flags
        result = 31 * result + timestampUs.hashCode()
        result = 31 * result + payload.contentHashCode()
        return result
    }
}

/**
 * Little-endian encoder/decoder for PhonePeriph 16-byte-header frames.
 */
object FrameCodec {

    fun encode(frame: Frame): ByteArray {
        val out = ByteArray(ProtocolConstants.HEADER_SIZE + frame.payload.size)
        writeHeader(
            payloadLength = frame.payload.size,
            channel = frame.channel,
            kind = frame.kind,
            flags = frame.flags,
            timestampUs = frame.timestampUs,
            dest = out,
            offset = 0,
        )
        frame.payload.copyInto(out, destinationOffset = ProtocolConstants.HEADER_SIZE)
        return out
    }

    fun encodeHeader(
        payloadLength: Int,
        channel: Int,
        kind: Int = 0,
        flags: Int = 0,
        timestampUs: Long = 0L,
    ): ByteArray {
        val header = ByteArray(ProtocolConstants.HEADER_SIZE)
        writeHeader(payloadLength, channel, kind, flags, timestampUs, header, 0)
        return header
    }

    fun writeHeader(
        payloadLength: Int,
        channel: Int,
        kind: Int,
        flags: Int,
        timestampUs: Long,
        dest: ByteArray,
        offset: Int = 0,
    ) {
        if (payloadLength !in 0..ProtocolConstants.MAX_PAYLOAD_LENGTH) {
            throw ProtocolException(
                "Payload length $payloadLength exceeds max ${ProtocolConstants.MAX_PAYLOAD_LENGTH}"
            )
        }
        require(channel in 0..0xFF) { "channel out of range: $channel" }
        require(kind in 0..0xFF) { "kind out of range: $kind" }
        require(flags in 0..0xFFFF) { "flags out of range: $flags" }
        require(offset >= 0 && offset + ProtocolConstants.HEADER_SIZE <= dest.size) {
            "Destination buffer too small at offset $offset"
        }

        // u32 LE payloadLength
        dest[offset + 0] = (payloadLength and 0xFF).toByte()
        dest[offset + 1] = ((payloadLength ushr 8) and 0xFF).toByte()
        dest[offset + 2] = ((payloadLength ushr 16) and 0xFF).toByte()
        dest[offset + 3] = ((payloadLength ushr 24) and 0xFF).toByte()

        // u8 channel, u8 kind
        dest[offset + 4] = channel.toByte()
        dest[offset + 5] = kind.toByte()

        // u16 LE flags
        dest[offset + 6] = (flags and 0xFF).toByte()
        dest[offset + 7] = ((flags ushr 8) and 0xFF).toByte()

        // u64 LE timestampUs
        for (i in 0 until 8) {
            dest[offset + 8 + i] = ((timestampUs ushr (i * 8)) and 0xFFL).toByte()
        }
    }

    fun decodeHeader(bytes: ByteArray, offset: Int = 0): FrameHeader {
        if (offset < 0 || offset + ProtocolConstants.HEADER_SIZE > bytes.size) {
            throw ProtocolException("Insufficient bytes for 16-byte frame header")
        }

        val payloadLengthU32: Long =
            (bytes[offset + 0].toLong() and 0xFFL) or
                ((bytes[offset + 1].toLong() and 0xFFL) shl 8) or
                ((bytes[offset + 2].toLong() and 0xFFL) shl 16) or
                ((bytes[offset + 3].toLong() and 0xFFL) shl 24)

        if (payloadLengthU32 > ProtocolConstants.MAX_PAYLOAD_LENGTH.toLong()) {
            throw ProtocolException(
                "Frame payloadLength $payloadLengthU32 exceeds maximum ${ProtocolConstants.MAX_PAYLOAD_LENGTH}"
            )
        }

        val channel = bytes[offset + 4].toInt() and 0xFF
        val kind = bytes[offset + 5].toInt() and 0xFF
        val flags = (bytes[offset + 6].toInt() and 0xFF) or
            ((bytes[offset + 7].toInt() and 0xFF) shl 8)

        var timestampUs = 0L
        for (i in 0 until 8) {
            timestampUs = timestampUs or ((bytes[offset + 8 + i].toLong() and 0xFFL) shl (i * 8))
        }

        return FrameHeader(
            payloadLength = payloadLengthU32.toInt(),
            channel = channel,
            kind = kind,
            flags = flags,
            timestampUs = timestampUs,
        )
    }

    fun createDecoder(): FrameDecoder = FrameDecoder()
}

/**
 * Stateful streaming frame decoder tolerating arbitrary chunk boundaries (1-byte reads,
 * partial headers, partial payloads, and multiple coalesced frames per feed).
 *
 * Once a fatal protocol error occurs (such as payloadLength > 1 MiB), the decoder enters a
 * terminal failed state and throws [ProtocolException] on that call and any future calls.
 */
class FrameDecoder {
    private val headerBuffer = ByteArray(ProtocolConstants.HEADER_SIZE)
    private var headerBytesRead = 0
    private var currentHeader: FrameHeader? = null
    private var payloadBuffer: ByteArray? = null
    private var payloadBytesRead = 0

    var isFailed: Boolean = false
        private set

    val pendingByteCount: Int
        get() = if (currentHeader != null) {
            ProtocolConstants.HEADER_SIZE + payloadBytesRead
        } else {
            headerBytesRead
        }

    val hasPendingBytes: Boolean
        get() = pendingByteCount > 0

    fun feed(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): List<Frame> {
        require(offset >= 0 && length >= 0 && offset + length <= data.size) {
            "Invalid slice offset=$offset length=$length for size=${data.size}"
        }
        if (isFailed) {
            throw ProtocolException("FrameDecoder is in a failed state; close the transport")
        }
        if (length == 0) {
            return emptyList()
        }

        val frames = ArrayList<Frame>(2)
        var pos = offset
        val end = offset + length

        while (pos < end) {
            val activeHeader = currentHeader
            if (activeHeader == null) {
                val needed = ProtocolConstants.HEADER_SIZE - headerBytesRead
                val toCopy = minOf(needed, end - pos)
                data.copyInto(headerBuffer, destinationOffset = headerBytesRead, startIndex = pos, endIndex = pos + toCopy)
                headerBytesRead += toCopy
                pos += toCopy

                if (headerBytesRead == ProtocolConstants.HEADER_SIZE) {
                    val parsed = try {
                        FrameCodec.decodeHeader(headerBuffer, 0)
                    } catch (e: ProtocolException) {
                        isFailed = true
                        throw e
                    }
                    headerBytesRead = 0
                    if (parsed.payloadLength == 0) {
                        frames.add(
                            Frame(
                                channel = parsed.channel,
                                kind = parsed.kind,
                                flags = parsed.flags,
                                timestampUs = parsed.timestampUs,
                                payload = ByteArray(0),
                            )
                        )
                    } else {
                        currentHeader = parsed
                        payloadBuffer = ByteArray(parsed.payloadLength)
                        payloadBytesRead = 0
                    }
                }
            } else {
                val buf = payloadBuffer!!
                val needed = activeHeader.payloadLength - payloadBytesRead
                val toCopy = minOf(needed, end - pos)
                data.copyInto(buf, destinationOffset = payloadBytesRead, startIndex = pos, endIndex = pos + toCopy)
                payloadBytesRead += toCopy
                pos += toCopy

                if (payloadBytesRead == activeHeader.payloadLength) {
                    frames.add(
                        Frame(
                            channel = activeHeader.channel,
                            kind = activeHeader.kind,
                            flags = activeHeader.flags,
                            timestampUs = activeHeader.timestampUs,
                            payload = buf,
                        )
                    )
                    currentHeader = null
                    payloadBuffer = null
                    payloadBytesRead = 0
                }
            }
        }

        return frames
    }
}
