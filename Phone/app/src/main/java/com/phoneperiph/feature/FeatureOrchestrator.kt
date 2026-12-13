package com.phoneperiph.feature

import android.content.Context
import com.phoneperiph.data.LinkConfigRepository
import com.phoneperiph.data.LogBuffer
import com.phoneperiph.data.SettingsStore
import com.phoneperiph.protocol.Channels
import com.phoneperiph.protocol.ControlJson
import com.phoneperiph.protocol.ControlMessage
import com.phoneperiph.protocol.Frame
import com.phoneperiph.protocol.SettingsDocument
import com.phoneperiph.protocol.SettingsDocumentBuilder
import com.phoneperiph.protocol.SettingsMergeDecision
import com.phoneperiph.protocol.SettingsPreset
import com.phoneperiph.protocol.SettingsSync
import com.phoneperiph.service.LinkService
import com.phoneperiph.session.Session
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Coordinates shared settings sync and feature lifecycle (`desired = enabled && connected`).
 * Reports every local feature state transition to the connected peer via `ControlMessage.FeatureState`.
 */
@Singleton
class FeatureOrchestrator internal constructor(
    private val featureRegistry: FeatureRegistry,
    private val settingsStore: SettingsStore,
    private val deviceIdProvider: suspend () -> String,
    private val logBuffer: LogBuffer,
    eagerInit: Boolean = true,
    private val onSettingsMirrored: (SettingsDocument) -> Unit = {},
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        featureRegistry: FeatureRegistry,
        settingsStore: SettingsStore,
        repository: LinkConfigRepository,
        logBuffer: LogBuffer,
    ) : this(
        featureRegistry = featureRegistry,
        settingsStore = settingsStore,
        deviceIdProvider = { repository.getOrCreateDeviceId() },
        logBuffer = logBuffer,
        eagerInit = true,
        onSettingsMirrored = { doc ->
            LinkService.saveQuickStartFeatureFlags(
                context = context,
                micEnabled = doc.micEnabled,
                phoneAudioEnabled = doc.phoneAudioEnabled,
            )
        },
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()
    private val stateReportGuard = Any()

    private val _settings = MutableStateFlow(SettingsDocument.default())
    val settings: StateFlow<SettingsDocument> = _settings.asStateFlow()

    val localStates: StateFlow<Map<String, FeatureState>> = featureRegistry.states

    private val _remoteStates = MutableStateFlow(defaultRemoteStates())
    val remoteStates: StateFlow<Map<String, FeatureState>> = _remoteStates.asStateFlow()

    private val _onDemandStartLatencyMs = MutableStateFlow<Map<String, Double>>(emptyMap())
    val onDemandStartLatencyMs: StateFlow<Map<String, Double>> = _onDemandStartLatencyMs.asStateFlow()

    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

    private var initialized = false
    private var localDeviceId = ""
    @Volatile private var activeSession: Session? = null
    private var controlRxJob: Job? = null
    private var stateReportJob: Job? = null
    private val lastReportedStates = HashMap<String, FeatureState>()
    private val activeScreenFeatures = LinkedHashSet<String>()
    private val startRequestTimestampsNs = ConcurrentHashMap<String, Long>()

    init {
        if (eagerInit) {
            scope.launch {
                mutex.withLock {
                    ensureInitializedLocked()
                }
            }
        }
    }

    suspend fun initialize() {
        mutex.withLock {
            ensureInitializedLocked()
        }
    }

    suspend fun updateSettings(transform: SettingsDocumentBuilder.() -> Unit) {
        mutex.withLock {
            ensureInitializedLocked()
            val updated = _settings.value.localEdit(localDeviceId, transform)
            settingsStore.saveSharedSettings(updated)
            _settings.value = updated
            onSettingsMirrored(updated)
            logBuffer.i(TAG, "Local settings updated: v=${updated.version} by=${updated.updatedBy}")
            activeSession?.let { session ->
                sendControl(session, updated.toControlMessage())
            }
            reconcileLocked()
        }
    }

    suspend fun setFeatureEnabled(featureId: String, enabled: Boolean) {
        updateSettings { setFeatureEnabled(featureId, enabled) }
    }

    suspend fun setMicSource(source: MicAudioSource) {
        updateSettings { micSource = source.label }
    }

    suspend fun setMicGain(gain: Double) {
        updateSettings { micGain = gain.coerceIn(0.0, 4.0) }
    }

    suspend fun setMouseSensitivity(sensitivity: Double) {
        updateSettings { mouseSensitivity = sensitivity.coerceIn(0.05, 20.0) }
    }

    suspend fun setMouseDeadzone(deadzone: Double) {
        updateSettings { mouseDeadzone = deadzone.coerceIn(0.0, 1.0) }
    }

    suspend fun setAudioCodec(codec: String) {
        updateSettings { audioCodec = SettingsDocument.normalizeAudioCodec(codec) }
    }

    suspend fun setAudioFrameDurationMs(frameDurationMs: Int) {
        updateSettings { audioFrameDurationMs = SettingsDocument.normalizeFrameDurationMs(frameDurationMs) }
    }

    suspend fun setMicBitrateKbps(bitrateKbps: Int) {
        updateSettings {
            micBitrateKbps = bitrateKbps.coerceIn(
                SettingsDocument.MIN_MIC_BITRATE_KBPS,
                SettingsDocument.MAX_MIC_BITRATE_KBPS
            )
        }
    }

    suspend fun setAudioBitrateKbps(bitrateKbps: Int) {
        updateSettings {
            audioBitrateKbps = bitrateKbps.coerceIn(
                SettingsDocument.MIN_AUDIO_BITRATE_KBPS,
                SettingsDocument.MAX_AUDIO_BITRATE_KBPS
            )
        }
    }

    suspend fun setOpusComplexity(complexity: Int) {
        updateSettings {
            opusComplexity = complexity.coerceIn(
                SettingsDocument.MIN_OPUS_COMPLEXITY,
                SettingsDocument.MAX_OPUS_COMPLEXITY
            )
        }
    }

    suspend fun setOpusFec(enabled: Boolean) {
        updateSettings { opusFec = enabled }
    }

    suspend fun setJitterTargetMs(targetMs: Int) {
        updateSettings {
            jitterTargetMs = targetMs.coerceIn(
                SettingsDocument.MIN_JITTER_TARGET_MS,
                SettingsDocument.MAX_JITTER_TARGET_MS
            )
        }
    }

    suspend fun setPreferUdpMedia(preferUdp: Boolean) {
        updateSettings { transportPreferUdpMedia = preferUdp }
    }

    suspend fun setMousePollIntervalMs(pollIntervalMs: Int) {
        updateSettings {
            mousePollIntervalMs = pollIntervalMs.coerceIn(
                SettingsDocument.MIN_MOUSE_POLL_INTERVAL_MS,
                SettingsDocument.MAX_MOUSE_POLL_INTERVAL_MS
            )
        }
    }

    suspend fun applyPreset(preset: SettingsPreset) {
        updateSettings { applyPreset(preset) }
    }

    suspend fun onSessionAuthenticated(session: Session) {
        mutex.withLock {
            ensureInitializedLocked()
            detachSessionLoopsLocked()

            activeSession = session
            session.preferUdpMedia = _settings.value.transportPreferUdpMedia
            _isConnected.value = true
            synchronized(stateReportGuard) {
                lastReportedStates.clear()
            }

            startSessionLoopsLocked(session)

            // Send local Settings immediately after AuthOk per sync rule.
            sendControl(session, _settings.value.toControlMessage())

            // Start non-managed helper features (e.g., echo). On-demand screen features start only when visible.
            for ((id, feature) in featureRegistry.features) {
                if (id !in MANAGED_FEATURES && id !in ON_DEMAND_FEATURES) {
                    runCatching { feature.start(session) }
                        .onFailure { logBuffer.e(TAG, "Failed starting feature '$id'", it) }
                }
            }

            reconcileLocked()

            for (screenFeatureId in activeScreenFeatures) {
                val feature = featureRegistry.get(screenFeatureId) ?: continue
                startRequestTimestampsNs[screenFeatureId] = System.nanoTime()
                sendControl(session, ControlMessage.StartFeature(screenFeatureId))
                runCatching { feature.start(session) }
                    .onFailure { logBuffer.e(TAG, "Failed starting on-demand feature '$screenFeatureId'", it) }
            }

            reportCurrentFeatureStates(session)
        }
    }

    suspend fun onSessionMigrated(newSession: Session) {
        mutex.withLock {
            ensureInitializedLocked()
            detachSessionLoopsLocked()

            activeSession = newSession
            newSession.preferUdpMedia = _settings.value.transportPreferUdpMedia
            _isConnected.value = true
            synchronized(stateReportGuard) {
                lastReportedStates.clear()
            }

            startSessionLoopsLocked(newSession)
            sendControl(newSession, _settings.value.toControlMessage())

            val doc = _settings.value
            for ((id, feature) in featureRegistry.features) {
                if (id !in MANAGED_FEATURES && id !in ON_DEMAND_FEATURES) {
                    runCatching { feature.migrateSession(newSession) }
                        .onFailure { logBuffer.e(TAG, "Failed migrating feature '$id'", it) }
                } else if (id in MANAGED_FEATURES && doc.isFeatureEnabled(id) && feature.state.value != FeatureState.Off) {
                    runCatching { feature.migrateSession(newSession) }
                        .onFailure { logBuffer.e(TAG, "Failed migrating managed feature '$id'", it) }
                } else if (id in activeScreenFeatures) {
                    sendControl(newSession, ControlMessage.StartFeature(id))
                    runCatching { feature.migrateSession(newSession) }
                        .onFailure { logBuffer.e(TAG, "Failed migrating on-demand feature '$id'", it) }
                }
            }

            reconcileLocked()
            reportCurrentFeatureStates(newSession)
        }
    }

    suspend fun onSessionDisconnected(preserveMediaProjection: Boolean = false) {
        mutex.withLock {
            detachSessionLoopsLocked()
            activeSession = null
            _isConnected.value = false
            synchronized(stateReportGuard) {
                lastReportedStates.clear()
            }
            _remoteStates.value = defaultRemoteStates()
            if (preserveMediaProjection) {
                for ((id, feature) in featureRegistry.features) {
                    runCatching {
                        if (feature is PhoneAudioFeature) {
                            feature.pauseForReconnect()
                        } else {
                            feature.stop()
                        }
                    }.onFailure { logBuffer.e(TAG, "Failed stopping feature '$id' on disconnect", it) }
                }
            } else {
                runCatching { featureRegistry.stopAll() }
                    .onFailure { logBuffer.e(TAG, "Failed stopping features on disconnect", it) }
            }
        }
    }

    suspend fun onScreenFeatureStarted(featureId: String) {
        if (featureId !in ON_DEMAND_FEATURES) return
        mutex.withLock {
            ensureInitializedLocked()
            activeScreenFeatures.add(featureId)
            val session = activeSession
            if (session == null) {
                logBuffer.i(TAG, "Screen opened for '$featureId' while disconnected (will auto-start on connect)")
                return
            }
            startRequestTimestampsNs[featureId] = System.nanoTime()
            sendControl(session, ControlMessage.StartFeature(featureId))
            val feature = featureRegistry.get(featureId)
            if (feature != null) {
                runCatching { feature.start(session) }
                    .onFailure { logBuffer.e(TAG, "Failed starting screen feature '$featureId'", it) }
            }
        }
    }

    suspend fun onScreenFeatureStopped(featureId: String) {
        if (featureId !in ON_DEMAND_FEATURES) return
        mutex.withLock {
            ensureInitializedLocked()
            activeScreenFeatures.remove(featureId)
            startRequestTimestampsNs.remove(featureId)
            val feature = featureRegistry.get(featureId)
            if (feature != null) {
                runCatching { feature.stop() }
                    .onFailure { logBuffer.e(TAG, "Failed stopping screen feature '$featureId'", it) }
            }
            val session = activeSession
            if (session != null) {
                sendControl(session, ControlMessage.StopFeature(featureId))
            }
        }
    }

    suspend fun retryFeature(featureId: String, trigger: String) {
        mutex.withLock {
            ensureInitializedLocked()
            val session = activeSession ?: return
            if (!_settings.value.isFeatureEnabled(featureId)) {
                logBuffer.i(TAG, "Skipping retry for disabled feature '$featureId' (trigger=$trigger)")
                return
            }
            val feature = featureRegistry.get(featureId) ?: return
            logBuffer.i(TAG, "Retrying feature '$featureId' (trigger=$trigger)")
            feature.start(session)
        }
    }

    suspend fun retryNeedsUserAction(reason: UserActionReason, trigger: String) {
        mutex.withLock {
            ensureInitializedLocked()
            val session = activeSession ?: return
            val doc = _settings.value
            for (featureId in MANAGED_FEATURES) {
                if (!doc.isFeatureEnabled(featureId)) continue
                val feature = featureRegistry.get(featureId) ?: continue
                val current = feature.state.value
                if (current is FeatureState.NeedsUserAction && current.reason == reason) {
                    logBuffer.i(TAG, "Retrying '$featureId' after resolving $reason ($trigger)")
                    feature.start(session)
                }
            }
        }
    }

    private suspend fun ensureInitializedLocked() {
        if (initialized) return
        localDeviceId = deviceIdProvider().ifBlank { "phone-unknown" }
        val loaded = settingsStore.getSharedSettings()
        _settings.value = loaded
        onSettingsMirrored(loaded)
        applyNonLifecycleSettings(loaded)
        initialized = true
        logBuffer.i(
            TAG,
            "Initialized FeatureOrchestrator deviceId=$localDeviceId settings=v${loaded.version} updatedBy=${loaded.updatedBy}"
        )
    }

    private fun startSessionLoopsLocked(session: Session) {
        controlRxJob = scope.launch {
            listenControlLoop(session)
        }
        stateReportJob = scope.launch {
            featureRegistry.states.collect { states ->
                reportChangedFeatureStates(session, states)
            }
        }
    }

    private fun detachSessionLoopsLocked() {
        controlRxJob?.cancel()
        controlRxJob = null
        stateReportJob?.cancel()
        stateReportJob = null
    }

    private suspend fun listenControlLoop(session: Session) {
        try {
            session.incomingFrames(Channels.CONTROL).collect { frame ->
                if (frame.kind != 0) return@collect
                val msg = runCatching { ControlJson.decode(frame.payload) }.getOrNull() ?: return@collect
                when (msg) {
                    is ControlMessage.Settings -> handleRemoteSettings(session, msg)
                    is ControlMessage.FeatureState -> handleRemoteFeatureState(msg)
                    else -> Unit
                }
            }
        } catch (_: CancellationException) {
            // normal
        } catch (t: Throwable) {
            logBuffer.e(TAG, "FeatureOrchestrator control loop error", t)
        }
    }

    private suspend fun handleRemoteSettings(session: Session, msg: ControlMessage.Settings) {
        mutex.withLock {
            if (activeSession !== session) return
            ensureInitializedLocked()
            val remote = SettingsDocument.fromControlMessage(msg)
            val result = SettingsSync.merge(_settings.value, remote)
            when (result.decision) {
                SettingsMergeDecision.ADOPT_REMOTE -> {
                    settingsStore.saveSharedSettings(result.winning)
                    _settings.value = result.winning
                    onSettingsMirrored(result.winning)
                    logBuffer.i(
                        TAG,
                        "Adopted remote Settings v=${result.winning.version} updatedBy=${result.winning.updatedBy}"
                    )
                    reconcileLocked()
                }
                SettingsMergeDecision.KEEP_LOCAL -> {
                    logBuffer.i(
                        TAG,
                        "Kept local Settings v=${_settings.value.version} (by=${_settings.value.updatedBy}) " +
                            "over remote v=${remote.version} (by=${remote.updatedBy})"
                    )
                }
                SettingsMergeDecision.NO_CHANGE -> {
                    logBuffer.d(TAG, "Remote Settings v=${remote.version} matches local content")
                }
            }
        }
    }

    private fun handleRemoteFeatureState(msg: ControlMessage.FeatureState) {
        if (msg.feature !in REPORTED_FEATURES) return
        val parsed = parseWireFeatureState(msg.state, msg.detail)
        _remoteStates.value = _remoteStates.value + (msg.feature to parsed)
        if (msg.feature in ON_DEMAND_FEATURES && parsed == FeatureState.Active) {
            val startedNs = startRequestTimestampsNs.remove(msg.feature)
            if (startedNs != null) {
                val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000.0
                _onDemandStartLatencyMs.value = _onDemandStartLatencyMs.value + (msg.feature to elapsedMs)
                logBuffer.i(
                    TAG,
                    String.format(
                        Locale.US,
                        "On-demand feature '%s' remote active in %.1f ms",
                        msg.feature,
                        elapsedMs
                    )
                )
            }
        }
        logBuffer.d(TAG, "Remote feature state: ${msg.feature}=${formatFeatureStateShort(parsed)}")
    }

    private suspend fun reconcileLocked() {
        val doc = _settings.value
        applyNonLifecycleSettings(doc)

        val session = activeSession
        for (featureId in MANAGED_FEATURES) {
            val feature = featureRegistry.get(featureId) ?: continue
            val enabled = doc.isFeatureEnabled(featureId)
            val current = feature.state.value

            if (enabled && session != null) {
                if (current == FeatureState.Off || current is FeatureState.Error) {
                    logBuffer.i(TAG, "Reconcile '$featureId': desired=true -> start")
                    feature.start(session)
                }
            } else {
                if (current != FeatureState.Off) {
                    logBuffer.i(TAG, "Reconcile '$featureId': desired=false -> stop")
                    feature.stop()
                }
            }
        }
    }

    private suspend fun applyNonLifecycleSettings(doc: SettingsDocument) {
        activeSession?.preferUdpMedia = doc.transportPreferUdpMedia
        val micFeature = featureRegistry.get(MicFeature.ID) as? MicFeature
        if (micFeature != null) {
            val source = MicAudioSource.fromWireName(doc.micSource)
            micFeature.updateSettings(
                source = source,
                gain = doc.micGain,
                audioCodec = doc.audioCodec,
                frameDurationMs = doc.audioFrameDurationMs,
                micBitrateKbps = doc.micBitrateKbps,
                opusComplexity = doc.opusComplexity,
                opusFec = doc.opusFec,
            )
        }
        val pcAudioFeature = featureRegistry.get(PcAudioFeature.ID) as? PcAudioFeature
        pcAudioFeature?.updateAudioSettings(
            frameDurationMs = doc.audioFrameDurationMs,
            jitterTargetMs = doc.jitterTargetMs,
        )
        val phoneAudioFeature = featureRegistry.get(PhoneAudioFeature.ID) as? PhoneAudioFeature
        phoneAudioFeature?.updateAudioSettings(
            audioCodec = doc.audioCodec,
            frameDurationMs = doc.audioFrameDurationMs,
            audioBitrateKbps = doc.audioBitrateKbps,
            opusComplexity = doc.opusComplexity,
            opusFec = doc.opusFec,
        )
        val mouseFeature = featureRegistry.get(MouseFeature.ID) as? MouseFeature
        mouseFeature?.updateSettings(doc.mouseSensitivity, doc.mouseDeadzone, doc.mousePollIntervalMs)
    }

    private suspend fun reportCurrentFeatureStates(session: Session) {
        reportChangedFeatureStates(session, featureRegistry.states.value)
    }

    private suspend fun reportChangedFeatureStates(session: Session, states: Map<String, FeatureState>) {
        val toSend = ArrayList<Pair<String, FeatureState>>()
        synchronized(stateReportGuard) {
            if (activeSession !== session) return
            for (featureId in REPORTED_FEATURES) {
                val state = states[featureId] ?: FeatureState.Off
                if (lastReportedStates[featureId] != state) {
                    lastReportedStates[featureId] = state
                    toSend.add(featureId to state)
                }
            }
        }
        for ((featureId, state) in toSend) {
            val (wireState, detail) = state.toWireState()
            sendControl(session, ControlMessage.FeatureState(featureId, wireState, detail))
        }
    }

    private suspend fun sendControl(session: Session, msg: ControlMessage) {
        val payload = ControlJson.encode(msg)
        val frame = Frame(
            channel = Channels.CONTROL,
            kind = 0,
            flags = 0,
            timestampUs = System.nanoTime() / 1_000L,
            payload = payload
        )
        runCatching { session.sendFrame(frame) }
            .onFailure { logBuffer.w(TAG, "Failed sending ${msg::class.simpleName}: ${it.message}") }
    }

    companion object {
        val MANAGED_FEATURES: List<String> = listOf(
            MicFeature.ID,
            PcAudioFeature.ID,
            PhoneAudioFeature.ID
        )

        val ON_DEMAND_FEATURES: List<String> = listOf(
            MouseFeature.ID,
            KeyboardFeature.ID
        )

        val REPORTED_FEATURES: List<String> = MANAGED_FEATURES + ON_DEMAND_FEATURES

        private fun defaultRemoteStates(): Map<String, FeatureState> =
            REPORTED_FEATURES.associateWith { FeatureState.Off }

        private const val TAG = "FeatureOrchestrator"
    }
}
