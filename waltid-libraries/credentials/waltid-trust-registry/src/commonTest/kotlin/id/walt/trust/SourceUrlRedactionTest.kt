package id.walt.trust

import id.walt.trust.fetcher.SourceUrlRedaction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** WAL-1807: trust source URLs reach logs and stored errors without what can carry a credential. */
class SourceUrlRedactionTest {

    @Test
    fun describeKeepsTheDestinationAndDropsQueryUserAndFragment() {
        assertEquals(
            "https://lists.example.org:8443/tl/at.xml?…",
            SourceUrlRedaction.describe("https://reader:s3cret@lists.example.org:8443/tl/at.xml?X-Amz-Signature=abc&X-Amz-Credential=key#top")
        )
        assertEquals("https://lists.example.org/tl/at.xml", SourceUrlRedaction.describe("https://lists.example.org/tl/at.xml"))
        assertEquals("http://[::1]:8080/list.json", SourceUrlRedaction.describe("http://[::1]:8080/list.json#fragment"))
        assertEquals(SourceUrlRedaction.NOT_A_URL, SourceUrlRedaction.describe("lists.example.org/tl.xml?sig=abc"))
    }

    @Test
    fun redactUrlsInRemovesEverySignedQueryFromAMessage() {
        val message = "Request timeout has expired [url=https://cdn.example.org/tl.xml?sig=SECRET,part2, request_timeout=30000 ms]. " +
            "Redirected from http://user:PASSWORD@origin.example.org/tl.xml?token=SECRET2."

        val redacted = SourceUrlRedaction.redactUrlsIn(message)

        listOf("SECRET", "PASSWORD", "part2", "user").forEach { assertFalse(it in redacted, "'$it' left in: $redacted") }
        assertEquals(
            "Request timeout has expired [url=https://cdn.example.org/tl.xml?…, request_timeout=30000 ms]. " +
                "Redirected from http://origin.example.org/tl.xml?….",
            redacted
        )
    }

    @Test
    fun redactUrlsInLeavesTextWithoutUrlsAlone() {
        val text = "HTTP 404: Not Found"
        assertEquals(text, SourceUrlRedaction.redactUrlsIn(text))
    }
}
