package com.phoneperiph.audio

class Pcm16AudioCodec : AudioCodec {
    override val id: String = CODEC_ID

    override fun encode(pcm16: ShortArray): ByteArray {
        val bytes = ByteArray(pcm16.size * 2)
        pcm16ToBytes(pcm16, bytes)
        return bytes
    }

    override fun decode(payload: ByteArray): ShortArray {
        require(payload.size % 2 == 0) { "PCM16 byte length must be even, got ${payload.size}" }
        val shorts = ShortArray(payload.size / 2)
        bytesToPcm16(payload, shorts)
        return shorts
    }

    companion object {
        const val CODEC_ID = "pcm16"

        fun bytesToPcm16(pcm16Le: ByteArray, dest: ShortArray) {
            val samples = minOf(pcm16Le.size / 2, dest.size)
            for (i in 0 until samples) {
                val lo = pcm16Le[i * 2].toInt() and 0xFF
                val hi = pcm16Le[i * 2 + 1].toInt()
                dest[i] = ((hi shl 8) or lo).toShort()
            }
        }

        fun pcm16ToBytes(pcm16: ShortArray, dest: ByteArray, count: Int = pcm16.size) {
            val n = minOf(count, pcm16.size, dest.size / 2)
            for (i in 0 until n) {
                val s = pcm16[i].toInt()
                dest[i * 2] = (s and 0xFF).toByte()
                dest[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
            }
        }
    }
}
