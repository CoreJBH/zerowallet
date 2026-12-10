package com.corejbh.zerowallet.core

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.corejbh.zerowallet.BuildConfig
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The Keystore key that seals the node store at rest.
 *
 * It is a separate key from the one that seals the recovery phrase, and deliberately a
 * weaker one: it is generated inside the Keystore and never leaves it, but it opens without
 * the device lock. The reason is the node, not convenience: a start, a return to the screen
 * and an automatic save all need the channel store without a prompt, and a wallet that asked
 * for a fingerprint every time its node came back would be a wallet nobody leaves running.
 * What it buys is that a copy of this app's files cannot be read elsewhere - the ciphertext is
 * bound to this phone's Keystore - while the phrase stays under the lock-bound key it always
 * had.
 *
 * A key the phone no longer has (a factory reset, a Keystore reset) cannot open the container
 * that was sealed with it. That is not a lost wallet: the store is recoverable from a channel
 * backup or from the chain, and the app says what happened instead of starting an empty node
 * over the sealed file.
 */
internal class NodeStoreKeys(private val appContext: Context) : StoreCipherFactory {

    /** The Keystore entry, created on first use. */
    private fun key(): SecretKey {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (store.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(KEY_BITS)
            // No prompt: the node reads its store on paths the user did not take.
            .setUserAuthenticationRequired(false)
            .setRandomizedEncryptionRequired(true)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    override fun create(decrypt: Boolean, iv: ByteArray?): Cipher {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        if (decrypt) {
            if (iv == null) throw IllegalArgumentException("Opening the store needs its nonce")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, iv))
        } else {
            cipher.init(Cipher.ENCRYPT_MODE, key())
        }
        return cipher
    }

    /** Drops the key with the store, for a wipe that leaves nothing behind. */
    fun delete() {
        runCatching {
            KeyStore.getInstance(KEYSTORE).apply { load(null) }.deleteEntry(ALIAS)
        }.onFailure {
            if (BuildConfig.DEBUG) android.util.Log.w(TAG, "The node store key could not be deleted", it)
        }
    }

    companion object {
        private const val TAG = "ZeroWalletStoreKeys"
        private const val KEYSTORE = "AndroidKeyStore"

        /**
         * The Keystore entry for the store key. The name is internal and never shown; it
         * carries the app's own name so nobody reads it as a key for anything else.
         */
        private const val ALIAS = "zerowallet_node_store_aes"

        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val TAG_BITS = 128
        private const val KEY_BITS = 256
    }
}
