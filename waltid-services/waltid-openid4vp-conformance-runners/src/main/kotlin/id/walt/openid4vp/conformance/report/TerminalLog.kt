package id.walt.openid4vp.conformance.report

import id.walt.openid4vp.conformance.testplans.httpdata.TestLogEntry
import kotlinx.serialization.Serializable

/** Counts from a complete /api/log response, independent of the verdict from /api/info. */
@Serializable
internal data class TerminalLog(
    val testId: String,
    val entries: Int = 0,
    val conditions: Map<String, Map<String, Int>> = emptyMap(),
    val error: String? = null,
) {
    fun matches(id: String): Boolean = testId == id && error == null && entries > 0 &&
        conditions.values.sumOf { it.values.sum() } == entries &&
        conditions.values.all { counts -> counts.values.all { it > 0 } }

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
        private val severities = setOf("SUCCESS", "FAILURE", "WARNING", "REVIEW", "INFO")

        fun summarize(testId: String, log: List<TestLogEntry>?): TerminalLog {
            if (log == null) return TerminalLog(testId, error = "Terminal suite log unavailable")
            if (log.isEmpty()) return TerminalLog(testId, error = "Empty terminal suite log")
            if (log.any { it.testId != testId }) {
                return TerminalLog(testId, error = "Terminal suite log has a missing or mismatched test ID")
            }
            val counts = log.groupBy { it.src?.substringAfterLast('.')?.takeIf(sources::contains) ?: "OTHER" }
                .mapValues { (_, rows) ->
                    rows.groupingBy { it.result?.takeIf(severities::contains) ?: "OTHER" }.eachCount()
                }
            return TerminalLog(testId, log.size, counts)
        }
    }
}
