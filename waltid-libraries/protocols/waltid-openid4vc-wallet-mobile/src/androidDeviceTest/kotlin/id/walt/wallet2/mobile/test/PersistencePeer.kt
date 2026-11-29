package id.walt.wallet2.mobile.test

import android.content.ContentProvider
import android.content.ContentValues
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import id.walt.persistence.consumer.AndroidHostStore
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.WalletConfiguration
import id.walt.wallet2.mobile.WalletFactory
import id.walt.wallet2.mobile.persistence.DatabaseKeySource
import id.walt.wallet2.mobile.persistence.WalletPersistence
import id.walt.wallet2.persistence.encryption.DatabaseEncryptionKey
import id.walt.wallet2.persistence.encryption.DatabaseEncryptionKeyProvider
import kotlinx.coroutines.runBlocking
import java.io.IOException

/** Non-exported instrumentation peer with its own VM, wallet handles and operating-system locks. */
class PersistencePeer : ContentProvider() {
    private val wallets = mutableMapOf<String, Wallet>()
    override fun onCreate() = true
    @Synchronized override fun call(method: String, arg: String?, extras: Bundle?): Bundle = runBlocking {
        val id = requireNotNull(arg)
        val context = requireNotNull(this@PersistencePeer.context)
        when (method) {
            "hold" -> {
                val persistence = if (extras?.getBoolean("host") == true) WalletPersistence.hostManaged(AndroidHostStore(context))
                    else WalletPersistence()
                wallets[id] = WalletFactory(context).open(WalletConfiguration(walletId = id, persistence = persistence))
            }
            "release" -> wallets.remove(id)?.close()
            "interruptKeyDeletion" -> {
                val provider = TestDatabaseKey { throw IOException("Synthetic provider is offline") }
                val wallet = WalletFactory(context).open(WalletConfiguration(walletId = id,
                    persistence = WalletPersistence(DatabaseKeySource.Provided(provider))))
                try {
                    wallet.deleteLocalData()
                    error("Expected the provider deletion to fail")
                } catch (_: IOException) {
                    // The next process must finish deleting the old key before provisioning its replacement.
                    Handler(Looper.getMainLooper()).postDelayed({ Process.killProcess(Process.myPid()) }, 100)
                }
            }
            else -> error("Unsupported fixture operation")
        }
        Bundle().apply { putInt("pid", Process.myPid()) }
    }
    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?) = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0
}

internal class TestDatabaseKey(private val onDelete: () -> Unit = {}) : DatabaseEncryptionKeyProvider {
    val calls = mutableListOf<String>()
    override suspend fun getOrCreateKey(walletId: String, databaseName: String): DatabaseEncryptionKey {
        calls += "get"
        return DatabaseEncryptionKey("fixture", ByteArray(32) { it.toByte() })
    }
    override suspend fun deleteKey(walletId: String, databaseName: String) {
        calls += "delete"
        onDelete()
    }
}
