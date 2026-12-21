package id.walt.openid4vp.conformance.adapter

import id.walt.openid4vp.conformance.config.ConformanceExecutionMode
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2.OID4VPErrorCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

/** One decision for one Wallet2 interaction. No credentials or request URLs reach the prompt. */
fun interface HolderPrompt {
    suspend fun notifyVerifier(testId: String, responseMode: String, error: OID4VPErrorCode): Boolean

    companion object {
        fun fromEnvironment(): HolderPrompt? = configured(System.getenv())

        internal fun configured(env: Map<String, String>, timeoutMillis: Long = 60_000): HolderPrompt? {
            val path = env["CONFORMANCE_HOLDER_SOCKET"]?.takeIf { it.isNotBlank() } ?: return null
            if (ConformanceExecutionMode.fromEnvironment(env) != ConformanceExecutionMode.FULL_PLAN) return null
            require(env["CONFORMANCE_HOST"] in setOf("localhost", "127.0.0.1") &&
                (env["CONFORMANCE_PORT"] ?: "8443") == "8443" &&
                env["CONFORMANCE_ADAPTER_HOST"] in setOf("localhost", "127.0.0.1") &&
                env["CONFORMANCE_VP_WALLET_ADAPTER_URL"].isNullOrBlank()) {
                "Holder interaction requires a local suite on port 8443 and a local adapter"
            }
            val socket = Path.of(path)
            require(socket.isAbsolute && socket.parent != null) { "Use an absolute holder socket path" }
            return HolderPrompt { testId, mode, error ->
                val supported = when (mode) {
                    "dc_api.jwt" -> error == OID4VPErrorCode.ACCESS_DENIED || error == OID4VPErrorCode.INVALID_REQUEST
                    "direct_post.jwt" -> error == OID4VPErrorCode.INVALID_REQUEST || error == OID4VPErrorCode.INVALID_TRANSACTION_DATA
                    else -> false
                }
                if (!supported || !testId.matches(Regex("[A-Za-z0-9_-]{1,80}"))) return@HolderPrompt false
                withTimeoutOrNull(timeoutMillis) {
                    runInterruptible(Dispatchers.IO) {
                        askHolder(socket, "$testId $mode ${error.code}")
                    }
                } == true
            }
        }

        // A fresh connection binds the answer to this invocation. Timeout and cancellation close it.
        private fun askHolder(socket: Path, prompt: String): Boolean {
            try {
                if (Files.isSymbolicLink(socket) || Files.isSymbolicLink(socket.parent) ||
                    Files.getPosixFilePermissions(socket.parent) != PosixFilePermissions.fromString("rwx------")
                ) return false
                SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
                    channel.connect(UnixDomainSocketAddress.of(socket))
                    Channels.newOutputStream(channel).write(prompt.toByteArray())
                    channel.shutdownOutput()
                    val expected = "notify $prompt".toByteArray()
                    return Channels.newInputStream(channel).readNBytes(expected.size + 1).contentEquals(expected)
                }
            } catch (_: IOException) {
                return false
            }
        }
    }
}
