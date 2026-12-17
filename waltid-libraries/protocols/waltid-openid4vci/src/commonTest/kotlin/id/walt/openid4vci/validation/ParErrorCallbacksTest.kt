package id.walt.openid4vci.validation

import kotlin.test.Test
import kotlin.test.assertFailsWith

class ParErrorCallbacksTest {
    @Test
    fun registrationsAreOptInAndRequireMandatoryPar() {
        requireValidParErrorCallbacks(emptyMap(), false)
        val callback = "https://wallet.example/cb"
        assertFailsWith<IllegalArgumentException> { requireValidParErrorCallbacks(mapOf("wallet" to callback), false) }
        assertFailsWith<IllegalArgumentException> { requireValidParErrorCallbacks(mapOf(" " to callback), true) }
    }

    @Test
    fun acceptsAbsoluteHttpsCallbacks() {
        for (uri in listOf(
            "https://wallet.example",
            "HTTPS://Wallet.Example:443/Case%2fSensitive",
            "https://localhost:1/cb",
            "https://127.0.0.1:65535/return",
            "https://[::1]:8443/cb",
            "https://[::ffff:192.0.2.1]/cb",
            "https://wallet.example/return%3Fstate%3D%23",
        )) {
            requireValidParErrorCallbacks(mapOf("wallet" to uri), true)
        }
    }

    @Test
    fun rejectsAmbiguousOrMalformedCallbacks() {
        for (uri in listOf(
            "", "/return", "//wallet.example/cb", "http://wallet.example", "https:/wallet.example",
            "https:///wallet.example", "https://:443/cb", "https://wallet.example:0", "https://wallet.example:65536",
            "https://wallet.example:abc", "https://wallet.example:00", "https://wallet.example:+443",
            "https://user@wallet.example", "https://@wallet.example/cb",
            "https://wallet.example/cb?", "https://wallet.example/cb?state=bad", "https://wallet.example/cb#",
            "https://wallet.example/cb#fragment", " https://wallet.example", "https://wallet.example/c b",
            "https://wallet.example\\other", "https://wallet.example/%xx", "https://wallet.example/%2",
            "https://[fe80::1%25eth0]/cb", "https://[fe80::1%eth0]/cb", "https://[fe80::1%251]:8443/cb",
            "https://bad..example", "https://bad_host", "https://[:::1]/", "https://[::1",
            "https://wallet.example/\r\nLocation:other",
        )) {
            assertFailsWith<IllegalArgumentException>(uri) { requireValidParErrorCallbacks(mapOf("wallet" to uri), true) }
        }
    }
}
