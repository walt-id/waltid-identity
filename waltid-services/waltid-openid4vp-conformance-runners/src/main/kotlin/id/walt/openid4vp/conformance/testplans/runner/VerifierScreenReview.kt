package id.walt.openid4vp.conformance.testplans.runner

import id.walt.openid4vp.conformance.testplans.http.ConformanceInterface
import id.walt.openid4vp.conformance.testplans.httpdata.TestLogEntry
import id.walt.openid4vp.conformance.testplans.httpdata.TestRunInfo
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.security.MessageDigest
import java.util.Base64
import kotlin.time.Duration.Companion.seconds

/**
 * Optional, local-only handoff. The capture service returns a digest, never a verdict.
 * Only the operator can attach the private image. The suite remains authoritative.
 */
internal class VerifierScreenReview(
    private val seconds: Int,
    private val capture: suspend (String) -> String?,
) {
    class Outcome(val info: TestRunInfo, val matched: Boolean)

    suspend fun await(
        suite: ConformanceInterface,
        module: String,
        prompt: TestLogEntry,
        testId: String,
        sessionId: String,
        presentationId: String,
        queryId: String,
        samePresentation: suspend () -> Boolean,
    ): Outcome? {
        if (prompt.testId != testId || prompt.src != SOURCE || prompt.result != "REVIEW" ||
            !prompt.isPendingUpload || prompt.id.isNullOrBlank() || prompt.upload.isNullOrBlank()
        ) return null
        val binding = listOf(testId, module, sessionId, presentationId, queryId, prompt.id, prompt.upload)
        if (binding.any { it.isBlank() || '\n' in it || '\r' in it }) return null
        var terminal: TestRunInfo? = null
        try {
            val digest = withTimeoutOrNull(35.seconds) { capture(binding.joinToString("\n")) } ?: return null
            if (!digest.matches(HEX)) return null
            // The operator's window begins after capture. Allow a short final poll for a concurrent attachment.
            return withTimeoutOrNull((seconds + 5).seconds) {
                repeat(seconds + 3) { poll ->
                    if (poll > 0) delay(1.seconds)
                    val info = suite.getTestRunInfo(testId)
                    if (info.id != testId || info.testId != testId || info.testName != module) return@withTimeoutOrNull null
                    if (info.status in ConformanceInterface.TERMINAL_STATUSES) {
                        terminal = info
                        val matched = info.status == "FINISHED" && matches(suite.getTestLog(testId), prompt, digest) &&
                            samePresentation()
                        return@withTimeoutOrNull Outcome(info, matched)
                    }
                }
                null
            } ?: terminal?.let { Outcome(it, false) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Neither portal diagnostics nor suite log contents belong in the public report.
            return terminal?.let { Outcome(it, false) }
        }
    }

    private fun matches(log: List<TestLogEntry>, prompt: TestLogEntry, digest: String): Boolean {
        // Stock 5.3.4 removes "upload" when the image is attached. The log entry ID stays stable.
        val entry = log.singleOrNull { it.src == SOURCE } ?: return false
        if (entry.id != prompt.id || entry.testId != prompt.testId || entry.upload != null ||
            entry.imageNoLongerRequired || entry.result != "REVIEW" || log.any { it.isPendingUpload }
        ) return false
        val image = entry.img?.takeIf { it.startsWith(PNG) } ?: return false
        val bytes = Base64.getDecoder().decode(image.removePrefix(PNG))
        return MessageDigest.getInstance("SHA-256").digest(bytes).toHexString() == digest
    }

    companion object {
        private const val SOURCE = "ExpectVerifierSuccessfulVerificationPage"
        private const val PNG = "data:image/png;base64,"
        private val HEX = Regex("[a-f0-9]{64}")

        fun local(host: String, port: Int, env: Map<String, String> = System.getenv()): VerifierScreenReview? {
            if (host !in setOf("localhost", "127.0.0.1") || port != 8443) return null
            val seconds = env["CONFORMANCE_VERIFIER_SCREEN_WAIT_SECONDS"]?.toIntOrNull() ?: return null
            val token = env["CONFORMANCE_VERIFIER_SCREEN_TOKEN"] ?: return null
            if (seconds !in 1..90 || !token.matches(HEX)) return null
            return VerifierScreenReview(seconds) { binding ->
                HttpClient(CIO) { followRedirects = false }.use { client ->
                    val response = client.post("http://127.0.0.1:3107/local-capture") {
                        header("X-Capture-Token", token)
                        setBody(binding)
                    }
                    if (response.status == HttpStatusCode.OK) response.bodyAsText() else null
                }
            }
        }
    }
}
