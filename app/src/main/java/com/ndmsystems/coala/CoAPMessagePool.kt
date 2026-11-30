package com.ndmsystems.coala

import com.googlecode.concurrentlinkedhashmap.ConcurrentLinkedHashMap
import com.ndmsystems.coala.CoAPHandler.AckError
import com.ndmsystems.coala.exceptions.BaseCoalaThrowable
import com.ndmsystems.coala.helpers.MonotonicClock
import com.ndmsystems.coala.helpers.logging.LogHelper
import com.ndmsystems.coala.helpers.logging.LogKeys
import com.ndmsystems.coala.message.CoAPMessage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import net.jodah.expiringmap.ExpirationPolicy
import net.jodah.expiringmap.ExpiringMap

class CoAPMessagePool(
    private val ackHandlersPool: AckHandlersPool,
    private val params: Params,
    /** Seam for tests: every deadline below is measured against this rather than the system clock. */
    private val clock: MonotonicClock = MonotonicClock.SYSTEM,
    /** Seam for tests: lets a test flush the error callbacks instead of waiting for them. */
    errorDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** How long per-message delivery statistics are kept; a parameter so tests can reach expiry. */
    deliveryInfoTtlMillis: Long = 20L * 60 * 1000,
) {
    // One long-lived scope instead of allocating a new CoroutineScope on every
    // clear()/raiseAckError() — raiseAckError fires per timed-out message, a hot path.
    // SupervisorJob so one failing handler callback doesn't tear down the others.
    private val errorScope = CoroutineScope(SupervisorJob() + errorDispatcher)
    private val pool: ConcurrentLinkedHashMap<Int, QueueElement>
    private val messageIdForToken = ConcurrentHashMap<String, Int>()
    private val messageDeliveryInfo = ExpiringMap.builder()
        .expirationPolicy(ExpirationPolicy.CREATED)
        .expiration(deliveryInfoTtlMillis, TimeUnit.MILLISECONDS)
        .build<String, MessageDeliveryInfo>()

    init {
        pool = ConcurrentLinkedHashMap.Builder<Int, QueueElement>().maximumWeightedCapacity(1000)
            .build()
        LogHelper.d(
            "CoAPMessagePool params",
            mapOf(
                "resend_period" to params.resendPeriod,
                "resend_long_period" to params.resendLongPeriod,
                "expiration_period" to params.expirationPeriod,
                "garbage_period" to params.garbagePeriod,
                "max_pick_attempts" to params.maxPickAttempts
            )
        )
    }

    companion object {
        /**
         * How much longer a message waiting for a long answer is given, on both deadlines.
         *
         * Applied to the garbage period since 2022 and to the expiration period since the two were
         * found to disagree. With the production values that means a garbage window of ~125 s
         * against an expiry of ~300 s, so garbage - measured from the last send, which is what the
         * period is about - is the deadline that actually ends the message, and the resend period of
         * ~30 s fits four retries inside it.
         */
        internal const val LONG_ANSWER_MULTIPLIER = 5

        data class Params(
            val resendPeriod: Int = 2002, // period to waitForConnection before resend a command
            val resendLongPeriod: Int = 30002, // period to waitForConnection before resend a command, for message with long answer
            val expirationPeriod: Int = 60002, // period to waitForConnection before deleting unsent command (e.g. too many commands in pool)
            val garbagePeriod: Int = 25002, // period to waitForConnection before deleting sent command (before Ack or Error received)
            val maxPickAttempts: Int = 6,
        )
    }

    private inner class QueueElement(var message: CoAPMessage) {
        var sendAttempts = 0
        var sendTime: Long? = null
        var createTime: Long? = null
        var sent = false
        var isNeededSend = true

        init {
            createTime = clock.nowMillis()
        }
    }

    /**
     * How long this message may sit in the pool, measured from when it was created.
     *
     * Three cases, and the multipliers are the point of the method:
     *
     * - an ARQ original is not sent itself, it only waits for its blocks, so it gets ten times the
     *   usual life;
     * - a message waiting for a long answer gets [LONG_ANSWER_MULTIPLIER] times the usual life, so
     *   that this deadline stops being the one that ends it. The garbage deadline below, measured
     *   from the last send, is meant to be the binding one for these - it is the one that was
     *   widened when the long resend period was introduced. Expiry was not widened with it, and
     *   because it is both tighter and checked first, the wider garbage window was unreachable and
     *   a long-answer message got a single resend before being dropped at the plain expiry.
     * - everything else gets the plain period.
     */
    private fun expirationLimitFor(element: QueueElement): Int = when {
        !element.isNeededSend -> 10 * params.expirationPeriod
        element.message.isRequestWithLongTimeNoAnswer -> LONG_ANSWER_MULTIPLIER * params.expirationPeriod
        else -> params.expirationPeriod
    }

    fun requeue(id: Int) {
        val element = pool[id] ?: return
        element.sendAttempts = 0
        element.sent = false
        element.isNeededSend = true
        pool[id] = element
    }

    operator fun next(): CoAPMessage? {
        // Check if not empty
        if (pool.size == 0) {
            return null
        }
        val iterator: Iterator<QueueElement> = pool.values.iterator()
        while (iterator.hasNext()) {
            val next: QueueElement = try {
                iterator.next()
            } catch (e: ConcurrentModificationException) {
                LogHelper.e("ConcurrentModificationException walking the pool", mapOf(LogKeys.ERROR to e.message))
                continue
            }
            val now = clock.nowMillis()

            // check if this message is too old to send
            if (next.createTime != null && now - next.createTime!! >= expirationLimitFor(next)) {
                LogHelper.v(
                    "Remove message from pool because expired",
                    mapOf(LogKeys.COAP_MESSAGE_ID to next.message.id)
                )
                remove(next.message)
                raiseAckError(next.message, "message expired")
                continue
            }

            // check if this message should be already removed from the pool, before ACK
            if (next.isNeededSend && next.sendTime != null
                && now - next.sendTime!! >= if (next.message.isRequestWithLongTimeNoAnswer) params.garbagePeriod * LONG_ANSWER_MULTIPLIER
                else params.garbagePeriod
            ) {
                LogHelper.v(
                    "Remove message from pool because garbage",
                    mapOf(LogKeys.COAP_MESSAGE_ID to next.message.id)
                )
                remove(next.message)
                raiseAckError(next.message, "message deleted by garbage")
                continue
            }
            if (next.isNeededSend) {
                if (!next.sent) {
                    if (next.sendAttempts >= params.maxPickAttempts) {
                        LogHelper.v(
                            "Remove message from pool because too many attempts",
                            mapOf(
                                LogKeys.COAP_MESSAGE_ID to next.message.id,
                                LogKeys.ATTEMPT to next.sendAttempts,
                                LogKeys.MAX_ATTEMPTS to params.maxPickAttempts
                            )
                        )
                        remove(next.message)
                        raiseAckError(next.message, "Request Canceled, too many attempts ")
                        continue
                    }

                    val hexToken = next.message.hexToken

                    var currentMessageDeliveryInfo = messageDeliveryInfo[hexToken]
                    if (currentMessageDeliveryInfo == null) {
                        currentMessageDeliveryInfo = MessageDeliveryInfo(0, 0, 0, next.message.address)
                    }
                    if (next.message.proxy != null) {
                        currentMessageDeliveryInfo.viaProxyAttempts += 1
                    } else {
                        currentMessageDeliveryInfo.directAttempts += 1
                    }
                    if (next.sendAttempts > 0) {
                        currentMessageDeliveryInfo.retransmitCount += 1
                    }
                    messageDeliveryInfo[hexToken] = currentMessageDeliveryInfo

                    next.sent = true
                    next.sendTime = clock.nowMillis()
                    next.sendAttempts++
                    return CoAPMessage(next.message)
                } else {
                    // check if need to resend this message
                    if (
                        next.sendTime != null
                        && (now - next.sendTime!!
                                >= if (next.message.isRequestWithLongTimeNoAnswer) params.resendLongPeriod else params.resendPeriod)
                    ) {
                        next.message.resendHandler.onResend()
                        markAsUnsent(next.message.id) // Do we need a separate function for this?! O_o
                    }
                }
            }
        }
        return null
    }

    fun add(message: CoAPMessage) {
        val token = message.hexToken
        LogHelper.v(
            "Add message to pool",
            mapOf(LogKeys.COAP_MESSAGE_ID to message.id, LogKeys.COAP_TOKEN to token)
        )
        pool[message.id] = QueueElement(message)
        messageIdForToken.putIfAbsent(token, message.id)
    }

    operator fun get(id: Int?): CoAPMessage? {
        val elem = pool[id] ?: return null
        return elem.message
    }

    fun getSourceMessageByToken(token: String): CoAPMessage? {
        val id = messageIdForToken[token]
        LogHelper.v("getSourceMessageByToken", mapOf(LogKeys.COAP_TOKEN to token, LogKeys.COAP_MESSAGE_ID to id))
        return id?.let { get(it) }
    }

    fun remove(message: CoAPMessage?) {
        LogHelper.v(
            "Remove message from pool",
            mapOf(
                LogKeys.COAP_MESSAGE_ID to message!!.id,
                "retransmit_counter" to messageDeliveryInfo[message.hexToken]?.toString()
            )
        )
        pool.remove(message.id)
        val idForToken = messageIdForToken[message.hexToken]
        if (idForToken != null && idForToken == message.id) {
            messageIdForToken.remove(message.hexToken)
        }
    }

    /**
     * Takes every message out of the pool and fails it with [exception]: what a stop does.
     *
     * The messages leave the pool here, at once; only their handlers are called from [errorScope].
     * That job used to empty the pool as well, after the handlers. A restart stops and starts coala
     * back to back, so a request sent in between was emptied with the rest: never sent, never
     * answered, and never expired either, since only a pooled message expires.
     *
     * The keys are walked, not copied with toList(): for a single entry that reads the size and then
     * calls next() without asking hasNext(), so an answer taking the one message out in between threw
     * NoSuchElementException out of the stop - which runs on the main thread, from the app going to
     * the background (KMA-1427). The pool's iterator does not mind entries leaving under it.
     */
    fun clear(exception: BaseCoalaThrowable) {
        val cleared = pool.keys.mapNotNull { pool.remove(it) }
        // Every token whose message is gone, as clearing the whole map did. A message added meanwhile
        // is pooled before its token is mapped, so it keeps its mapping.
        messageIdForToken.values.removeAll { !pool.containsKey(it) }
        LogHelper.d("Clear message pool", mapOf("pool_size" to cleared.size))
        errorScope.launch {
            cleared.forEach { it.message.responseHandler?.onError(exception) }
        }
    }

    private fun markAsUnsent(id: Int) {
        val elem = pool[id]
        if (elem != null) {
            elem.sent = false
            pool[id] = elem
        }
    }

    /**
     * Triggers message's handler with Error
     */
    private fun raiseAckError(message: CoAPMessage?, error: String) {
        LogHelper.v("raiseAckError", mapOf(LogKeys.COAP_MESSAGE_ID to message?.id, LogKeys.ERROR to error))

        message?.let {
            errorScope.launch {
                ackHandlersPool.raiseAckError(message, error)
                message.responseHandler?.onError(
                    AckError("raiseAckError").setMessageDeliveryInfo(
                        getMessageDeliveryInfo(message.hexToken)
                    )
                )
            }
        }
    }


    fun setNoNeededSending(message: CoAPMessage) {
        val token = message.hexToken
        val id = messageIdForToken[token]
        if (id != null) {
            val element = pool[id]
            if (element != null) {
                element.isNeededSend = false
                pool[id] = element
            } else {
                LogHelper.v(
                    "Try to setNoNeededSending, message not contains in pool",
                    mapOf(LogKeys.COAP_MESSAGE_ID to message.id)
                )
            }
        } else {
            LogHelper.v(
                "Try to setNoNeededSending, id not contains in pool",
                mapOf(LogKeys.COAP_MESSAGE_ID to message.id)
            )
        }
    }

    fun getMessageDeliveryInfo(messageToken: String): MessageDeliveryInfo? {
        return messageDeliveryInfo[messageToken]
    }

    fun size(): Int {
        return pool.size
    }
}