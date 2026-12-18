package id.walt.trust.fetcher

import io.github.oshai.kotlinlogging.KotlinLogging
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** WAL-1807: a failed fetch logs nothing of a source URL's credentials or query, at any level. */
class SourceFetcherLoggingTest {

    @Test
    @ResourceLock(Resources.SYSTEM_ERR)
    fun `an unexpected fetch failure logs no credentials or query values, even at DEBUG`() {
        assertTrue(
            KotlinLogging.logger("id.walt.trust.fetcher.SourceFetcher").isDebugEnabled(),
            "simplelogger.properties of jvmTest enables DEBUG for the fetcher"
        )
        val url = "https://reader:PASSWORD-1@cdn.example.org/tl.xml?sig=SIGNATURE-1&token=TOKEN-1"
        val timeout = IllegalStateException(
            "Request timeout has expired [url=$url, request_timeout=30000 ms]",
            IllegalStateException("Socket timeout has expired [url=$url, socket_timeout=30000 ms]")
        )

        val (result, output) = captureStdErr { SourceFetcher.unexpectedFailure(SourceUrlRedaction.describe(url), timeout) }

        assertTrue("Failed to fetch trust source from https://cdn.example.org/tl.xml" in output, output)
        listOf("PASSWORD-1", "SIGNATURE-1", "TOKEN-1", "reader:").forEach { secret ->
            assertFalse(secret in output, "The log names $secret:\n$output")
            assertFalse(secret in result.error.orEmpty(), "The error names $secret: ${result.error}")
        }
    }

    /** slf4j-simple writes to the current [System.err], so this sees everything logged at any level. */
    private fun <T> captureStdErr(block: () -> T): Pair<T, String> {
        val original = System.err
        val buffer = ByteArrayOutputStream()
        System.setErr(PrintStream(buffer, true, Charsets.UTF_8))
        try {
            val value = block()
            System.err.flush()
            return value to buffer.toString(Charsets.UTF_8)
        } finally {
            System.setErr(original)
        }
    }
}
