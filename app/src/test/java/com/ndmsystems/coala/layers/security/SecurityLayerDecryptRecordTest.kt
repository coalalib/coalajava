package com.ndmsystems.coala.layers.security

import com.ndmsystems.coala.AckHandlersPool
import com.ndmsystems.coala.CoAPClient
import com.ndmsystems.coala.CoAPMessagePool
import com.ndmsystems.coala.crypto.Aead
import com.ndmsystems.coala.crypto.CurveRepository
import com.ndmsystems.coala.crypto.LogRecord
import com.ndmsystems.coala.crypto.logRecordsAtEveryLevelOf
import com.ndmsystems.coala.helpers.CoalaHelper
import com.ndmsystems.coala.helpers.EncryptionHelper
import com.ndmsystems.coala.helpers.Hex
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

        lateinit var records: List<LogRecord>
        var shouldContinue = true

        beforeGroup {
            records = logRecordsAtEveryLevelOf { shouldContinue = layer.onReceive(message, address).shouldContinue }
        }

        it("stops the message") {
            assertFalse(shouldContinue)
        }

        it("writes one record about it, the warning that answers it, with the cipher's reason, and no error") {
            val record = records.single { it.message.contains("decrypt", ignoreCase = true) }

            assertEquals(LogRecord(LogHelper.LogLevel.WARNING, "Can't decrypt, sending SessionExpired", record.fields), record)
            val reason = record.fields[LogKeys.ERROR]?.toString().orEmpty()
            assertTrue(reason.contains("Couldn't validate GCM authentication tag"), "the reason was $reason")
            assertTrue(records.none { it.level == LogHelper.LogLevel.ERROR }, "an error record about a stale session: $records")
        }
    }
})
