package com.phoneperiph.protocol

/**
 * Mouse payload on channel 4 (7 bytes little-endian).
 */
data class MouseEvent(
    val dx: Short,
    val dy: Short,
    val wheel: Short,
    val buttonsMask: Int,
) {
    init {
        require(buttonsMask in 0..0xFF) { "buttonsMask out of range: $buttonsMask" }
    }

    fun encode(): ByteArray {
        val out = ByteArray(PAYLOAD_SIZE)
        writeI16Le(out, 0, dx)
        writeI16Le(out, 2, dy)
        writeI16Le(out, 4, wheel)
        out[6] = buttonsMask.toByte()
        return out
    }

    companion object {
        const val PAYLOAD_SIZE: Int = 7
        const val BUTTON_LEFT: Int = 0x01
        const val BUTTON_RIGHT: Int = 0x02
        const val BUTTON_MIDDLE: Int = 0x04

        fun decode(payload: ByteArray): MouseEvent {
            if (payload.size != PAYLOAD_SIZE) {
                throw ProtocolException("Mouse payload must be $PAYLOAD_SIZE bytes, got ${payload.size}")
            }
            return MouseEvent(
                dx = readI16Le(payload, 0),
                dy = readI16Le(payload, 2),
                wheel = readI16Le(payload, 4),
                buttonsMask = payload[6].toInt() and 0xFF,
            )
        }
    }
}

/**
 * Keyboard payload on channel 5 (u8 op + data).
 */
sealed interface KeyboardEvent {
    fun encode(): ByteArray

    data class Text(val text: String) : KeyboardEvent {
        override fun encode(): ByteArray {
            val textBytes = text.encodeToByteArray()
            val out = ByteArray(1 + textBytes.size)
            out[0] = OP_TEXT.toByte()
            textBytes.copyInto(out, destinationOffset = 1)
            return out
        }
    }

    data class KeyDown(val virtualKeyCode: Int) : KeyboardEvent {
        init {
            require(virtualKeyCode in 0..0xFFFF) { "virtualKeyCode out of range: $virtualKeyCode" }
        }

        override fun encode(): ByteArray = encodeKeyOp(OP_KEY_DOWN, virtualKeyCode)
    }

    data class KeyUp(val virtualKeyCode: Int) : KeyboardEvent {
        init {
            require(virtualKeyCode in 0..0xFFFF) { "virtualKeyCode out of range: $virtualKeyCode" }
        }

        override fun encode(): ByteArray = encodeKeyOp(OP_KEY_UP, virtualKeyCode)
    }

    data class Unknown(val op: Int, val rawData: ByteArray) : KeyboardEvent {
        override fun encode(): ByteArray {
            val out = ByteArray(1 + rawData.size)
            out[0] = op.toByte()
            rawData.copyInto(out, destinationOffset = 1)
            return out
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Unknown) return false
            return op == other.op && rawData.contentEquals(other.rawData)
        }

        override fun hashCode(): Int = 31 * op + rawData.contentHashCode()
    }

    companion object {
        const val OP_TEXT: Int = 1
        const val OP_KEY_DOWN: Int = 2
        const val OP_KEY_UP: Int = 3

        fun decode(payload: ByteArray): KeyboardEvent {
            if (payload.isEmpty()) {
                throw ProtocolException("Keyboard payload must contain at least 1 op byte")
            }
            val op = payload[0].toInt() and 0xFF
            return when (op) {
                OP_TEXT -> Text(payload.decodeToString(startIndex = 1, endIndex = payload.size))
                OP_KEY_DOWN -> {
                    if (payload.size != 3) {
                        throw ProtocolException("keyDown payload must be 3 bytes, got ${payload.size}")
                    }
                    KeyDown(readU16Le(payload, 1))
                }
                OP_KEY_UP -> {
                    if (payload.size != 3) {
                        throw ProtocolException("keyUp payload must be 3 bytes, got ${payload.size}")
                    }
                    KeyUp(readU16Le(payload, 1))
                }
                else -> Unknown(op, payload.copyOfRange(1, payload.size))
            }
        }

        private fun encodeKeyOp(op: Int, vk: Int): ByteArray = byteArrayOf(
            op.toByte(),
            (vk and 0xFF).toByte(),
            ((vk ushr 8) and 0xFF).toByte(),
        )
    }
}

private fun writeI16Le(dest: ByteArray, offset: Int, value: Short) {
    val v = value.toInt()
    dest[offset] = (v and 0xFF).toByte()
    dest[offset + 1] = ((v ushr 8) and 0xFF).toByte()
}

private fun readI16Le(src: ByteArray, offset: Int): Short {
    val low = src[offset].toInt() and 0xFF
    val high = src[offset + 1].toInt() and 0xFF
    return (low or (high shl 8)).toShort()
}

private fun readU16Le(src: ByteArray, offset: Int): Int {
    val low = src[offset].toInt() and 0xFF
    val high = src[offset + 1].toInt() and 0xFF
    return low or (high shl 8)
}
