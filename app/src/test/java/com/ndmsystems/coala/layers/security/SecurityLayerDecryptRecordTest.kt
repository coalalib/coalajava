package com.ndmsystems.coala.layers.security

import com.ndmsystems.coala.AckHandlersPool
import com.ndmsystems.coala.CoAPClient
import com.ndmsystems.coala.CoAPMessagePool
import com.ndmsystems.coala.crypto.Aead
import com.ndmsystems.coala.crypto.CurveRepository
import com.ndmsystems.coala.helpers.CoalaHelper
import com.ndmsystems.coala.helpers.EncryptionHelper
import com.ndmsystems.coala.helpers.Hex
import com.ndmsystems.coala.helpers.logging.ILogger
import com.ndmsystems.coala.helpers.logging.LogHelper
import com.ndmsystems.coala.helpers.logging.LogKeys
import com.ndmsystems.coala.layers.security.session.SecuredSession
import com.ndmsystems.coala.layers.security.session.SecuredSessionPool
import com.ndmsystems.coala.message.CoAPMessage
import com.ndmsystems.coala.message.CoAPMessageCode
import com.ndmsystems.coala.message.CoAPMessageType
import com.ndmsystems.coala.utils.Reference
import io.mockk.every
import io.mockk.mockk
import org.spekframework.spek2.Spek
import org.spekframework.spek2.style.specification.describe
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A message that does not decrypt is one event, and one record says so: the layer that answers it
 * with SessionExpired, carrying the cipher's own reason.
 *
 * Aead and EncryptionHelper each used to write an error of their own about the same message, so a
 * stale session - which the SessionExpired answer then mends - left three lines, two of them errors.
 */
object SecurityLayerDecryptRecordTest : Spek({

    describe("a message sealed under other keys than the session's") {
        val message = CoAPMessage(CoAPMessageType.RST, CoAPMessageCode.POST)
        message.setURI("coaps://192.168.1.1:8080/test?param=1&param=value")
        message.setStringPayload("Some data")
        EncryptionHelper.encrypt(
            message,
            Aead(
                Hex.decodeHex("bdd1cf3e4a5d0d1c009be633da60a372".toCharArray()),
                Hex.decodeHex("6e486ac093054578dc5308b966b9ff28".toCharArray()),
                Hex.decodeHex("799212a9".toCharArray()),
                Hex.decodeHex("b3efe5ce".toCharArray())
            )
        )

        val session = mockk<SecuredSession>(relaxed = true)
        every { session.isReady } returns true
        every { session.aead } returns Aead(
            Hex.decodeHex("aaa1cf3e4a5d0d1c009be633da60a372".toCharArray()),
            Hex.decodeHex("aaa86ac093054578dc5308b966b9ff28".toCharArray()),
            Hex.decodeHex("aaa212a9".toCharArray()),
            Hex.decodeHex("aaafe5ce".toCharArray())
        )
        val sessionPool = mockk<SecuredSessionPool>(relaxed = true)
        every { sessionPool.get(any()) } returns session
        every { sessionPool.getByPeerProxySecurityId(any()) } returns null

        val messagePool = mockk<CoAPMessagePool>(relaxed = true)
        every { messagePool.getSourceMessageByToken(any()) } returns null
        val address = mockk<Reference<InetSocketAddress>>()
        every { address.get() } returns InetSocketAddress("8.8.8.8", 80)

        val layer = SecurityLayer(
            messagePool,
            mockk<AckHandlersPool>(relaxed = true),
            mockk<CoAPClient>(relaxed = true),
            sessionPool,
            CurveRepository(CoalaHelper.storage)
        )

        lateinit var records: List<DecryptLogRecorder.Record>
        var shouldContinue = true

        beforeGroup {
            DecryptLogRecorder.startRecording()
            shouldContinue = layer.onReceive(message, address).shouldContinue
            DecryptLogRecorder.stopRecording()
            records = DecryptLogRecorder.records()
        }

        it("stops the message") {
            assertFalse(shouldContinue)
        }

        it("writes no error about it") {
            assertEquals(emptyList(), records.filter { it.level == LogHelper.LogLevel.ERROR }.map { it.message })
        }

        it("writes one record, the warning that answers it") {
            assertEquals(
                listOf("Can't decrypt, sending SessionExpired"),
                records.filter { it.message.contains("decrypt", ignoreCase = true) }.map { it.message }
            )
            assertEquals(LogHelper.LogLevel.WARNING, records.single { it.message.contains("decrypt", ignoreCase = true) }.level)
        }

        it("names the cipher's reason in that record") {
            val reason = records.single { it.message == "Can't decrypt, sending SessionExpired" }.fields[LogKeys.ERROR]
            assertTrue(
                reason?.toString().orEmpty().contains("Couldn't validate GCM authentication tag"),
                "the reason was $reason"
            )
        }
    }
})

/**
 * Collects what coala logs while one group runs. Registered once - LogHelper has no way to remove a
 * logger - and switched on and off around the group, so other tests are not recorded.
 */
private object DecryptLogRecorder : ILogger {

    data class Record(val level: LogHelper.LogLevel, val message: String, val fields: Map<String, Any?>)

    @Volatile
    private var recording = false
    private val recorded = CopyOnWriteArrayList<Record>()

    init {
        LogHelper.addLogger(this)
    }

    fun startRecording() {
        recorded.clear()
        recording = true
    }

    fun stopRecording() {
        recording = false
    }

    fun records(): List<Record> = recorded.toList()

    override fun log(level: LogHelper.LogLevel, message: String, fields: Map<String, Any?>) {
        if (recording) recorded += Record(level, message, fields)
    }

    override fun v(message: String) = log(LogHelper.LogLevel.VERBOSE, message, emptyMap())
    override fun d(message: String) = log(LogHelper.LogLevel.DEBUG, message, emptyMap())
    override fun i(message: String) = log(LogHelper.LogLevel.INFO, message, emptyMap())
    override fun w(message: String) = log(LogHelper.LogLevel.WARNING, message, emptyMap())
    override fun e(message: String) = log(LogHelper.LogLevel.ERROR, message, emptyMap())
}
