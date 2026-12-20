package id.walt.walletdemo.compose.logic

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The encrypted session stays outside Android backups. Each wallet has its own key. */
internal object AndroidWalletProviderSessions {
    private const val KEYSTORE = "AndroidKeyStore"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_BYTES = 12

    @Synchronized
    fun read(context: Context, account: String): String? {
        val alias = alias(account)
        val file = file(context, alias)
        val encrypted = try { file.readFully() } catch (_: java.io.FileNotFoundException) { return null }
        val key = checkNotNull(keyStore().getKey(alias, null) as? SecretKey) { "Wallet Provider session key is unavailable." }
        require(encrypted.size > IV_BYTES) { "Wallet Provider session is unreadable." }
        return Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, encrypted.copyOf(IV_BYTES)))
        }.doFinal(encrypted, IV_BYTES, encrypted.size - IV_BYTES).decodeToString()
    }

    @Synchronized
    fun write(context: Context, account: String, token: String?) {
        val alias = alias(account)
        val file = file(context, alias)
        val keys = keyStore()
        if (token == null) {
            keys.deleteEntry(alias)
            file.delete()
            return
        }
        val key = keys.getKey(alias, null) as? SecretKey ?: generateKey(alias)
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key) }
        check(cipher.iv.size == IV_BYTES)
        file.commitWalletProviderSession(cipher.iv + cipher.doFinal(token.encodeToByteArray()))
    }

    private fun generateKey(alias: String): SecretKey =
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build())
        }.generateKey()

    private fun file(context: Context, alias: String) = AtomicFile(context.noBackupFilesDir.resolve(alias))

    private fun keyStore() = KeyStore.getInstance(KEYSTORE).apply { load(null) }

    private fun alias(account: String): String =
        "wallet-provider-session-v1-" + MessageDigest.getInstance("SHA-256").digest(account.encodeToByteArray()).toHexString()
}

internal fun AtomicFile.commitWalletProviderSession(payload: ByteArray) {
    val output = startWrite()
    try {
        output.write(payload)
        // AtomicFile logs sync and rename failures without passing them back to callers.
        output.fd.sync()
    } catch (error: Exception) {
        failWrite(output)
        throw error
    }
    finishWrite(output)
    check(readFully().contentEquals(payload)) { "Could not commit the Wallet Provider session." }
}
