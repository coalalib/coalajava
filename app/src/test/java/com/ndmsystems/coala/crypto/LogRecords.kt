package com.ndmsystems.coala.crypto

import com.ndmsystems.coala.helpers.logging.LogHelper
import com.ndmsystems.coala.helpers.logging.LogHelper.LogLevel
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic

/** One record [block] handed to [LogHelper]: its level, message and fields. */
internal data class LogRecord(val level: LogLevel, val message: String, val fields: Map<String, Any?>)

/**
 * Every record [block] handed to [LogHelper], at any level, with the real sinks out of the way.
 *
 * Mocked rather than captured through a registered sink: a sink cannot be unregistered, and a
 * mocked LogHelper never reaches the level gate, so nothing here depends on - or disturbs - the
 * process-wide level that every other test in this JVM shares.
 */
internal fun logRecordsAtEveryLevelOf(block: () -> Unit): List<LogRecord> {
    val records = mutableListOf<LogRecord>()
    mockkStatic(LogHelper::class)
    try {
        every { LogHelper.v(any<String>()) } answers { records += LogRecord(LogLevel.VERBOSE, firstArg(), emptyMap()) }
        every { LogHelper.d(any<String>()) } answers { records += LogRecord(LogLevel.DEBUG, firstArg(), emptyMap()) }
        every { LogHelper.i(any<String>()) } answers { records += LogRecord(LogLevel.INFO, firstArg(), emptyMap()) }
        every { LogHelper.w(any<String>()) } answers { records += LogRecord(LogLevel.WARNING, firstArg(), emptyMap()) }
        every { LogHelper.e(any<String>()) } answers { records += LogRecord(LogLevel.ERROR, firstArg(), emptyMap()) }
        every { LogHelper.v(any<String>(), any<Map<String, Any?>>()) } answers { records += LogRecord(LogLevel.VERBOSE, firstArg(), secondArg()) }
        every { LogHelper.d(any<String>(), any<Map<String, Any?>>()) } answers { records += LogRecord(LogLevel.DEBUG, firstArg(), secondArg()) }
        every { LogHelper.i(any<String>(), any<Map<String, Any?>>()) } answers { records += LogRecord(LogLevel.INFO, firstArg(), secondArg()) }
        every { LogHelper.w(any<String>(), any<Map<String, Any?>>()) } answers { records += LogRecord(LogLevel.WARNING, firstArg(), secondArg()) }
        every { LogHelper.e(any<String>(), any<Map<String, Any?>>()) } answers { records += LogRecord(LogLevel.ERROR, firstArg(), secondArg()) }
        block()
    } finally {
        unmockkStatic(LogHelper::class)
    }
    return records
}

/** The `(message, fields)` pairs [block] logged at verbose and at error - the levels the crypto classes log at. */
internal fun logRecordsOf(block: () -> Unit): List<Pair<String, Map<String, Any?>>> =
    logRecordsAtEveryLevelOf(block)
        .filter { it.level == LogLevel.VERBOSE || it.level == LogLevel.ERROR }
        .map { it.message to it.fields }
