package com.ndmsystems.coala.layers.security

import com.ndmsystems.coala.AckHandlersPool
import com.ndmsystems.coala.CoAPClient
import com.ndmsystems.coala.CoAPHandler
import com.ndmsystems.coala.CoAPHandler.AckError
import com.ndmsystems.coala.CoAPMessagePool
import com.ndmsystems.coala.LayersStack
import com.ndmsystems.coala.crypto.CurveRepository
import com.ndmsystems.coala.exceptions.CoalaStoppedException
import com.ndmsystems.coala.exceptions.PeerPublicKeyMismatchException
import com.ndmsystems.coala.helpers.EncryptionHelper
import com.ndmsystems.coala.helpers.Hex
import com.ndmsystems.coala.helpers.RandomGenerator
import com.ndmsystems.coala.helpers.logging.LogHelper
import com.ndmsystems.coala.helpers.logging.LogKeys
import com.ndmsystems.coala.layers.LogLayer
import com.ndmsystems.coala.layers.ReceiveLayer
import com.ndmsystems.coala.layers.SendLayer
import com.ndmsystems.coala.layers.security.session.SecuredSession
import com.ndmsystems.coala.layers.security.session.SecuredSessionPool
import com.ndmsystems.coala.message.CoAPMessage
import com.ndmsystems.coala.message.CoAPMessageCode
import com.ndmsystems.coala.message.CoAPMessageOption
import com.ndmsystems.coala.message.CoAPMessageOptionCode
import com.ndmsystems.coala.message.CoAPMessagePayload
import com.ndmsystems.coala.message.CoAPMessageType
import com.ndmsystems.coala.utils.Reference
import java.net.InetSocketAddress
import java.util.Arrays
import java.util.Collections
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class SecurityLayer(private val messagePool: CoAPMessagePool,
                    private val ackHandlersPool: AckHandlersPool,
                    private val client: CoAPClient,
                    private val sessionPool: SecuredSessionPool,
                    private val curveRepository: CurveRepository,
                    /** Seam for tests: lets a test flush the handshake-failure callbacks. */
                    pendingErrorDispatcher: CoroutineDispatcher = Dispatchers.IO) : ReceiveLayer, SendLayer {
    private val pendingMessages = Collections.synchronizedSet(HashSet<CoAPMessage>())

    // One long-lived scope instead of a new CoroutineScope per pending message
    // when a session fails (handshake errors can fan out to many queued messages)
    private val pendingErrorScope = CoroutineScope(SupervisorJob() + pendingErrorDispatcher)
    override fun onReceive(message: CoAPMessage, senderAddressReference: Reference<InetSocketAddress>): LayersStack.LayerResult {
        val senderAddress = senderAddressReference.get()
        val mainMessage = messagePool.getSourceMessageByToken(message.hexToken)
        val option = message.getOption(CoAPMessageOptionCode.OptionHandshakeType)
        if (option != null) {
            LogHelper.d("OptionHandshakeType", mapOf("handshake_type" to option.value.toString()))
            processHandshake(HandshakeType.fromInt(option.value as Int), message, senderAddress)
            return LayersStack.LayerResult(false)
        }
        val sessionNotFound = message.getOption(CoAPMessageOptionCode.OptionSessionNotFound)
        val sessionExpired = message.getOption(CoAPMessageOptionCode.OptionSessionExpired)
        if (sessionNotFound != null
                || sessionExpired != null) {
            LogHelper.i(
                "Session not found or expired for address, try to restart",
                mapOf(LogKeys.ADDRESS to senderAddress.toString())
            )
            mainMessage?.let {
                removeSessionForAddressIfNotInProgress(it)
            }
            messagePool.requeue(message.id)
            return LayersStack.LayerResult(false)
        }
        if (message.getURIScheme() == CoAPMessage.Scheme.SECURE) {
            val sessionByAddress = getSessionForAddress(mainMessage ?: message)
            val sessionByPeerProxySecurityId = getSessionByPeerProxySecurityId(message)
            val session = sessionByPeerProxySecurityId ?: sessionByAddress
            if (session == null || !session.isReady) {
                LogHelper.i(
                    "Decrypt message error, session is null or not ready",
                    mapOf(LogKeys.COAP_TOKEN to message.hexToken, LogKeys.ADDRESS to senderAddress.toString())
                )
                mainMessage?.let { addMessageToPending(it) }
                sendSessionError(message, senderAddress, CoAPMessageOptionCode.OptionSessionNotFound)
                return LayersStack.LayerResult(false)
            }
            var decryptFailure: Map<String, Any?> = emptyMap()
            val decryptResult = EncryptionHelper.decrypt(message, session.aead!!) { decryptFailure = it }
            if (decryptResult) {
                message.peerPublicKey = session.peerPublicKey
            } else {
                removeSessionForAddressIfNotInProgress(mainMessage ?: message)
                // The one record of a message that does not decrypt: the cipher's reason comes with it,
                // nothing below writes one of its own.
                LogHelper.w(
                    "Can't decrypt, sending SessionExpired",
                    mapOf(
                        "coap_message" to LogLayer.getStringToPrintReceivedMessage(message, senderAddressReference),
                        "coap_main_message" to mainMessage?.let {
                            LogLayer.getStringToPrintReceivedMessage(it, senderAddressReference)
                        }
                    ) + decryptFailure
                )
                mainMessage?.let { addMessageToPending(it) }
                sendSessionError(message, senderAddress, CoAPMessageOptionCode.OptionSessionExpired)
                return LayersStack.LayerResult(false)
            }
        }
        return LayersStack.LayerResult(true)
    }

    override fun onSend(message: CoAPMessage, receiverAddressReference: Reference<InetSocketAddress>): LayersStack.LayerResult {
        val receiverAddress = receiverAddressReference.get()
        if (message.getURIScheme() == CoAPMessage.Scheme.SECURE) {
            var session = getSessionForAddress(message)
            if (session == null) {
                session = SecuredSession(false, curveRepository)
                if (message.proxy != null) {
                    generateProxySessionSecurityIdAndAddToMessageAndSession(session, message)
                }
                setSessionForAddress(session, message)
                sendClientHello(message.proxy, session.peerProxySecurityId, message.address, session.publicKey, object : CoAPHandler {
                    override fun onMessage(clientHelloResponseMessage: CoAPMessage, error: String?) {
                        if (error == null) {
                            val publicKey = clientHelloResponseMessage.payload!!.content
                            if (message.peerPublicKey == null
                                    || Arrays.equals(message.peerPublicKey, publicKey)) {
                                LogHelper.d(
                                    "Session started",
                                    mapOf(
                                        LogKeys.ADDRESS to message.address.toString(),
                                        "public_key" to Hex.encodeHexString(publicKey),
                                        LogKeys.COAP_MESSAGE_ID to clientHelloResponseMessage.id,
                                        LogKeys.COAP_TOKEN to clientHelloResponseMessage.hexToken
                                    )
                                )
                                val securedSession = getSessionForAddress(message)
                                if (securedSession != null) {
                                    securedSession.start(publicKey)
                                    setSessionForAddress(securedSession, message)
                                    sendPendingMessage(message.address)
                                } else {
                                    LogHelper.i("Client hello failed without an error, and the session is gone")
                                    removeSessionForAddress(message)
                                    removePendingMessagesByAddress(receiverAddress, "client hello, session removed")
                                }
                            } else {
                                LogHelper.w(
                                    "Client hello answered with a public key other than the expected one",
                                    mapOf(
                                        "expected_public_key" to Hex.encodeHexString(message.peerPublicKey),
                                        "actual_public_key" to Hex.encodeHexString(publicKey)
                                    )
                                )
                                removeSessionForAddress(message)
                                throwMismatchKeysError(message, receiverAddress)
                                removePendingMessagesByAddress(receiverAddress, "Client hello keys mismatch", publicKey)
                            }
                        } else {
                            LogHelper.i("Client hello failed", mapOf(LogKeys.ERROR to error))
                            removeSessionForAddress(message)
                            removePendingMessagesByAddress(receiverAddress, "Client hello failed: $error")
                        }
                    }

                    override fun onAckError(error: String) {
                        LogHelper.i("Client hello failed", mapOf(LogKeys.ERROR to error))
                        removeSessionForAddress(message)
                        removePendingMessagesByAddress(receiverAddress, "Client hello failed: $error")
                    }
                })
                addMessageToPending(message)
                return LayersStack.LayerResult(false)
            }
            if (!session.isReady) {
                addMessageToPending(message)
                return LayersStack.LayerResult(false)
            }
            if (session.peerProxySecurityId != null) {
                message.setProxySecurityId(session.peerProxySecurityId!!) //Don't need be encrypted
            } else {
                if (message.proxy != null) {
                    generateProxySessionSecurityIdAndAddToMessageAndSession(session, message)
                }
            }
            if (message.peerPublicKey == null
                    || Arrays.equals(message.peerPublicKey, session.peerPublicKey)) {
                EncryptionHelper.encrypt(message, session.aead!!)
            } else {
                LogHelper.w(
                    "Message peer public key does not match the session's",
                    mapOf(
                        "expected_public_key" to Hex.encodeHexString(message.peerPublicKey),
                        "actual_public_key" to Hex.encodeHexString(session.peerPublicKey)
                    )
                )
                removeSessionForAddressIfNotInProgress(message)
                throwMismatchKeysError(message, receiverAddress)
                return LayersStack.LayerResult(false)
            }
        }
        return LayersStack.LayerResult(true)
    }

    private fun generateProxySessionSecurityIdAndAddToMessageAndSession(session: SecuredSession, message: CoAPMessage) {
        val securityId = RandomGenerator.randomUnsignedIntAsLong
        session.peerProxySecurityId = securityId
        message.setProxySecurityId(securityId)
    }

    private fun throwMismatchKeysError(message: CoAPMessage, receiverAddress: InetSocketAddress?) {
        val responseHandler = message.responseHandler
        if (responseHandler != null) {
            val errorText = "Can't create session with $receiverAddress: peer public key mismatch"
            LogHelper.w(
                "Can't create session: peer public key mismatch",
                mapOf(LogKeys.ADDRESS to receiverAddress.toString())
            )
            responseHandler.onError(peerPublicKeyMismatch(message, errorText))
        }
    }

    private fun peerPublicKeyMismatch(message: CoAPMessage, errorText: String) =
        PeerPublicKeyMismatchException(errorText).setMessageDeliveryInfo(client.getMessageDeliveryInfo(message))

    private fun addMessageToPending(message: CoAPMessage) {
        LogHelper.d("Add message to pending pool", mapOf(LogKeys.COAP_MESSAGE_ID to message.id))
        messagePool.remove(message)
        synchronized(pendingMessages) { pendingMessages.add(message) }
    }

    /**
     * Fails everything queued for [address]. With [answeredPeerPublicKey], the key the peer answered
     * the handshake with, a request that expected another key fails with
     * [PeerPublicKeyMismatchException], as the request that started the handshake does: which of
     * them started it is an accident of ordering, and the caller must be able to tell a wrong key
     * from a peer that does not answer.
     */
    private fun removePendingMessagesByAddress(address: InetSocketAddress?, error: String, answeredPeerPublicKey: ByteArray? = null) {
        LogHelper.d("removePendingMessagesByAddress", mapOf(LogKeys.ADDRESS to address.toString()))
        synchronized(pendingMessages) {
            val it = pendingMessages.iterator()
            while (it.hasNext()) {
                val message = it.next()
                if (address == null || message.address == address) {
                    val errorText = "Can't create session with: " + (address?.toString() ?: "null") + ", $error"
                    val expectedOtherKey = answeredPeerPublicKey != null && message.peerPublicKey != null &&
                        !Arrays.equals(message.peerPublicKey, answeredPeerPublicKey)
                    pendingErrorScope.launch {
                        ackHandlersPool.raiseAckError(message, errorText)
                        val responseHandler = message.responseHandler
                        if (responseHandler != null) {
                            LogHelper.d(
                                "Can't create session, failing the pending message",
                                mapOf(LogKeys.ADDRESS to address.toString(), LogKeys.ERROR to error)
                            )
                            responseHandler.onError(if (expectedOtherKey) peerPublicKeyMismatch(message, errorText) else AckError(errorText))
                        }
                    }
                    it.remove()
                }
            }
        }
    }

    private fun sendPendingMessage(address: InetSocketAddress) {
        LogHelper.d("sendPendingMessages to address", mapOf(LogKeys.ADDRESS to address.toString()))
        synchronized(pendingMessages) {
            val it = pendingMessages.iterator()
            while (it.hasNext()) {
                try {
                    val message = it.next()
                    if (message.address == address) {
                        messagePool.add(message)
                        it.remove()
                    }
                } catch (e: Exception) {
                    LogHelper.e(
                        "Exception in sendPendingMessage",
                        mapOf(
                            LogKeys.ERROR to e.toString(),
                            LogKeys.STACK to LogHelper.getShortStackTraceString(e)
                        )
                    )
                }
            }
        }
    }

    private fun processHandshake(handshakeType: HandshakeType?, message: CoAPMessage, senderAddress: InetSocketAddress) {
        when (handshakeType) {
            HandshakeType.ClientHello, HandshakeType.ClientSignature -> processIncomingHandshake(handshakeType, message, senderAddress)
            HandshakeType.PeerSignature, HandshakeType.PeerHello -> processOutgoingHandshake(handshakeType, message)
            else -> {}
        }
    }

    //Received answer
    private fun processOutgoingHandshake(handshakeType: HandshakeType, message: CoAPMessage) {
        if (handshakeType == HandshakeType.PeerHello) {
            val handler = ackHandlersPool[message.id]
            if (handler != null) {
                handler.onMessage(message, null)
                ackHandlersPool.remove(message.id)
            }
            messagePool.remove(message)
        } else { //TODO: Realize!
            LogHelper.e("Received Peer signature")
        }
    }

    private fun processIncomingHandshake(handshakeType: HandshakeType, message: CoAPMessage, senderAddress: InetSocketAddress) {

        if (message.payload == null) return
        if (handshakeType == HandshakeType.ClientHello) {
            LogHelper.d("Received HANDSHAKE Client Public Key")
            val peerSession = SecuredSession(true, curveRepository)
            peerSession.peerProxySecurityId = message.getProxySecurityId()
            setSessionForAddress(peerSession, message)
            peerSession.startPeer(message.payload!!.content)
            sendPeerHello(senderAddress, peerSession.publicKey, message)
            return
        } else { //TODO: Realize!
            LogHelper.e("Received Client signature")
        }
    }

    private fun sendSessionError(message: CoAPMessage, senderAddress: InetSocketAddress, code: CoAPMessageOptionCode) {
        val responseMessage = CoAPMessage(CoAPMessageType.ACK, CoAPMessageCode.CoapCodeUnauthorized, message.id)
        responseMessage.address = senderAddress
        if (message.getProxySecurityId() != null) {
            responseMessage.addOption(CoAPMessageOption(CoAPMessageOptionCode.OptionProxySecurityID, message.getProxySecurityId()!!))
        }
        responseMessage.addOption(CoAPMessageOption(code, 1))
        responseMessage.token = message.token
        client.send(responseMessage, null)
    }

    private fun sendClientHello(proxyAddress: InetSocketAddress?, proxySecurityId: Long?, address: InetSocketAddress, myPublicKey: ByteArray, handler: CoAPHandler?) {
        val responseMessage = CoAPMessage(CoAPMessageType.CON, CoAPMessageCode.GET)
        responseMessage.address = address
        responseMessage.addOption(CoAPMessageOption(CoAPMessageOptionCode.OptionHandshakeType, HandshakeType.ClientHello.toInt()))
        if (proxySecurityId != null) {
            responseMessage.addOption(CoAPMessageOption(CoAPMessageOptionCode.OptionProxySecurityID, proxySecurityId))
        }
        responseMessage.payload = CoAPMessagePayload(myPublicKey)
        proxyAddress?.let { responseMessage.setProxy(it) }
        client.send(responseMessage, handler)
        LogHelper.d(
            "sendClientHello",
            mapOf(
                LogKeys.COAP_MESSAGE_ID to responseMessage.id,
                LogKeys.ADDRESS to "${address.address.hostAddress}:${address.port}",
                "public_key" to Hex.encodeHexString(myPublicKey),
                "security_id" to responseMessage.getOption(CoAPMessageOptionCode.OptionProxySecurityID)?.toString()
            )
        )
    }

    private fun sendPeerHello(address: InetSocketAddress, publicKey: ByteArray, message: CoAPMessage) {
        LogHelper.d("sendPeerHello")
        val responseMessage = CoAPMessage.ackTo(message, address, CoAPMessageCode.CoapCodeContent)
        responseMessage.addOption(CoAPMessageOption(CoAPMessageOptionCode.OptionHandshakeType, HandshakeType.PeerHello.toInt()))
        responseMessage.payload = CoAPMessagePayload(publicKey)
        client.send(responseMessage, null)
    }

    private fun getSessionForAddress(mainMessage: CoAPMessage): SecuredSession? {
        return sessionPool[getHashAddressString(mainMessage)]
    }

    private fun getSessionByPeerProxySecurityId(message: CoAPMessage): SecuredSession? {
        val opt = message.getOption(CoAPMessageOptionCode.OptionProxySecurityID)
        val obj = opt?.value
        return sessionPool.getByPeerProxySecurityId(if (obj != null) obj as Long else null)
    }

    private fun getHashAddressString(mainMessage: CoAPMessage): String {
        val hostAddress = mainMessage.address.address?.hostAddress
        return (if (hostAddress != null)
            hostAddress + ":" + mainMessage.address.port
        else mainMessage.getURI()) +
                if (mainMessage.proxy == null) "" else mainMessage.proxy.toString()
    }

    private fun setSessionForAddress(securedSession: SecuredSession, message: CoAPMessage) {
        LogHelper.v("setSessionForAddress", mapOf("hash_address" to getHashAddressString(message)))
        sessionPool[getHashAddressString(message)] = securedSession
    }

    private fun removeSessionForAddressIfNotInProgress(mainMessage: CoAPMessage) {
        val securedSession = getSessionForAddress(mainMessage)
        if (securedSession != null) {
            LogHelper.d("removeSessionForAddressIfNotInProgress", mapOf("ready" to securedSession.isReady))
            if (securedSession.isReady) removeSessionForAddress(mainMessage)
        }
    }

    private fun removeSessionForAddress(mainMessage: CoAPMessage) {
        val hashAddress = getHashAddressString(mainMessage)
        LogHelper.v("removeSessionForAddress", mapOf("hash_address" to hashAddress))
        sessionPool.remove(hashAddress)
    }

    override fun onStop() {
        LogHelper.d("SecurityLayer onStop")
        sessionPool.clear()
        // The handshakes these requests wait for die with the stop, and nothing else will answer
        // them: they left the message pool when they were parked, so its clear() never sees them,
        // and the client hello's own failure arrives asynchronously, usually after this set is
        // already empty. Cleared without an answer, each one left its caller awaiting forever.
        val parked = synchronized(pendingMessages) {
            pendingMessages.toList().also { pendingMessages.clear() }
        }
        if (parked.isEmpty()) return
        LogHelper.d("Failing the requests that waited for a handshake", mapOf(LogKeys.COUNT to parked.size))
        val error = CoalaStoppedException("Coala stopped")
        pendingErrorScope.launch {
            for (message in parked) {
                ackHandlersPool.raiseAckError(message, error.message ?: "Coala stopped")
                message.responseHandler?.onError(error)
            }
        }
    }
}
