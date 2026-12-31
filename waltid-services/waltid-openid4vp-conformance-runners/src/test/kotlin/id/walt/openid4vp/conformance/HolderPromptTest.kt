package id.walt.openid4vp.conformance

import id.walt.openid4vp.conformance.adapter.HolderPrompt
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2.OID4VPErrorCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.*

class HolderPromptTest {
    private val local = mapOf(
        "CONFORMANCE_EXECUTION_MODE" to "full-plan",
        "CONFORMANCE_HOST" to "localhost",
        "CONFORMANCE_ADAPTER_HOST" to "127.0.0.1",
        "CONFORMANCE_HOLDER_SOCKET" to "/tmp/example/holder.sock",
    )

    @Test
    fun simulatedHolderRequiresAnIsolatedLocalRunWithoutHumanPrompts() {
        val env = (local - "CONFORMANCE_HOLDER_SOCKET") + ("CONFORMANCE_PORT" to "8443")
        SimulatedHolder.requireLocal(env)
        for (invalid in listOf(
            "CONFORMANCE_EXECUTION_MODE" to "ci",
            "CONFORMANCE_HOST" to "suite.example",
            "CONFORMANCE_PORT" to "443",
            "CONFORMANCE_ADAPTER_HOST" to "adapter.example",
            "CONFORMANCE_VP_WALLET_ADAPTER_URL" to "https://adapter.example",
            "CONFORMANCE_HOLDER_SOCKET" to "/tmp/example/holder.sock",
        )) assertFailsWith<IllegalArgumentException> { SimulatedHolder.requireLocal(env + invalid) }
    }

    @Test
    fun promptRequiresExplicitLocalFullPlan() {
        assertNull(HolderPrompt.configured(local - "CONFORMANCE_HOLDER_SOCKET"))
        assertNull(HolderPrompt.configured(local - "CONFORMANCE_EXECUTION_MODE"))
        for (invalid in listOf(
            "CONFORMANCE_HOST" to "suite.example",
            "CONFORMANCE_PORT" to "443",
            "CONFORMANCE_ADAPTER_HOST" to "adapter.example",
            "CONFORMANCE_VP_WALLET_ADAPTER_URL" to "https://adapter.example",
            "CONFORMANCE_HOLDER_SOCKET" to "relative.sock",
        )) assertFailsWith<IllegalArgumentException> { HolderPrompt.configured(local + invalid) }
    }

    @Test
    fun onlyCurrentExplicitReplyCanNotify() = runBlocking {
        if (!java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) return@runBlocking
        val directory = Files.createTempDirectory("wallet-")
        val socket = directory.resolve("holder.sock")
        val env = local + ("CONFORMANCE_HOLDER_SOCKET" to socket.toString())
        val prompt = assertNotNull(HolderPrompt.configured(env))
        val denied = OID4VPErrorCode.ACCESS_DENIED
        try {
            assertFalse(prompt.notifyVerifier("missing", "dc_api.jwt", denied))
            ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { server ->
                server.bind(UnixDomainSocketAddress.of(socket))
                suspend fun ask(reply: String, error: OID4VPErrorCode = denied) {
                    val peer = async(Dispatchers.IO) {
                        server.accept().use { client ->
                            val request = Channels.newInputStream(client).readAllBytes().decodeToString()
                            Channels.newOutputStream(client).write(reply.toByteArray())
                            request
                        }
                    }
                    val result = prompt.notifyVerifier("now", "dc_api.jwt", error)
                    assertEquals("now dc_api.jwt ${error.code}", peer.await())
                    assertEquals(reply == "notify now dc_api.jwt ${error.code}", result)
                }
                ask("notify now dc_api.jwt access_denied")
                ask("notify now dc_api.jwt invalid_request", OID4VPErrorCode.INVALID_REQUEST)
                ask("notify now dc_api.jwt access_denied", OID4VPErrorCode.INVALID_REQUEST)
                ask("")
                ask("notify old dc_api.jwt access_denied")
                ask("notify now direct_post.jwt invalid_request")
                ask("notify now dc_api.jwt access_denied extra")
                assertFalse(prompt.notifyVerifier("bad\ninput", "dc_api.jwt", denied))
                assertFalse(prompt.notifyVerifier("test", "direct_post.jwt", denied))
                val short = assertNotNull(HolderPrompt.configured(env, timeoutMillis = 100))
                assertFalse(short.notifyVerifier("timeout", "dc_api.jwt", denied))
                Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwxr-xr-x"))
                assertFalse(short.notifyVerifier("unsafe", "dc_api.jwt", denied))
            }
        } finally {
            Files.deleteIfExists(socket)
            Files.delete(directory)
        }
    }
}
