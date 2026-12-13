package com.phoneperiph.feature

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import com.phoneperiph.data.LogBuffer
import com.phoneperiph.protocol.Channels
import com.phoneperiph.protocol.Frame
import com.phoneperiph.protocol.MouseEvent
import com.phoneperiph.protocol.ProtocolConstants
import com.phoneperiph.protocol.SettingsDocument
import com.phoneperiph.session.Session
import dagger.hilt.android.qualifiers.ApplicationContext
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
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

data class AirMouseDebugState(
    val rawGx: Float = 0f,
    val rawGy: Float = 0f,
    val rawGz: Float = 0f,
    val mappedX: Double = 0.0,
    val mappedY: Double = 0.0,
    val isMoving: Boolean = false,
    val buttonsMask: Int = 0,
    val sensorName: String = "none",
    val sensorMinDelayUs: Int = 0,
    val gyroHz: Int = 0,
    val txPps: Int = 0,
    val mapping: AxisMapping = AxisMapping(),
    val sensitivity: Double = SettingsDocument.DEFAULT_MOUSE_SENSITIVITY,
    val deadzone: Double = SettingsDocument.DEFAULT_MOUSE_DEADZONE,
    val pollIntervalMs: Int = SettingsDocument.DEFAULT_MOUSE_POLL_INTERVAL_MS
)

/**
 * Phone-side air-mouse feature (channel 4: Phone -> PC).
 * Lifecycle is driven on-demand by [com.phoneperiph.ui.AirMouseScreen] enter/exit.
 */
@Singleton
class MouseFeature @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val logBuffer: LogBuffer
) : Feature {

    override val id: String = ID

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _state = MutableStateFlow<FeatureState>(FeatureState.Off)
    override val state: StateFlow<FeatureState> = _state.asStateFlow()

    private val _debugState = MutableStateFlow(AirMouseDebugState(mapping = loadMapping()))
    val debugState: StateFlow<AirMouseDebugState> = _debugState.asStateFlow()

    private val integrator = AirMouseIntegrator()
    private val coalescer = MousePacketCoalescer()
    private val signalChannel = Channel<Unit>(capacity = Channel.CONFLATED)

    @Volatile private var activeSession: Session? = null
    @Volatile private var moving: Boolean = false
    @Volatile private var buttonsMask: Int = 0
    @Volatile private var lastSentButtonsMask: Int = 0
    @Volatile private var sensitivity: Double = SettingsDocument.DEFAULT_MOUSE_SENSITIVITY
    @Volatile private var deadzone: Double = SettingsDocument.DEFAULT_MOUSE_DEADZONE
    @Volatile private var pollIntervalMs: Int = SettingsDocument.DEFAULT_MOUSE_POLL_INTERVAL_MS
    @Volatile private var mapping: AxisMapping = _debugState.value.mapping
    @Volatile private var lastDebugPublishNs: Long = 0L

    private val gyroSampleCount = AtomicInteger(0)
    private val txPacketCount = AtomicInteger(0)

    private var sensorManager: SensorManager? = null
    private var gyroListener: SensorEventListener? = null
    private var sensorThread: HandlerThread? = null
    private var txLoopJob: Job? = null
    private var statsJob: Job? = null

    fun updateSensitivityAndDeadzone(newSensitivity: Double, newDeadzone: Double) {
        updateSettings(newSensitivity, newDeadzone, pollIntervalMs)
    }

    fun updateSettings(newSensitivity: Double, newDeadzone: Double, newPollIntervalMs: Int) {
        val clampedSens = newSensitivity.coerceIn(0.05, 20.0)
        val clampedDeadzone = newDeadzone.coerceIn(0.0, 1.0)
        val clampedPollMs = newPollIntervalMs.coerceIn(
            SettingsDocument.MIN_MOUSE_POLL_INTERVAL_MS,
            SettingsDocument.MAX_MOUSE_POLL_INTERVAL_MS
        )
        sensitivity = clampedSens
        deadzone = clampedDeadzone
        pollIntervalMs = clampedPollMs
        coalescer.setMinIntervalMs(clampedPollMs)
        _debugState.value = _debugState.value.copy(
            sensitivity = clampedSens,
            deadzone = clampedDeadzone,
            pollIntervalMs = clampedPollMs
        )
    }

    fun updateMapping(newMapping: AxisMapping) {
        mapping = newMapping
        saveMapping(newMapping)
        _debugState.value = _debugState.value.copy(mapping = newMapping)
        logBuffer.i(TAG, "AirMouse mapping updated: ${newMapping.formatCompact()}")
    }

    fun setHoldToMove(pressed: Boolean) {
        if (moving == pressed) return
        moving = pressed
        if (!pressed) {
            integrator.reset()
        }
        _debugState.value = _debugState.value.copy(isMoving = pressed)
    }

    fun setButton(buttonBit: Int, pressed: Boolean) {
        val prev = buttonsMask
        val next = if (pressed) {
            (prev or buttonBit) and BUTTON_MASK_ALL
        } else {
            (prev and buttonBit.inv()) and BUTTON_MASK_ALL
        }
        if (prev == next) return
        buttonsMask = next
        coalescer.setButtonsMask(next)
        _debugState.value = _debugState.value.copy(buttonsMask = next)
        signalChannel.trySend(Unit)
    }

    fun addScrollDelta(wheelDelta: Int) {
        if (wheelDelta == 0) return
        val signed = if (mapping.invertScroll) -wheelDelta else wheelDelta
        coalescer.addWheel(signed)
        signalChannel.trySend(Unit)
    }

    override suspend fun start(session: Session) {
        mutex.withLock {
            if (_state.value == FeatureState.Active && activeSession === session) {
                return
            }
            if (_state.value == FeatureState.Active && activeSession != null) {
                activeSession = session
                logBuffer.i(TAG, "MouseFeature updated session=${session.sessionId}")
                return
            }

            stopInternalLocked(releaseButtonsOnSession = false)
            transition(FeatureState.Starting)
            activeSession = session
            integrator.reset()
            coalescer.reset()
            moving = false
            buttonsMask = 0
            lastSentButtonsMask = 0
            gyroSampleCount.set(0)
            txPacketCount.set(0)

            val registered = startGyroscopeLocked()
            if (!registered) {
                activeSession = null
                transition(FeatureState.Error("No gyroscope sensor available"))
                return
            }

            txLoopJob = scope.launch { runTxLoop() }
            statsJob = scope.launch { runStatsLoop() }
            transition(FeatureState.Active)
            logBuffer.i(TAG, "MouseFeature started (session=${session.sessionId}, mapping=${mapping.formatCompact()})")
        }
    }

    override suspend fun migrateSession(session: Session) {
        mutex.withLock {
            if (_state.value != FeatureState.Active) {
                return
            }
            activeSession = session
            logBuffer.i(TAG, "MouseFeature migrated seamlessly to session=${session.sessionId}")
        }
    }

    override suspend fun stop() {
        mutex.withLock {
            if (_state.value == FeatureState.Off) return
            stopInternalLocked(releaseButtonsOnSession = true)
            transition(FeatureState.Off)
            logBuffer.i(TAG, "MouseFeature stopped")
        }
    }

    private suspend fun stopInternalLocked(releaseButtonsOnSession: Boolean) {
        val session = activeSession
        val hadHeldButtons = buttonsMask != 0

        stopGyroscopeLocked()
        txLoopJob?.cancel()
        txLoopJob = null
        statsJob?.cancel()
        statsJob = null

        if (releaseButtonsOnSession && hadHeldButtons && session != null) {
            val releaseFrame = Frame(
                channel = Channels.MOUSE,
                kind = 0,
                flags = ProtocolConstants.FLAG_RELIABLE,
                timestampUs = System.nanoTime() / 1_000L,
                payload = MouseEvent(0, 0, 0, 0).encode()
            )
            runCatching {
                withTimeoutOrNull(100L) {
                    session.sendFrame(releaseFrame)
                }
            }
        }

        activeSession = null
        moving = false
        buttonsMask = 0
        integrator.reset()
        coalescer.reset()
        _debugState.value = _debugState.value.copy(
            rawGx = 0f,
            rawGy = 0f,
            rawGz = 0f,
            mappedX = 0.0,
            mappedY = 0.0,
            isMoving = false,
            buttonsMask = 0,
            gyroHz = 0,
            txPps = 0
        )
    }

    private fun startGyroscopeLocked(): Boolean {
        val mgr = context.getSystemService(SensorManager::class.java) ?: return false
        val sensor = mgr.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
            ?: mgr.getDefaultSensor(Sensor.TYPE_GYROSCOPE_UNCALIBRATED)
            ?: return false

        val thread = HandlerThread("PhonePeriph-Gyro", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply {
            start()
        }
        val handler = Handler(thread.looper)

        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                if (event.values.size < 3) return
                val gx = event.values[0]
                val gy = event.values[1]
                val gz = event.values[2]
                val currentMapping = mapping
                gyroSampleCount.incrementAndGet()

                val step = integrator.processSample(
                    gx = gx,
                    gy = gy,
                    gz = gz,
                    timestampNs = event.timestamp,
                    moving = moving,
                    sensitivity = sensitivity,
                    deadzone = deadzone,
                    mapping = currentMapping
                )

                if (step.dx != 0 || step.dy != 0) {
                    coalescer.addMotion(step.dx, step.dy)
                    signalChannel.trySend(Unit)
                }

                val nowNs = System.nanoTime()
                if (nowNs - lastDebugPublishNs >= DEBUG_UI_INTERVAL_NS) {
                    lastDebugPublishNs = nowNs
                    _debugState.value = _debugState.value.copy(
                        rawGx = gx,
                        rawGy = gy,
                        rawGz = gz,
                        mappedX = step.mappedRateX,
                        mappedY = step.mappedRateY
                    )
                }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }

        val ratesToTry = listOf(
            SensorManager.SENSOR_DELAY_FASTEST to "SENSOR_DELAY_FASTEST",
            RATE_200_HZ_US to "5000us(200Hz)",
            RATE_100_HZ_US to "10000us(100Hz)"
        )

        var registeredLabel: String? = null
        for ((periodUs, label) in ratesToTry) {
            try {
                val ok = mgr.registerListener(listener, sensor, periodUs, handler)
                if (ok) {
                    registeredLabel = label
                    break
                }
            } catch (se: SecurityException) {
                logBuffer.w(TAG, "Sensor registerListener($label) SecurityException: ${se.message}")
            } catch (t: Throwable) {
                logBuffer.w(TAG, "Sensor registerListener($label) failed: ${t.message}")
            }
        }

        if (registeredLabel == null) {
            thread.quitSafely()
            return false
        }

        sensorManager = mgr
        gyroListener = listener
        sensorThread = thread

        val minDelayUs = sensor.minDelay
        val maxHzStr = if (minDelayUs > 0) String.format(Locale.US, "%.0fHz", 1_000_000.0 / minDelayUs) else "unknown"
        _debugState.value = _debugState.value.copy(
            sensorName = sensor.name ?: "Gyroscope",
            sensorMinDelayUs = minDelayUs
        )
        logBuffer.i(
            TAG,
            "Gyroscope registered rate=$registeredLabel sensor='${sensor.name}' vendor='${sensor.vendor}' " +
                "minDelay=${minDelayUs}us (max~$maxHzStr)"
        )
        return true
    }

    private fun stopGyroscopeLocked() {
        val mgr = sensorManager
        val listener = gyroListener
        if (mgr != null && listener != null) {
            runCatching { mgr.unregisterListener(listener) }
        }
        gyroListener = null
        sensorManager = null
        sensorThread?.quitSafely()
        sensorThread = null
    }

    private suspend fun runTxLoop() {
        try {
            while (scope.isActive) {
                val nowNs = System.nanoTime()
                val waitMs = coalescer.nextWaitMs(nowNs)
                if (waitMs < 0L) {
                    signalChannel.receive()
                    continue
                }
                if (waitMs > 0L) {
                    delay(waitMs)
                }
                val event = coalescer.pollReady(System.nanoTime()) ?: continue
                val session = activeSession ?: continue
                val reliable = event.buttonsMask != lastSentButtonsMask
                lastSentButtonsMask = event.buttonsMask
                val frame = Frame(
                    channel = Channels.MOUSE,
                    kind = 0,
                    flags = if (reliable) ProtocolConstants.FLAG_RELIABLE else 0,
                    timestampUs = System.nanoTime() / 1_000L,
                    payload = event.encode()
                )
                runCatching {
                    session.sendFrame(frame)
                    txPacketCount.incrementAndGet()
                }.onFailure { err ->
                    logBuffer.w(TAG, "Mouse sendFrame failed: ${err.message}")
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
                val hz = gyroSampleCount.getAndSet(0)
                val pps = txPacketCount.getAndSet(0)
                _debugState.value = _debugState.value.copy(gyroHz = hz, txPps = pps)
                if (_state.value == FeatureState.Active) {
                    logBuffer.d(
                        TAG,
                        String.format(
                            Locale.US,
                            "Mouse(tx): gyro=%dHz pps=%d moving=%s buttons=0x%02X sens=%.2f dz=%.3f",
                            hz,
                            pps,
                            moving,
                            buttonsMask,
                            sensitivity,
                            deadzone
                        )
                    )
                }
            }
        } catch (_: CancellationException) {
            // normal stop
        }
    }

    private fun loadMapping(): AxisMapping {
        val xAxis = runCatching {
            GyroAxis.valueOf(prefs.getString(KEY_X_AXIS, GyroAxis.Z.name) ?: GyroAxis.Z.name)
        }.getOrDefault(GyroAxis.Z)
        val yAxis = runCatching {
            GyroAxis.valueOf(prefs.getString(KEY_Y_AXIS, GyroAxis.X.name) ?: GyroAxis.X.name)
        }.getOrDefault(GyroAxis.X)
        return AxisMapping(
            xAxis = xAxis,
            xInvert = prefs.getBoolean(KEY_X_INVERT, true),
            yAxis = yAxis,
            yInvert = prefs.getBoolean(KEY_Y_INVERT, true),
            invertScroll = prefs.getBoolean(KEY_INVERT_SCROLL, false)
        )
    }

    private fun saveMapping(m: AxisMapping) {
        prefs.edit()
            .putString(KEY_X_AXIS, m.xAxis.name)
            .putBoolean(KEY_X_INVERT, m.xInvert)
            .putString(KEY_Y_AXIS, m.yAxis.name)
            .putBoolean(KEY_Y_INVERT, m.yInvert)
            .putBoolean(KEY_INVERT_SCROLL, m.invertScroll)
            .apply()
    }

    private fun transition(next: FeatureState) {
        val prev = _state.value
        _state.value = next
        logBuffer.i(TAG, "Feature '$id' state: $prev -> $next")
    }

    companion object {
        const val ID = "mouse"
        private const val TAG = "MouseFeature"
        private const val PREFS_NAME = "phoneperiph_air_mouse"
        private const val KEY_X_AXIS = "x_axis"
        private const val KEY_X_INVERT = "x_invert"
        private const val KEY_Y_AXIS = "y_axis"
        private const val KEY_Y_INVERT = "y_invert"
        private const val KEY_INVERT_SCROLL = "invert_scroll"
        private const val RATE_200_HZ_US = 5_000
        private const val RATE_100_HZ_US = 10_000
        private const val DEBUG_UI_INTERVAL_NS = 33_000_000L
        private const val BUTTON_MASK_ALL =
            MouseEvent.BUTTON_LEFT or MouseEvent.BUTTON_RIGHT or MouseEvent.BUTTON_MIDDLE
    }
}
