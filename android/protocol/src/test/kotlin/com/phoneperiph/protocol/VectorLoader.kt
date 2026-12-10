package com.phoneperiph.protocol

import java.io.File

internal object VectorLoader {
    fun loadText(fileName: String): String {
        val dir = findVectorsDir()
        val file = File(dir, fileName)
        require(file.isFile) { "Golden vector file not found: ${file.absolutePath}" }
        return file.readText(Charsets.UTF_8)
    }

    private fun findVectorsDir(): File {
        var current: File? = File(System.getProperty("user.dir")).canonicalFile
        while (current != null) {
            val candidate = File(current, "protocol-vectors")
            if (candidate.isDirectory && File(candidate, "frame_vectors.json").isFile) {
                return candidate
            }
            current = current.parentFile
        }
        error("Could not locate protocol-vectors directory from ${System.getProperty("user.dir")}")
    }
}

internal fun String.hexToBytes(): ByteArray {
    require(length % 2 == 0) { "Odd hex length: $length" }
    return ByteArray(length / 2) { i ->
        substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }
}

internal fun ByteArray.toHex(): String = joinToString(separator = "") { b ->
    "%02x".format(b.toInt() and 0xFF)
}
