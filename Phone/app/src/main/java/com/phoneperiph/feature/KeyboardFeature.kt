package com.phoneperiph.feature

import com.phoneperiph.data.LogBuffer
import com.phoneperiph.protocol.Channels
import com.phoneperiph.protocol.Frame
import com.phoneperiph.protocol.KeyboardEvent
import com.phoneperiph.session.Session
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

data class KeyboardTxStats(
    val sentEvents: Long = 0L,
    val lastSummary: String = "idle"
)

/**
 * Phone-side keyboard feature (channel 5: Phone -> PC).
 * Lifecycle is driven on-demand by [com.phoneperiph.ui.KeyboardScreen] enter/exit.
 */
@Singleton
class KeyboardFeature @Inject constructor(
    private val logBuffer: LogBuffer
) : Feature {

    override val id: String = ID

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()

    private val _state = MutableStateFlow<FeatureState>(FeatureState.Off)
    override val state: StateFlow<FeatureState> = _state.asStateFlow()

    private val _modifiers = MutableStateFlow(ModifierState())
    val modifiers: StateFlow<ModifierState> = _modifiers.asStateFlow()

    private val _txStats = MutableStateFlow(KeyboardTxStats())
    val txStats: StateFlow<KeyboardTxStats> = _txStats.asStateFlow()

    private val eventQueue = Channel<KeyboardEvent>(capacity = EVENT_QUEUE_CAPACITY)
    private val eventsThisSec = AtomicInteger(0)

    @Volatile private var activeSession: Session? = null
    private var senderJob: Job? = null
    private var statsJob: Job? = null

    fun toggleModifier(mod: KeyboardModifier) {
        _modifiers.value = _modifiers.value.toggle(mod)
    }

    fun clearModifiers() {
        _modifiers.value = ModifierState()
    }

    /**
     * Diffs [previous] -> [current] from the live EditText and enqueues text / Backspace events.
     * Returns true if active sticky modifiers were consumed by this change (e.g., Ctrl+C).
     */
    fun onTextDiff(previous: String, current: String): Boolean {
        val diff = TextDiffEngine.diff(previous, current)
        if (diff.backspaces == 0 && diff.insertedText.isEmpty()) return false

        val currentMods = _modifiers.value
        val (events, consumed) = TextDiffEngine.buildEventsForDiff(diff, currentMods)
        if (consumed) {
            _modifiers.value = ModifierState()
        }

        if (activeSession == null || events.isEmpty()) return consumed
        enqueueEvents(events, "diff(bs=${diff.backspaces}, ins=${diff.insertedText.length}, chord=$consumed)")
        return consumed
    }

    fun onSpecialKey(vk: Int) {
        val currentMods = _modifiers.value
        val events = TextDiffEngine.buildEventsForSpecialKey(vk, currentMods)
        if (currentMods.anyActive) {
            _modifiers.value = ModifierState()
        }
        if (activeSession == null) return
        enqueueEvents(events, "vk=0x${vk.toString(16)}")
    }

    fun onBackspace(count: Int = 1) {
        if (count <= 0) return
        val currentMods = _modifiers.value
        if (count == 1 && currentMods.anyActive) {
            onSpecialKey(WindowsVirtualKeys.VK_BACK)
            return
        }
        if (activeSession == null) return
        val events = ArrayList<KeyboardEvent>(count * 2)
        repeat(count) {
            events.add(KeyboardEvent.KeyDown(WindowsVirtualKeys.VK_BACK))
            events.add(KeyboardEvent.KeyUp(WindowsVirtualKeys.VK_BACK))
        }
        enqueueEvents(events, "backspace x$count")
    }

    override suspend fun start(session: Session) {
        mutex.withLock {
            if (_state.value == FeatureState.Active && activeSession === session) {
                return
            }
            if (_state.value == FeatureState.Active && activeSession != null) {
                activeSession = session
                logBuffer.i(TAG, "KeyboardFeature updated session=${session.sessionId}")
                return
            }

            stopInternalLocked()
            transition(FeatureState.Starting)
            activeSession = session
            eventsThisSec.set(0)
            _modifiers.value = ModifierState()
            _txStats.value = KeyboardTxStats()

            senderJob = scope.launch { runSenderLoop() }
            statsJob = scope.launch { runStatsLoop() }
            transition(FeatureState.Active)
            logBuffer.i(TAG, "KeyboardFeature started (session=${session.sessionId})")
        }
    }

    override suspend fun migrateSession(session: Session) {
        mutex.withLock {
            if (_state.value != FeatureState.Active) return
            activeSession = session
            logBuffer.i(TAG, "KeyboardFeature migrated seamlessly to session=${session.sessionId}")
        }
    }

    override suspend fun stop() {
        mutex.withLock {
            if (_state.value == FeatureState.Off) return
            stopInternalLocked()
            transition(FeatureState.Off)
            logBuffer.i(TAG, "KeyboardFeature stopped")
        }
    }

    private fun stopInternalLocked() {
        senderJob?.cancel()
        senderJob = null
        statsJob?.cancel()
        statsJob = null
        activeSession = null
        while (eventQueue.tryReceive().isSuccess) {
            // drain stale events
        }
        _modifiers.value = ModifierState()
        _txStats.value = KeyboardTxStats()
    }

    private fun enqueueEvents(events: List<KeyboardEvent>, summary: String) {
        for (ev in events) {
            val result = eventQueue.trySend(ev)
            if (result.isFailure) {
                logBuffer.w(TAG, "Keyboard outbound queue full; dropped event")
                break
            }
        }
        _txStats.value = _txStats.value.copy(lastSummary = summary)
    }

    private suspend fun runSenderLoop() {
        try {
            for (ev in eventQueue) {
                val session = activeSession ?: continue
                val frame = Frame(
                    channel = Channels.KEYBOARD,
                    kind = 0,
                    flags = 0,
                    timestampUs = System.nanoTime() / 1_000L,
                    payload = ev.encode()
                )
                runCatching {
                    session.sendFrame(frame)
                    eventsThisSec.incrementAndGet()
                    _txStats.value = _txStats.value.copy(sentEvents = _txStats.value.sentEvents + 1L)
                }.onFailure { err ->
                    logBuffer.w(TAG, "Keyboard sendFrame failed: ${err.message}")
                }
            }
        } catch (_: CancellationException) {
            // normal stop
        }
    }

    private suspend fun runStatsLoop() {
        try {
            while (scope.isActive) {
                delay(1_000L)
                val eps = eventsThisSec.getAndSet(0)
                if (eps > 0 && _state.value == FeatureState.Active) {
                    logBuffer.d(TAG, "Keyboard(tx): events=$eps total=${_txStats.value.sentEvents}")
                }
            }
        } catch (_: CancellationException) {
            // normal stop
        }
    }

    private fun transition(next: FeatureState) {
        val prev = _state.value
        _state.value = next
        logBuffer.i(TAG, "Feature '$id' state: $prev -> $next")
    }

    companion object {
        const val ID = "keyboard"
        private const val TAG = "KeyboardFeature"
        private const val EVENT_QUEUE_CAPACITY = 256
    }
}
