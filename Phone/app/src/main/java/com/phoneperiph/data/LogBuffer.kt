package com.phoneperiph.data

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Thread-safe singleton ring buffer holding up to [MAX_LINES] log entries,
 * exposed as a [StateFlow] for UI observation and mirrored to Logcat.
 */
@Singleton
class LogBuffer private constructor(
    private val logcatPrinter: (priority: Int, tag: String, message: String) -> Unit
) {
    @Inject
    constructor() : this(::defaultLogcatPrinter)

    private val lock = Any()
    private val deque = ArrayDeque<String>(MAX_LINES)
    private val _lines = MutableStateFlow<List<String>>(emptyList())
    val lines: StateFlow<List<String>> = _lines.asStateFlow()

    fun d(tag: String, message: String) = append(Log.DEBUG, "D", tag, message)

    fun i(tag: String, message: String) = append(Log.INFO, "I", tag, message)

    fun w(tag: String, message: String) = append(Log.WARN, "W", tag, message)

    fun e(tag: String, message: String, throwable: Throwable? = null) {
        val fullMsg = if (throwable != null) {
            "$message (${throwable::class.java.simpleName}: ${throwable.message})"
        } else {
            message
        }
        append(Log.ERROR, "E", tag, fullMsg)
    }

    fun clear() {
        synchronized(lock) {
            deque.clear()
            _lines.value = emptyList()
        }
    }

    private fun append(priority: Int, levelLabel: String, tag: String, message: String) {
        val timestamp = LocalTime.now().format(TIME_FORMATTER)
        val formatted = "$timestamp $levelLabel/$tag: $message"
        synchronized(lock) {
            if (deque.size >= MAX_LINES) {
                deque.removeFirst()
            }
            deque.addLast(formatted)
            _lines.value = deque.toList()
        }
        logcatPrinter(priority, "PhonePeriph/$tag", message)
    }

    companion object {
        const val MAX_LINES = 2000
        private val TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")

        internal fun createForTest(
            logcatPrinter: (Int, String, String) -> Unit = { _, _, _ -> }
        ): LogBuffer = LogBuffer(logcatPrinter)

        private fun defaultLogcatPrinter(priority: Int, tag: String, message: String) {
            try {
                Log.println(priority, tag, message)
            } catch (_: RuntimeException) {
                // Ignore unmocked android.util.Log in plain JVM unit tests.
            }
        }
    }
}
