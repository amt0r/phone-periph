package com.phoneperiph.data

import com.phoneperiph.protocol.PairingPayload
import com.phoneperiph.protocol.ProtocolConstants
import com.phoneperiph.protocol.SettingsDocument
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Extension seam for shared/local application settings synchronized with protocol `Settings` messages.
 */
interface SettingsStore {
    val settings: Flow<AppSettingsEntity?>
    val sharedSettings: Flow<SettingsDocument>
    suspend fun getSettings(): AppSettingsEntity
    suspend fun saveSettings(version: Long, json: String)
    suspend fun getSharedSettings(): SettingsDocument
    suspend fun saveSharedSettings(doc: SettingsDocument)
}

@Serializable
data class LocalAppConfig(
    val host: String = "",
    val autoStartOnBoot: Boolean = false,
    val deviceId: String = "",
    val pcPort: Int = ProtocolConstants.DEFAULT_PC_TLS_PORT,
    val pcHosts: List<String> = emptyList(),
    val pinnedCertFingerprint: String = "",
    val pcDeviceId: String = "",
    val pcName: String = "",
    val allowLegacyPlaintext: Boolean = false,
    val onboardingCompleted: Boolean = false
)

@Singleton
class RoomSettingsStore @Inject constructor(
    private val appSettingsDao: AppSettingsDao,
    private val logBuffer: LogBuffer
) : SettingsStore {
    private val jsonFormat = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    override val settings: Flow<AppSettingsEntity?> = appSettingsDao.observe()

    override val sharedSettings: Flow<SettingsDocument> =
        appSettingsDao.observeById(SHARED_SETTINGS_ROW_ID).map { entity ->
            if (entity == null) {
                SettingsDocument.default()
            } else {
                runCatching { SettingsDocument.fromStorageJsonString(entity.json) }
                    .getOrElse { SettingsDocument.default(version = entity.version) }
            }
        }

    override suspend fun getSettings(): AppSettingsEntity {
        return appSettingsDao.get() ?: AppSettingsEntity(
            id = 1,
            version = 1L,
            json = jsonFormat.encodeToString(LocalAppConfig())
        ).also { initial ->
            appSettingsDao.upsert(initial)
            logBuffer.i(TAG, "Initialized AppSettingsEntity v=${initial.version}")
        }
    }

    override suspend fun saveSettings(version: Long, json: String) {
        val entity = AppSettingsEntity(id = 1, version = version, json = json)
        appSettingsDao.upsert(entity)
        logBuffer.d(TAG, "Saved AppSettingsEntity v=$version")
    }

    override suspend fun getSharedSettings(): SettingsDocument {
        val existing = appSettingsDao.getById(SHARED_SETTINGS_ROW_ID)
        if (existing != null) {
            val parsed = runCatching { SettingsDocument.fromStorageJsonString(existing.json) }.getOrNull()
            if (parsed != null) return parsed
        }
        val initial = SettingsDocument.default()
        appSettingsDao.upsert(
            AppSettingsEntity(
                id = SHARED_SETTINGS_ROW_ID,
                version = initial.version,
                json = initial.toStorageJsonString()
            )
        )
        logBuffer.i(TAG, "Initialized shared SettingsDocument v=${initial.version}")
        return initial
    }

    override suspend fun saveSharedSettings(doc: SettingsDocument) {
        val entity = AppSettingsEntity(
            id = SHARED_SETTINGS_ROW_ID,
            version = doc.version,
            json = doc.toStorageJsonString()
        )
        appSettingsDao.upsert(entity)
        logBuffer.d(TAG, "Saved shared SettingsDocument v=${doc.version} updatedBy=${doc.updatedBy}")
    }

    companion object {
        const val SHARED_SETTINGS_ROW_ID = 2
        private const val TAG = "SettingsStore"
    }
}

@Singleton
class LinkConfigRepository @Inject constructor(
    private val pairedDeviceDao: PairedDeviceDao,
    private val sessionLogDao: SessionLogDao,
    private val settingsStore: SettingsStore,
    private val logBuffer: LogBuffer
) {
    private val jsonFormat = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun observeDefaultDevice(): Flow<PairedDevice?> = pairedDeviceDao.observeById(DEFAULT_DEVICE_ID)

    fun observeLocalAppConfig(): Flow<LocalAppConfig> = settingsStore.settings.map { entity ->
        if (entity == null) {
            LocalAppConfig()
        } else {
            runCatching { jsonFormat.decodeFromString<LocalAppConfig>(entity.json) }
                .getOrDefault(LocalAppConfig())
        }
    }

    fun observeRecentSessions(limit: Int = 20): Flow<List<SessionLog>> = sessionLogDao.observeRecent(limit)

    suspend fun getDefaultDevice(): PairedDevice? = pairedDeviceDao.getById(DEFAULT_DEVICE_ID)

    suspend fun getLocalAppConfig(): LocalAppConfig {
        val current = settingsStore.getSettings()
        return runCatching {
            jsonFormat.decodeFromString<LocalAppConfig>(current.json)
        }.getOrDefault(LocalAppConfig())
    }

    suspend fun savePairingPayload(payload: PairingPayload) {
        val existing = pairedDeviceDao.getById(DEFAULT_DEVICE_ID)
        val updated = PairedDevice(
            id = DEFAULT_DEVICE_ID,
            name = payload.deviceName,
            secret = payload.secretBase64,
            lastEndpoint = payload.host,
            lastTransport = existing?.lastTransport ?: "tls",
            lastSeen = System.currentTimeMillis()
        )
        pairedDeviceDao.upsert(updated)

        val currentSettings = settingsStore.getSettings()
        val parsed = runCatching {
            jsonFormat.decodeFromString<LocalAppConfig>(currentSettings.json)
        }.getOrDefault(LocalAppConfig())
        val nextConfig = parsed.copy(
            host = payload.host,
            pcPort = payload.port,
            pcHosts = payload.allCandidateHosts,
            pinnedCertFingerprint = payload.normalizedFingerprint,
            pcDeviceId = payload.deviceId,
            pcName = payload.deviceName
        )
        settingsStore.saveSettings(
            version = currentSettings.version + 1L,
            json = jsonFormat.encodeToString(nextConfig)
        )
        logBuffer.i(
            TAG,
            "Saved QR pairing for PC '${payload.deviceName}' (pin=${payload.normalizedFingerprint.take(12)}..., hosts=${payload.allCandidateHosts}:${payload.port})"
        )
    }

    suspend fun clearPairing() {
        val existing = pairedDeviceDao.getById(DEFAULT_DEVICE_ID)
        if (existing != null) {
            pairedDeviceDao.upsert(
                existing.copy(
                    secret = "",
                    lastEndpoint = "",
                    lastTransport = "none",
                    lastSeen = System.currentTimeMillis()
                )
            )
        }
        val currentSettings = settingsStore.getSettings()
        val parsed = runCatching {
            jsonFormat.decodeFromString<LocalAppConfig>(currentSettings.json)
        }.getOrDefault(LocalAppConfig())
        settingsStore.saveSettings(
            version = currentSettings.version + 1L,
            json = jsonFormat.encodeToString(
                parsed.copy(
                    host = "",
                    pcHosts = emptyList(),
                    pinnedCertFingerprint = "",
                    pcDeviceId = "",
                    pcName = ""
                )
            )
        )
        logBuffer.i(TAG, "Cleared PC pairing config and TLS pin")
    }

    suspend fun saveLastSuccessfulPcHost(host: String) {
        val normalized = host.trim()
        if (normalized.isEmpty()) return
        val currentSettings = settingsStore.getSettings()
        val parsed = runCatching {
            jsonFormat.decodeFromString<LocalAppConfig>(currentSettings.json)
        }.getOrDefault(LocalAppConfig())
        val reordered = buildList {
            add(normalized)
            for (h in parsed.pcHosts) {
                if (!h.equals(normalized, ignoreCase = true)) add(h)
            }
        }
        if (parsed.host != normalized || parsed.pcHosts != reordered) {
            settingsStore.saveSettings(
                version = currentSettings.version + 1L,
                json = jsonFormat.encodeToString(parsed.copy(host = normalized, pcHosts = reordered))
            )
        }
    }

    suspend fun saveHostAndSecret(host: String, secret: String) {
        val existing = pairedDeviceDao.getById(DEFAULT_DEVICE_ID)
        val updated = PairedDevice(
            id = DEFAULT_DEVICE_ID,
            name = existing?.name ?: DEFAULT_DEVICE_NAME,
            secret = secret,
            lastEndpoint = host,
            lastTransport = existing?.lastTransport ?: "none",
            lastSeen = System.currentTimeMillis()
        )
        pairedDeviceDao.upsert(updated)

        val currentSettings = settingsStore.getSettings()
        val parsed = runCatching {
            jsonFormat.decodeFromString<LocalAppConfig>(currentSettings.json)
        }.getOrDefault(LocalAppConfig())
        if (parsed.host != host) {
            val nextVersion = currentSettings.version + 1L
            settingsStore.saveSettings(
                version = nextVersion,
                json = jsonFormat.encodeToString(parsed.copy(host = host))
            )
        }
        logBuffer.i(TAG, "Persisted host='${host.ifBlank { "<empty>" }}' secretLen=${secret.length} to Room")
    }

    suspend fun setAutoStartOnBoot(enabled: Boolean) {
        val currentSettings = settingsStore.getSettings()
        val parsed = runCatching {
            jsonFormat.decodeFromString<LocalAppConfig>(currentSettings.json)
        }.getOrDefault(LocalAppConfig())
        if (parsed.autoStartOnBoot != enabled) {
            settingsStore.saveSettings(
                version = currentSettings.version + 1L,
                json = jsonFormat.encodeToString(parsed.copy(autoStartOnBoot = enabled))
            )
            logBuffer.i(TAG, "Updated autoStartOnBoot=$enabled")
        }
    }

    suspend fun setOnboardingCompleted(completed: Boolean) {
        val currentSettings = settingsStore.getSettings()
        val parsed = runCatching {
            jsonFormat.decodeFromString<LocalAppConfig>(currentSettings.json)
        }.getOrDefault(LocalAppConfig())
        if (parsed.onboardingCompleted != completed) {
            settingsStore.saveSettings(
                version = currentSettings.version + 1L,
                json = jsonFormat.encodeToString(parsed.copy(onboardingCompleted = completed))
            )
            logBuffer.i(TAG, "Updated onboardingCompleted=$completed")
        }
    }

    suspend fun getOrCreateDeviceId(): String {
        val current = settingsStore.getSettings()
        val parsed = runCatching {
            jsonFormat.decodeFromString<LocalAppConfig>(current.json)
        }.getOrDefault(LocalAppConfig())
        if (parsed.deviceId.isNotBlank()) return parsed.deviceId
        val generated = java.util.UUID.randomUUID().toString()
        settingsStore.saveSettings(
            version = current.version + 1L,
            json = jsonFormat.encodeToString(parsed.copy(deviceId = generated))
        )
        return generated
    }

    suspend fun recordServiceSessionStart(transport: String = "skeleton"): Long {
        val id = sessionLogDao.insert(
            SessionLog(
                startedAt = System.currentTimeMillis(),
                endedAt = null,
                transport = transport,
                avgRttMs = null
            )
        )
        logBuffer.d(TAG, "Inserted SessionLog id=$id transport=$transport")
        return id
    }

    suspend fun recordServiceSessionEnd(id: Long, avgRttMs: Double? = null) {
        sessionLogDao.finishSession(id = id, endedAt = System.currentTimeMillis(), avgRttMs = avgRttMs)
        logBuffer.d(TAG, "Closed SessionLog id=$id")
    }

    companion object {
        const val DEFAULT_DEVICE_ID = "default"
        const val DEFAULT_DEVICE_NAME = "Primary PC"
        private const val TAG = "Repository"
    }
}
