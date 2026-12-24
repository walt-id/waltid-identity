package id.waltid.openid4vp.wallet

import io.ktor.http.ContentType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WalletPresentResponseTest {
    @Test
    fun redirectsRemainUnconfirmedWhetherOrNotTheTransportExposesTheStatus() {
        for ((code, expected) in listOf(0 to null, 307 to 307, 308 to 308)) {
            val response = WalletPresentFunctionality2.directPostResult(code, ContentType.Application.Json, "{}")
            val unreadable = WalletPresentFunctionality2.directPostResult(code)
            for (result in listOf(response, unreadable)) {
                assertEquals(expected, result.httpStatus)
                assertEquals(false, result.transmissionSuccess)
                assertNull(result.redirectTo)
            }
        }
    }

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
        val validContinuations = listOf(
            "app:done", "my.wallet://return/path", "my.wallet:/return#done",
            "https://[::1]/done?value=%24%26", "https://%65xample.org#done",
        )
        for (continuation in validContinuations) {
            assertEquals(continuation, result("""{"redirect_uri":"$continuation"}""").redirectTo)
        }
        val invalidContinuations = listOf(
            "https://example.org:99999", "https://example.org/%zz", "app://[broken", "app:done#one#two",
            "https://user@example.org", "https://example.org/a b", "https://%2F/return", "https://%00/return",
            "https://%C0/return",
        )
        for (continuation in invalidContinuations) {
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
