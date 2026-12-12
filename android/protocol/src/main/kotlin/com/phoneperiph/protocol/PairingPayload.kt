package com.phoneperiph.protocol

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * QR pairing payload encoded as:
 * `phoneperiph://pair?v=2&id=<pcDeviceId>&name=<pcName>&host=<primaryIp>&port=<47801>&secret=<base64>&fp=<64hexSha256>&hosts=<ip1,ip2>`
 */
data class PairingPayload(
    val version: Int = ProtocolConstants.PROTOCOL_VERSION,
    val deviceId: String,
    val deviceName: String,
    val host: String,
    val port: Int = ProtocolConstants.DEFAULT_PC_TLS_PORT,
    val secretBase64: String,
    val certFingerprintSha256: String,
    val hosts: List<String> = emptyList(),
) {
    val normalizedFingerprint: String = normalizeFingerprint(certFingerprintSha256)

    val allCandidateHosts: List<String> = buildList {
        if (host.isNotBlank()) add(host.trim())
        for (h in hosts) {
            val trimmed = h.trim()
            if (trimmed.isNotEmpty() && trimmed !in this) {
                add(trimmed)
            }
        }
    }

    init {
        if (version < 2) {
            throw ProtocolException("Pairing version must be >= 2: $version")
        }
        if (deviceId.isBlank()) {
            throw ProtocolException("Pairing deviceId must not be empty")
        }
        if (port !in 1..65535) {
            throw ProtocolException("Pairing port out of range: $port")
        }
        AuthHelper.decodeSecretBase64(secretBase64.trim())
        if (allCandidateHosts.isEmpty()) {
            throw ProtocolException("Pairing payload must include at least one host")
        }
    }

    fun toUriString(): String {
        val params = buildList {
            add("v=${urlEncode(version.toString())}")
            add("id=${urlEncode(deviceId.trim())}")
            add("name=${urlEncode(deviceName.trim().ifEmpty { "PC" })}")
            add("host=${urlEncode(allCandidateHosts.first())}")
            add("port=${urlEncode(port.toString())}")
            add("secret=${urlEncode(secretBase64.trim())}")
            add("fp=${urlEncode(normalizedFingerprint)}")
            if (allCandidateHosts.isNotEmpty()) {
                add("hosts=${urlEncode(allCandidateHosts.joinToString(","))}")
            }
        }
        return "phoneperiph://pair?${params.joinToString("&")}"
    }

    companion object {
        const val SCHEME: String = "phoneperiph"
        const val AUTHORITY: String = "pair"

        fun normalizeFingerprint(raw: String): String {
            val cleaned = raw.replace(":", "").replace(" ", "").trim().lowercase()
            if (cleaned.length != 64 || !cleaned.all { it in '0'..'9' || it in 'a'..'f' }) {
                throw ProtocolException("Invalid SHA-256 certificate fingerprint (expected 64 hex chars)")
            }
            return cleaned
        }

        fun formatFingerprintColon(hex64: String): String {
            val norm = normalizeFingerprint(hex64).uppercase()
            return norm.chunked(2).joinToString(":")
        }

        fun parse(uriString: String): PairingPayload {
            val trimmed = uriString.trim()
            val uri = try {
                URI(trimmed)
            } catch (e: Exception) {
                throw ProtocolException("Invalid pairing URI syntax", e)
            }
            if (!SCHEME.equals(uri.scheme, ignoreCase = true) ||
                !AUTHORITY.equals(uri.authority, ignoreCase = true)
            ) {
                throw ProtocolException("Unsupported pairing URI scheme/host: ${uri.scheme}://${uri.authority}")
            }

            val rawQuery = uri.rawQuery
                ?: throw ProtocolException("Pairing URI missing query parameters")
            val query = parseQuery(rawQuery)

            val version = query["v"]?.toIntOrNull()
                ?: throw ProtocolException("Pairing URI missing integer 'v'")
            val deviceId = query["id"]?.takeIf { it.isNotBlank() }
                ?: throw ProtocolException("Pairing URI missing 'id'")
            val deviceName = query["name"].orEmpty().ifBlank { "PC" }
            val port = query["port"]?.toIntOrNull()
                ?: throw ProtocolException("Pairing URI missing integer 'port'")
            val secret = query["secret"]?.takeIf { it.isNotBlank() }
                ?: throw ProtocolException("Pairing URI missing 'secret'")
            val fp = query["fp"]?.takeIf { it.isNotBlank() }
                ?: throw ProtocolException("Pairing URI missing 'fp'")
            val host = query["host"].orEmpty().trim()
            val hosts = query["hosts"]
                ?.split(',')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?: emptyList()

            val primaryHost = host.ifEmpty { hosts.firstOrNull().orEmpty() }
            if (primaryHost.isEmpty()) {
                throw ProtocolException("Pairing URI missing 'host'")
            }

            return PairingPayload(
                version = version,
                deviceId = deviceId,
                deviceName = deviceName,
                host = primaryHost,
                port = port,
                secretBase64 = secret,
                certFingerprintSha256 = fp,
                hosts = hosts.ifEmpty { listOf(primaryHost) },
            )
        }

        private fun parseQuery(rawQuery: String): Map<String, String> {
            val map = LinkedHashMap<String, String>()
            for (pair in rawQuery.split('&')) {
                if (pair.isEmpty()) continue
                val eqIdx = pair.indexOf('=')
                if (eqIdx <= 0) continue
                val key = URLDecoder.decode(pair.substring(0, eqIdx), Charsets.UTF_8.name())
                val value = URLDecoder.decode(pair.substring(eqIdx + 1), Charsets.UTF_8.name())
                map[key] = value
            }
            return map
        }

        private fun urlEncode(value: String): String =
            URLEncoder.encode(value, Charsets.UTF_8.name())
    }
}
