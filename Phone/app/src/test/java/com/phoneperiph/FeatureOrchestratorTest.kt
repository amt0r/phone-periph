package com.phoneperiph

import com.phoneperiph.data.AppSettingsEntity
import com.phoneperiph.data.LogBuffer
import com.phoneperiph.data.SettingsStore
import com.phoneperiph.feature.DefaultFeatureRegistry
import com.phoneperiph.feature.Feature
import com.phoneperiph.feature.FeatureOrchestrator
import com.phoneperiph.feature.FeatureState
import com.phoneperiph.feature.KeyboardFeature
import com.phoneperiph.feature.MicFeature
import com.phoneperiph.feature.MouseFeature
import com.phoneperiph.feature.PcAudioFeature
import com.phoneperiph.feature.PhoneAudioFeature
import com.phoneperiph.feature.UserActionReason
import com.phoneperiph.protocol.AuthHelper
import com.phoneperiph.protocol.Channels
import com.phoneperiph.protocol.ControlJson
import com.phoneperiph.protocol.ControlMessage
import com.phoneperiph.protocol.Frame
import com.phoneperiph.protocol.SettingsDocument
import com.phoneperiph.session.ProtocolSession
import com.phoneperiph.session.RttStats
import com.phoneperiph.session.Session
import com.phoneperiph.session.SessionRole
import com.phoneperiph.session.SessionState
import com.phoneperiph.transport.Endpoint
import com.phoneperiph.transport.Transport
import com.phoneperiph.transport.TransportState
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

class FeatureOrchestratorTest {

    private class InMemorySettingsStore(
        initial: SettingsDocument = SettingsDocument.default()
    ) : SettingsStore {
        private val _shared = MutableStateFlow(initial)
        override val settings: Flow<AppSettingsEntity?> = MutableStateFlow(null)
        override val sharedSettings: Flow<SettingsDocument> = _shared.asStateFlow()

        override suspend fun getSettings(): AppSettingsEntity =
            AppSettingsEntity(id = 1, version = 1L, json = "{}")

        override suspend fun saveSettings(version: Long, json: String) = Unit

        override suspend fun getSharedSettings(): SettingsDocument = _shared.value

        override suspend fun saveSharedSettings(doc: SettingsDocument) {
            _shared.value = doc
        }
    }

    private class FakeFeature(
        override val id: String,
        private val onStart: () -> FeatureState = { FeatureState.Active },
    ) : Feature {
        private val _state = MutableStateFlow<FeatureState>(FeatureState.Off)
        override val state: StateFlow<FeatureState> = _state.asStateFlow()
        var startCalls = 0
        var stopCalls = 0
        var migrateCalls = 0

        override suspend fun start(session: Session) {
            startCalls++
            _state.value = FeatureState.Starting
            _state.value = onStart()
        }

        override suspend fun migrateSession(session: Session) {
            migrateCalls++
        }

        override suspend fun stop() {
            stopCalls++
            _state.value = FeatureState.Off
        }

        fun setStateForTest(next: FeatureState) {
            _state.value = next
        }
    }

    private class FakeSession(override val sessionId: String = "s-1") : Session {
        override val state: StateFlow<SessionState> =
            MutableStateFlow<SessionState>(SessionState.Authenticated("pc-1", "PC")).asStateFlow()
        override val rttStats: StateFlow<RttStats> = MutableStateFlow(RttStats()).asStateFlow()

        val sentControlMessages = CopyOnWriteArrayList<ControlMessage>()
        private val controlIn = MutableSharedFlow<Frame>(extraBufferCapacity = 64)

        override suspend fun sendFrame(frame: Frame) {
            if (frame.channel == Channels.CONTROL && frame.kind == 0) {
                sentControlMessages.add(ControlJson.decode(frame.payload))
            }
        }

        override fun incomingFrames(channel: Int): Flow<Frame> =
            if (channel == Channels.CONTROL) controlIn else MutableSharedFlow()

        override suspend fun close(reason: String) = Unit

        suspend fun pushRemoteControl(msg: ControlMessage) {
            controlIn.emit(Frame(Channels.CONTROL, 0, 0, 1L, ControlJson.encode(msg)))
        }
    }

    private class PipeTransport(
        private val inbound: Channel<ByteArray>,
        private val outbound: Channel<ByteArray>,
        override val id: String = "pipe"
    ) : Transport {
        private val _state = MutableStateFlow<TransportState>(
            TransportState.Connected(Endpoint("mem", 0, id))
        )
        override val state: StateFlow<TransportState> = _state.asStateFlow()
        private val closed = AtomicBoolean(false)
        private var chunk: ByteArray? = null
        private var offset = 0

        override suspend fun open(endpoint: Endpoint) = Unit

        override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (closed.get()) return -1
            var c = chunk
            if (c == null || this.offset >= c.size) {
                c = inbound.receiveCatching().getOrNull() ?: return -1
                chunk = c
                this.offset = 0
            }
            val toCopy = minOf(c.size - this.offset, length)
            c.copyInto(buffer, offset, this.offset, this.offset + toCopy)
            this.offset += toCopy
            if (this.offset >= c.size) {
                chunk = null
                this.offset = 0
            }
            return toCopy
        }

        override suspend fun write(data: ByteArray, offset: Int, length: Int) {
            if (closed.get()) throw IOException("Closed")
            outbound.send(data.copyOfRange(offset, offset + length))
        }

        override suspend fun close() {
            if (closed.compareAndSet(false, true)) {
                inbound.close()
                outbound.close()
                _state.value = TransportState.Disconnected
            }
        }
    }

    private fun createOrchestrator(
        initialSettings: SettingsDocument = SettingsDocument.default(),
        micOnStart: () -> FeatureState = { FeatureState.Active },
        phoneAudioOnStart: () -> FeatureState = { FeatureState.Active },
    ): Triple<FeatureOrchestrator, Map<String, FakeFeature>, InMemorySettingsStore> {
        val logBuffer = LogBuffer.createForTest()
        val store = InMemorySettingsStore(initialSettings)
        val mic = FakeFeature(MicFeature.ID, micOnStart)
        val pcAudio = FakeFeature(PcAudioFeature.ID)
        val phoneAudio = FakeFeature(PhoneAudioFeature.ID, phoneAudioOnStart)
        val mouse = FakeFeature(MouseFeature.ID)
        val keyboard = FakeFeature(KeyboardFeature.ID)
        val features = mapOf(
            mic.id to mic,
            pcAudio.id to pcAudio,
            phoneAudio.id to phoneAudio,
            mouse.id to mouse,
            keyboard.id to keyboard,
        )
        val registry = DefaultFeatureRegistry(features, logBuffer)
        val orchestrator = FeatureOrchestrator(
            featureRegistry = registry,
            settingsStore = store,
            deviceIdProvider = { "phone-01" },
            logBuffer = logBuffer,
            eagerInit = false,
        )
        return Triple(orchestrator, features, store)
    }

    @Test
    fun desiredEqualsEnabledAndConnected_startsStopsAndRestartsOnReconnect() = runBlocking {
        val (orchestrator, features, store) = createOrchestrator()
        val mic = features.getValue(MicFeature.ID)
        val pcAudio = features.getValue(PcAudioFeature.ID)

        orchestrator.initialize()

        // Enable mic while disconnected -> desired is false, stays Off, version increments.
        orchestrator.setFeatureEnabled(MicFeature.ID, true)
        assertEquals(1L, orchestrator.settings.value.version)
        assertTrue(orchestrator.settings.value.micEnabled)
        assertEquals(FeatureState.Off, mic.state.value)
        assertEquals(0, mic.startCalls)

        // Connect -> mic desired becomes true -> starts automatically without manual action.
        val s1 = FakeSession("s1")
        orchestrator.onSessionAuthenticated(s1)
        assertEquals(FeatureState.Active, mic.state.value)
        assertEquals(FeatureState.Off, pcAudio.state.value)
        assertEquals(1, mic.startCalls)

        // Verify local Settings sent immediately on AuthOk.
        assertTrue(s1.sentControlMessages.any { it is ControlMessage.Settings && it.version == 1L })

        // Disconnect -> all features stop.
        orchestrator.onSessionDisconnected()
        assertEquals(FeatureState.Off, mic.state.value)
        assertEquals(1, mic.stopCalls)

        // Offline edit while disconnected (enable pcAudio).
        orchestrator.setFeatureEnabled(PcAudioFeature.ID, true)
        assertEquals(2L, store.getSharedSettings().version)
        assertEquals(FeatureState.Off, pcAudio.state.value)

        // Reconnect -> both mic and pcAudio auto-restart!
        val s2 = FakeSession("s2")
        orchestrator.onSessionAuthenticated(s2)
        assertEquals(FeatureState.Active, mic.state.value)
        assertEquals(FeatureState.Active, pcAudio.state.value)
        assertEquals(2, mic.startCalls)
        assertEquals(1, pcAudio.startCalls)
    }

    @Test
    fun remoteSettingsAndFeatureStates_syncAndReportNeedsUserAction() = runBlocking {
        var phoneAction: FeatureState = FeatureState.NeedsUserAction(
            UserActionReason.MEDIA_PROJECTION_CONSENT,
            "MEDIA_PROJECTION_CONSENT"
        )
        val (orchestrator, features, _) = createOrchestrator(
            phoneAudioOnStart = { phoneAction }
        )
        val phoneAudio = features.getValue(PhoneAudioFeature.ID)
        val session = FakeSession("s-sync")

        orchestrator.onSessionAuthenticated(session)

        // Remote sends v3 enabling phoneAudio -> Phone adopts and starts phoneAudio -> NeedsUserAction.
        val remoteDoc = SettingsDocument.default(version = 2, updatedBy = "pc-01")
            .withFeatureEnabled("pc-01", PhoneAudioFeature.ID, true)
        session.pushRemoteControl(remoteDoc.toControlMessage())

        withTimeout(2_000L) {
            orchestrator.settings.first { it.version == 3L && it.phoneAudioEnabled }
        }
        withTimeout(2_000L) {
            orchestrator.localStates.first { it[PhoneAudioFeature.ID] is FeatureState.NeedsUserAction }
        }

        // Wait briefly for stateReportJob to emit FeatureState(needs_user_action)
        withTimeout(2_000L) {
            while (!session.sentControlMessages.any {
                    it is ControlMessage.FeatureState &&
                        it.feature == PhoneAudioFeature.ID &&
                        it.state == "needs_user_action" &&
                        it.detail == "MEDIA_PROJECTION_CONSENT"
                }
            ) {
                delay(10)
            }
        }

        // Remote sends FeatureState for pcAudio -> reflected in remoteStates; cleared on disconnect.
        session.pushRemoteControl(ControlMessage.FeatureState(PcAudioFeature.ID, "running", "streaming"))
        withTimeout(2_000L) {
            orchestrator.remoteStates.first { it[PcAudioFeature.ID] == FeatureState.Active }
        }

        // Resolving consent + retrying transitions phoneAudio to Active
        phoneAction = FeatureState.Active
        orchestrator.retryNeedsUserAction(UserActionReason.MEDIA_PROJECTION_CONSENT, "test")
        assertEquals(FeatureState.Active, phoneAudio.state.value)

        orchestrator.onSessionDisconnected()
        assertEquals(FeatureState.Off, orchestrator.remoteStates.value[PcAudioFeature.ID])
        assertFalse(orchestrator.isConnected.value)
    }

    @Test
    fun twoProtocolSessions_exchangeSettingsOnAuthOkWithoutRace() = runBlocking {
        val secret = AuthHelper.generateSecret()
        val aToB = Channel<ByteArray>(Channel.UNLIMITED)
        val bToA = Channel<ByteArray>(Channel.UNLIMITED)
        val tA = PipeTransport(bToA, aToB, "a")
        val tB = PipeTransport(aToB, bToA, "b")

        val pcSession = ProtocolSession(tA, SessionRole.INITIATOR, "pc-a", "PC", secret)
        val phoneSession = ProtocolSession(tB, SessionRole.RESPONDER, "phone-z", "Phone", secret)

        val authA = async { pcSession.startAndAuthenticate() }
        val authB = async { phoneSession.startAndAuthenticate() }
        assertTrue(authA.await())
        assertTrue(authB.await())

        val (orchPhone, featuresPhone, _) = createOrchestrator(
            initialSettings = SettingsDocument.default(version = 1, updatedBy = "phone-z")
        )
        val (orchPc, _, _) = createOrchestrator(
            initialSettings = SettingsDocument.default(version = 2, updatedBy = "pc-a")
                .withFeatureEnabled("pc-a", MicFeature.ID, true)
        )

        orchPhone.onSessionAuthenticated(phoneSession)
        orchPc.onSessionAuthenticated(pcSession)

        // Phone should adopt PC's v3 settings and start MicFeature automatically!
        withTimeout(2_000L) {
            orchPhone.settings.first { it.version == 3L && it.micEnabled }
        }
        withTimeout(2_000L) {
            orchPhone.localStates.first { it[MicFeature.ID] == FeatureState.Active }
        }
        assertEquals(FeatureState.Active, featuresPhone.getValue(MicFeature.ID).state.value)

        pcSession.close("test_done")
        phoneSession.close("test_done")
    }

    @Test
    fun onDemandScreenFeatures_startAndStopOnLifecycleWithoutAutoStartingOnConnect() = runBlocking {
        val (orchestrator, features, _) = createOrchestrator()
        val mouse = features.getValue(MouseFeature.ID)
        val keyboard = features.getValue(KeyboardFeature.ID)
        val session = FakeSession("s-hid")

        orchestrator.onSessionAuthenticated(session)
        assertEquals(FeatureState.Off, mouse.state.value)
        assertEquals(FeatureState.Off, keyboard.state.value)
        assertEquals(0, mouse.startCalls)
        assertEquals(0, keyboard.startCalls)

        orchestrator.onScreenFeatureStarted(MouseFeature.ID)
        assertEquals(FeatureState.Active, mouse.state.value)
        assertEquals(1, mouse.startCalls)
        assertTrue(session.sentControlMessages.any { it is ControlMessage.StartFeature && it.feature == MouseFeature.ID })

        orchestrator.onScreenFeatureStopped(MouseFeature.ID)
        assertEquals(FeatureState.Off, mouse.state.value)
        assertEquals(1, mouse.stopCalls)
        assertTrue(session.sentControlMessages.any { it is ControlMessage.StopFeature && it.feature == MouseFeature.ID })

        orchestrator.onScreenFeatureStarted(KeyboardFeature.ID)
        assertEquals(FeatureState.Active, keyboard.state.value)
        assertTrue(session.sentControlMessages.any { it is ControlMessage.StartFeature && it.feature == KeyboardFeature.ID })

        orchestrator.onScreenFeatureStopped(KeyboardFeature.ID)
        assertEquals(FeatureState.Off, keyboard.state.value)
        assertTrue(session.sentControlMessages.any { it is ControlMessage.StopFeature && it.feature == KeyboardFeature.ID })
    }
}
