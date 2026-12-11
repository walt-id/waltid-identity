package id.walt.walletdemo.compose.logic

import kotlin.test.*

class SharingReplyTest {
    @Test fun displayPreservesTheSelectedAddressAndComparesOriginsIncludingSchemeAndPort() {
        val address = "https://Reply.example:8443/path?state=a%2Bb#part"
        val reply = WalletDemoReply(address, "https://reply.example/info")
        assertEquals("https://Reply.example:8443", reply.origin)
        assertEquals(address, reply.address)
        assertTrue(reply.differsFrom(null))
        assertTrue(reply.differsFrom("http://reply.example:8443"))
        assertFalse(reply.differsFrom("https://reply.example:8443"))
        assertFalse(WalletDemoReply("https://example.org:443/send").differsFrom("https://EXAMPLE.org"))
    }

    @Test fun unfamiliarOrAmbiguousAddressesHaveNoShortOrigin() {
        listOf(
            "wallet://callback/path?ref=123",
            "https://example.org@recipient.example/send", "https://example.org\\@recipient.example/send",
            "https://example.org:65536/send", "https://example.org%2fother/send",
            "https://éxample.org/send", "https://127.1/send", "https://example.org/\nnext",
        ).forEach { assertNull(WalletDemoReply(it).origin, it) }
    }
}
