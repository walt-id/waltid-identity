package id.walt.walletdemo.compose.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import kotlinx.serialization.json.Json
import org.kotlincrypto.hash.sha2.SHA256

internal interface HistoryReturnFile {
    fun read(): String?
    fun write(value: String?)
}

@Composable
internal expect fun rememberHistoryReturnFile(): HistoryReturnFile

@Composable
internal fun rememberWalletHistoryReturn(walletId: String?, keyId: String?): WalletHistoryReturn? {
    val file = rememberHistoryReturnFile()
    return remember(walletId, keyId, file) {
        if (walletId == null || keyId.isNullOrEmpty()) null else {
            val scope = SHA256().digest((walletId + '\u0000' + keyId).encodeToByteArray()).toHexString()
            ProtectedHistoryReturn(scope, file)
        }
    }
}

internal class ProtectedHistoryReturn(override val scope: String, private val file: HistoryReturnFile) : WalletHistoryReturn {
    private val saved = file.read()
    override var position = saved?.takeIf { it.length <= 65536 }?.let {
        runCatching { Json.decodeFromString<WalletHistoryPosition>(it) }.getOrNull()
    }?.takeIf { it.scope == scope && it.pages > 0 && it.index >= 0 && it.offset >= 0 && it.routes.isPassivePath() }
        private set

    init { if (saved != null && position == null) file.write(null) }

    override fun save(position: WalletHistoryPosition?) {
        if (position == this.position) return
        this.position = position
        file.write(position?.let { Json.encodeToString(it) })
    }
}

private fun List<String>.isPassivePath(): Boolean = distinct().size == size && indices.all { index ->
    val target = this[index]
    val id = target.substringAfter(':', "")
    val parent = getOrNull(index - 1)
    id.isNotBlank() && when (target.substringBefore(':')) {
        "event" -> parent == null || parent.startsWith("event:")
        "card", "pending" -> parent?.startsWith("event:") == true
        "technical" -> parent == "card:" + id
        else -> false
    }
}
