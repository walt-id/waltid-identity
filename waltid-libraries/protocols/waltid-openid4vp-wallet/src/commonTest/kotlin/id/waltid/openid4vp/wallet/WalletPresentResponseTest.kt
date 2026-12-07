package id.waltid.openid4vp.wallet

import io.ktor.http.ContentType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WalletPresentResponseTest {
    @Test
    fun onlyAProtocolAcknowledgementCanContinue() {
        fun result(body: String, status: Int = 200, type: ContentType? = ContentType.Application.Json) =
            WalletPresentFunctionality2.directPostResult(status, type, body)

        assertEquals(true, result("{}").transmissionSuccess)
        val uri = "https://verifier.example/complete?code=private%2Bstate"
        val reply = """{"redirect_uri":"$uri","extension":true}"""
        val ack = result(reply, type = ContentType.parse("application/json; charset=utf-8"))
        assertEquals(true, ack.transmissionSuccess)
        assertEquals(uri, ack.redirectTo)
        assertEquals(false, ack.toString().contains("private"))
        for (continuation in listOf("app:done", "my.wallet://return/path", "https://[::1]/done?value=%24%26")) {
            assertEquals(continuation, result("""{"redirect_uri":"$continuation"}""").redirectTo)
        }
        for (continuation in listOf("https://example.org:99999", "https://example.org/%zz", "app://[broken", "app:done#one#two", "https://user@example.org", "https://example.org/a b")) {
            val invalid = result("""{"redirect_uri":"$continuation"}""")
            assertEquals(false, invalid.transmissionSuccess, continuation)
            assertNull(invalid.redirectTo)
        }
        for (invalid in listOf(
            result(""), result("upstream failure"), result("[]"), result(reply, 204), result(reply, 400),
            result(reply, type = null), result(reply, type = ContentType.Text.Plain),
            result("""{"redirect_uri":1}"""), result("""{"redirect_uri":"/relative"}"""),
            result("""{"redirect_uri":"javascript:alert(1)"}"""), result("""{"redirect_uri":"https://"}"""),
            result("""{"redirect_uri":"$uri","redirect_uri":"app:other"}"""),
        )) {
            assertEquals(false, invalid.transmissionSuccess)
            assertNull(invalid.redirectTo)
        }
        assertEquals(400, result("upstream failure", 400).httpStatus)
    }
}
