package id.walt.credentials

import kotlinx.coroutines.test.runTest
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UnsupportedCredentialTest {
    @Test
    fun reportsUnsupportedInputWithoutEchoingCredentialsOrUntrustedFields() = runTest {
        val marker = "private-example"
        val base64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
        fun token(type: String): String {
            val header = base64.encode("""{"alg":"ES256","typ":"$type"}""".encodeToByteArray())
            val payload = base64.encode("""{"sub":"$marker"}""".encodeToByteArray())
            return "$header.$payload.AA~"
        }

        for (input in listOf(
            "invalid $marker",
            """{"sub":"$marker"}""",
            """{"proof":{"type":"$marker","cryptosuite":"example"}}""",
            token(marker),
        )) {
            val message = assertFailsWith<IllegalArgumentException> { CredentialParser.parseOnly(input) }.message.orEmpty()
            assertTrue(message.isNotBlank())
            assertFalse(marker in message || input in message)
        }

        val missingType = token("dc+sd-jwt")
        val reason = assertFailsWith<IllegalArgumentException> { CredentialParser.parseOnly(missingType) }.message.orEmpty()
        assertTrue("vct" in reason)
        assertFalse(missingType in reason)
    }
}
