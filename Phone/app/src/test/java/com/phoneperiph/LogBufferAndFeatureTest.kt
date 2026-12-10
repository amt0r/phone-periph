package com.phoneperiph

import com.phoneperiph.data.LogBuffer
import com.phoneperiph.feature.DefaultFeatureRegistry
import com.phoneperiph.feature.EchoFeature
import com.phoneperiph.feature.FeatureState
import com.phoneperiph.session.LocalStubSession
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LogBufferAndFeatureTest {

    @Test
    fun logBuffer_capsAt2000LinesAndMaintainsOrder() {
        val logBuffer = LogBuffer.createForTest()
        for (i in 1..2050) {
            logBuffer.i("Test", "msg-$i")
        }

        val lines = logBuffer.lines.value
        assertEquals(LogBuffer.MAX_LINES, lines.size)
        assertTrue(lines.first().endsWith("msg-51"))
        assertTrue(lines.last().endsWith("msg-2050"))
    }

    @Test
    fun echoFeatureAndRegistry_transitionStatesAndLog() = runBlocking {
        val logBuffer = LogBuffer.createForTest()
        val echo = EchoFeature(logBuffer)
        val registry = DefaultFeatureRegistry(
            features = mapOf(echo.id to echo),
            logBuffer = logBuffer
        )

        assertEquals(FeatureState.Off, registry.get("echo")?.state?.value)

        registry.startAll(LocalStubSession(logBuffer))
        assertEquals(FeatureState.Active, registry.get("echo")?.state?.value)

        registry.stopAll()
        assertEquals(FeatureState.Off, registry.get("echo")?.state?.value)
        assertTrue(logBuffer.lines.value.any { it.contains("EchoFeature started") })
    }
}
