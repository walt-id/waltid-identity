package id.walt.openid4vp.conformance.report

import id.walt.openid4vp.conformance.testplans.httpdata.TestLogEntry
import kotlinx.serialization.Serializable
import java.security.MessageDigest

/** Bounded findings and completion evidence from /api/log, checked separately against /api/info. */
@Serializable
internal data class TerminalLog(
    val testId: String,
    val entries: Int = 0,
    val conditions: Map<String, Map<String, Int>> = emptyMap(),
    val error: String? = null,
    val sourceSha256: String? = null,
    val testModuleResult: String? = null,
) {
    fun matches(id: String): Boolean = testId == id && error == null && entries > 0 &&
        conditions.values.sumOf { it.values.sumOf(Int::toLong) } == entries.toLong() &&
        conditions.values.all { counts -> counts.values.all { it > 0 } }

    fun matchesTerminal(id: String, testName: String, suiteStatus: String?, suiteResult: String?): Boolean {
        if (!matches(id)) return false
        val finished = conditions.values.sumOf { it["FINISHED"]?.toLong() ?: 0L }
        return when (suiteStatus) {
            "FINISHED" -> finished == 1L && conditions.values.none { "INTERRUPTED" in it } &&
                sourceSha256 != null && sourceSha256 == sourceDigest(testName) &&
                testModuleResult in verdicts && testModuleResult == suiteResult
            // stop() can expose INTERRUPTED before it logs the interruption.
            "INTERRUPTED" -> finished == 0L && sourceSha256 == null && testModuleResult == null
            else -> false
        }
    }

    companion object {
        // The suite allows arbitrary log sources. Retain only known 5.3.4 checks relevant to
        // these journeys, and count all other entries without disclosing their source or text.
        private val sources = setOf(
            "ExpectRedirectUriErrorPage", "ExpectInvalidRequestObjectSignatureErrorPage",
            "ExpectInvalidRequestObjectTypErrorPage", "ExpectUnknownTransactionDataTypeErrorPage",
            "ExpectUnsatisfiableDcqlQueryErrorPage", "ExpectVerifierRejectedPresentationPage",
            "ExpectVerifierSuccessfulVerificationPage", "EnsureHttpStatusCodeIs200", "EnsureHttpStatusCodeIs4xx",
            "ValidateDirectPostResponse", "ValidateDirectPostResponseRedirectUriWhenPresent",
            "VP1FinalEnsureDirectPostResponseHasRedirectUriForHaip", "EnsureVerifierFetchedRevocationList",
            "EnsureRevocationListRequestAcceptedServedMediaType", "EnsureIncomingTls13",
            "EnsureIncomingTls12WithSecureCipherOrTls13", "EnsureIncomingTls12WithBCP195SecureCipherOrTls13",
            "ExtractAuthorizationEndpointResponse", "ExtractAuthorizationEndpointResponseFromFormBody",
            "DecryptResponse", "EnsureAuthorizationEndpointErrorIsAccessDenied", "EnsureInvalidRequestError",
            "VCIValidateCredentialRequestStructure", "VCIValidateCredentialRequestJwtProof",
            "VCIEnsureProofKeysAreDistinct", "VCIReverseCredentialIssuanceOrder",
            "VCIValidateDeferredCredentialRequest", "VCICreateCredentialEndpointResponse",
        )
        private val results = setOf("SUCCESS", "FAILURE", "WARNING", "REVIEW", "INFO", "FINISHED", "INTERRUPTED")
        private val verdicts = setOf("PASSED", "FAILED", "WARNING", "REVIEW", "SKIPPED")
        private val moduleName = Regex("[A-Za-z0-9_-]{1,128}")

        private fun sourceDigest(source: String): String? = source.takeIf(moduleName::matches)?.let {
            MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).toHexString()
        }

        fun summarize(testId: String, log: List<TestLogEntry>?): TerminalLog {
            if (log == null) return TerminalLog(testId, error = "Terminal suite log unavailable")
            if (log.isEmpty()) return TerminalLog(testId, error = "Empty terminal suite log")
            if (log.any { it.testId != testId }) {
                return TerminalLog(testId, error = "Terminal suite log has a missing or mismatched test ID")
            }
            val counts = log.groupBy { it.src?.substringAfterLast('.')?.takeIf(sources::contains) ?: "OTHER" }
                .mapValues { (_, rows) ->
                    rows.groupingBy { it.result?.takeIf(results::contains) ?: "OTHER" }.eachCount()
                }
            // The suite writes this before final environment and cleanup entries, not necessarily last.
            val marker = log.singleOrNull { it.result == "FINISHED" }
            return TerminalLog(testId, log.size, counts,
                sourceSha256 = marker?.src?.let(::sourceDigest),
                testModuleResult = marker?.testModuleResult?.takeIf(verdicts::contains))
        }
    }
}
