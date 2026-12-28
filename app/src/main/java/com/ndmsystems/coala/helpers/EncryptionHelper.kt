package com.ndmsystems.coala.helpers

import com.ndmsystems.coala.crypto.Aead
import com.ndmsystems.coala.helpers.logging.LogHelper
import com.ndmsystems.coala.helpers.logging.LogKeys
import com.ndmsystems.coala.message.CoAPMessage
import com.ndmsystems.coala.message.CoAPMessageOption
import com.ndmsystems.coala.message.CoAPMessageOptionCode
import com.ndmsystems.coala.message.CoAPMessagePayload

object EncryptionHelper {
    @JvmStatic
    fun encrypt(message: CoAPMessage, aead: Aead) {
        if (message.payload != null) message.payload =
            CoAPMessagePayload(aead.encrypt(message.payload!!.content, message.id, null) ?: ByteArray(0))
        encryptOptions(message, aead)
    }

    private fun encryptOptions(message: CoAPMessage, aead: Aead) {
        if (message.hasOption(CoAPMessageOptionCode.OptionURIQuery)
            || message.hasOption(CoAPMessageOptionCode.OptionURIPath)
        ) {
            message.addOption(CoAPMessageOption(CoAPMessageOptionCode.OptionCoapsURI, aead.encrypt(message.getURI().toByteArray(), message.id, null) ?: ByteArray(0)))
            message.removeOption(CoAPMessageOptionCode.OptionURIQuery)
            message.removeOption(CoAPMessageOptionCode.OptionURIPath)
        }
    }

    /**
     * Decrypts [message] in place and says whether its body did.
     *
     * A body that does not decrypt is not logged here: the caller answers it (SecurityLayer sends
     * SessionExpired) and writes the one record about it, with [onFailure]'s fields for the reason.
     */
    @JvmStatic
    @JvmOverloads
    fun decrypt(message: CoAPMessage, aead: Aead, onFailure: (Map<String, Any?>) -> Unit = {}): Boolean {
        if (message.payload != null) {
            val newPayload = aead.decrypt(message.payload!!.content, message.id, null, onFailure)
            if (newPayload == null) {
                message.payload = null
                return false
            }
            message.payload = CoAPMessagePayload(newPayload)
        }
        decryptOptions(message, aead)
        return true
    }

    private fun decryptOptions(message: CoAPMessage, aead: Aead) {
        if (message.hasOption(CoAPMessageOptionCode.OptionCoapsURI)) {
            var failure: Map<String, Any?> = emptyMap()
            val uriBytes = aead.decrypt(message.getOption(CoAPMessageOptionCode.OptionCoapsURI)!!.toBytes(), message.id, null) {
                failure = it
            }
            if (uriBytes != null) {
                message.setURI(String(uriBytes))
                message.removeOption(CoAPMessageOptionCode.OptionCoapsURI)
            } else {
                LogHelper.w(
                    "OptionCoapsURI empty after decrypt",
                    mapOf(LogKeys.COAP_MESSAGE_ID to message.id, LogKeys.COAP_TOKEN to message.hexToken) + failure
                )
            }
        }
    }
}