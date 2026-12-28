package com.ndmsystems.coala.crypto

import com.ndmsystems.coala.helpers.Hex
import com.ndmsystems.coala.helpers.logging.LogHelper
import com.ndmsystems.coala.helpers.logging.LogKeys
import java.nio.ByteBuffer

class Aead(peerKey: ByteArray, myKey: ByteArray, peerIV: ByteArray, myIV: ByteArray) {
    private val peerKey: ByteArray
    private val myKey: ByteArray
    private val peerIV: ByteArray
    private val myIV: ByteArray
    private val encryptor: AesGcm
    private val decryptor: AesGcm

    init {
        // The names matter: LogSanitizer blanks these four by key before anything is uploaded.
        // Logcat still shows them - ILogger.log's default folds the fields back into the text -
        // so local debugging keeps the material and the wire never sees it.
        LogHelper.v(
            "Aead keys",
            mapOf(
                "peer_key" to Hex.encodeHexString(peerKey),
                "peer_key_length" to peerKey.size,
                "my_key" to Hex.encodeHexString(myKey),
                "my_key_length" to myKey.size,
                "peer_iv" to Hex.encodeHexString(peerIV),
                "peer_iv_length" to peerIV.size,
                "my_iv" to Hex.encodeHexString(myIV),
                "my_iv_length" to myIV.size
            )
        )
        this.peerKey = peerKey
        this.myKey = myKey
        this.peerIV = peerIV
        this.myIV = myIV
        encryptor = AesGcm(this.myKey)
        decryptor = AesGcm(this.peerKey)
    }

    /**
     * Opens [cipherText], or null when it does not authenticate: a stale session, a peer on other keys.
     *
     * Says nothing itself. A message that does not decrypt is one event, and the layer that answers it
     * writes the one record about it; [onFailure] hands that record the cipher's reason and the nonce
     * that was tried.
     */
    @JvmOverloads
    fun decrypt(
        cipherText: ByteArray,
        counter: Int,
        associatedData: ByteArray?,
        onFailure: (Map<String, Any?>) -> Unit = {}
    ): ByteArray? {
        val nonce = makeNonce(peerIV, counter)
        return try {
            decryptor.open(cipherText, nonce, associatedData)
        } catch (e: Exception) {
            onFailure(mapOf(LogKeys.ERROR to e.message, "nonce" to Hex.encodeHexString(nonce)))
            null
        }
    }

    fun encrypt(plainText: ByteArray, counter: Int, associatedData: ByteArray?): ByteArray? {
        return try {
            encryptor.seal(plainText, makeNonce(myIV, counter), associatedData)
        } catch (e: Exception) {
            LogHelper.e(
                "Can't encrypt",
                mapOf(LogKeys.ERROR_TYPE to e.javaClass.name, LogKeys.ERROR to e.message)
            )
            null
        }
    }

    private fun makeNonce(iv: ByteArray, counter: Int): ByteArray {
        val nonce = ByteBuffer.allocate(12)
        nonce.put(iv).put((counter and 0xFF).toByte()).put((counter shr 8 and 0xFF).toByte())
        return nonce.array()
    }
}