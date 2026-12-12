package com.phoneperiph.feature

import com.phoneperiph.data.LogBuffer
import com.phoneperiph.session.Session
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject
import javax.inject.Singleton

enum class UserActionReason {
    PERMISSION,
    MEDIA_PROJECTION_CONSENT,
    START_FROM_FOREGROUND
}

sealed interface FeatureState {
    data object Off : FeatureState
    data object Starting : FeatureState
    data object Active : FeatureState
    data class NeedsUserAction(
        val reason: UserActionReason,
        val detail: String? = null
    ) : FeatureState
    data class Error(val msg: String) : FeatureState
}

fun FeatureState.toWireState(): Pair<String, String?> = when (this) {
    FeatureState.Off -> "stopped" to null
    FeatureState.Starting -> "starting" to null
    FeatureState.Active -> "running" to null
    is FeatureState.NeedsUserAction -> "needs_user_action" to reason.name
    is FeatureState.Error -> "error" to msg
}

fun parseWireFeatureState(state: String, detail: String?): FeatureState {
    return when (state.lowercase()) {
        "stopped", "off" -> FeatureState.Off
        "starting" -> FeatureState.Starting
        "running", "active" -> FeatureState.Active
        "needs_user_action" -> {
            val reason = when (detail?.uppercase()) {
                "PERMISSION", "RECORD_AUDIO_PERMISSION" -> UserActionReason.PERMISSION
                "START_FROM_FOREGROUND" -> UserActionReason.START_FROM_FOREGROUND
                else -> UserActionReason.MEDIA_PROJECTION_CONSENT
            }
            FeatureState.NeedsUserAction(reason, detail)
        }
        "error" -> FeatureState.Error(detail ?: "unknown_error")
        else -> FeatureState.Error("unknown_state:$state")
    }
}

fun formatFeatureStateShort(state: FeatureState): String = when (state) {
    FeatureState.Off -> "Off"
    FeatureState.Starting -> "Starting"
    FeatureState.Active -> "Active"
    is FeatureState.NeedsUserAction -> "NeedsUserAction(${state.reason.name})"
    is FeatureState.Error -> "Error(${state.msg})"
}

interface Feature {
    val id: String
    val state: StateFlow<FeatureState>

    suspend fun start(session: Session)
    suspend fun migrateSession(session: Session) {
        start(session)
    }
    suspend fun stop()
}

interface FeatureRegistry {
    val features: Map<String, Feature>
    val states: StateFlow<Map<String, FeatureState>>

    fun get(id: String): Feature?
    suspend fun startAll(session: Session)
    suspend fun stopAll()
}

@Singleton
class DefaultFeatureRegistry @Inject constructor(
    override val features: Map<String, @JvmSuppressWildcards Feature>,
    private val logBuffer: LogBuffer
) : FeatureRegistry {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override val states: StateFlow<Map<String, FeatureState>> = if (features.isEmpty()) {
        MutableStateFlow<Map<String, FeatureState>>(emptyMap()).asStateFlow()
    } else {
        val entries = features.entries.toList()
        combine(entries.map { it.value.state }) { currentStates ->
            entries.indices.associate { idx -> entries[idx].key to currentStates[idx] }
        }.stateIn(
            scope = scope,
            started = SharingStarted.Eagerly,
            initialValue = features.mapValues { it.value.state.value }
        )
    }

    init {
        logBuffer.i(TAG, "Registered ${features.size} feature(s) via Hilt multibinding: ${features.keys.sorted()}")
    }

    override fun get(id: String): Feature? = features[id]

    override suspend fun startAll(session: Session) {
        features.values.forEach { feature ->
            logBuffer.i(TAG, "Starting feature '${feature.id}' (session=${session.sessionId})")
            feature.start(session)
        }
    }

    override suspend fun stopAll() {
        features.values.forEach { feature ->
            logBuffer.i(TAG, "Stopping feature '${feature.id}'")
            feature.stop()
        }
    }

    companion object {
        private const val TAG = "FeatureRegistry"
    }
}

/**
 * Dummy 'echo' feature proving Hilt multibinding works without networking or audio capture.
 */
@Singleton
class EchoFeature @Inject constructor(
    private val logBuffer: LogBuffer
) : Feature {
    override val id: String = ID

    private val _state = MutableStateFlow<FeatureState>(FeatureState.Off)
    override val state: StateFlow<FeatureState> = _state.asStateFlow()

    override suspend fun start(session: Session) {
        if (_state.value == FeatureState.Active) return
        transition(FeatureState.Starting)
        logBuffer.i(TAG, "EchoFeature started with session=${session.sessionId}")
        transition(FeatureState.Active)
    }

    override suspend fun stop() {
        if (_state.value == FeatureState.Off) return
        logBuffer.i(TAG, "EchoFeature stopping")
        transition(FeatureState.Off)
    }

    private fun transition(next: FeatureState) {
        val prev = _state.value
        _state.value = next
        logBuffer.i(TAG, "Feature '$id' state: $prev -> $next")
    }

    companion object {
        const val ID = "echo"
        private const val TAG = "EchoFeature"
    }
}
