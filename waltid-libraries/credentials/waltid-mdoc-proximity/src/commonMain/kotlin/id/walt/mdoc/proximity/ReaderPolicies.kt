package id.walt.mdoc.proximity

import id.walt.certificate.x509.X509Certificate
import id.walt.mdoc.objects.document.Document

/**
 * What happened to one policy for one presented document.
 */
enum class ReaderPolicyOutcome {
    /** The policy ran and accepted the document. */
    PASSED,
    /** The policy ran and rejected the document. */
    FAILED,
    /** The policy did not run because it is turned off or an earlier result made it unnecessary. */
    SKIPPED,
    /** The policy has nothing to check for this document. */
    NOT_APPLICABLE,
    /** The policy could not reach a decision, for example without a network connection. */
    UNAVAILABLE,
}

/**
 * Outcome of one policy. [detail] is a stable identifier or comma-separated list of identifiers.
 * It never contains certificate contents or disclosed values.
 */
data class ReaderPolicyResult(
    val docType: String,
    val policy: String,
    val outcome: ReaderPolicyOutcome,
    val detail: String? = null,
)

/**
 * A check supplied by the application. It runs only after every local check has passed and the
 * issuer path has reached a configured root, so it can safely follow references in the document.
 */
interface ReaderDocumentPolicy {
    val id: String

    /** Return the outcome. An exception other than cancellation is reported as unavailable. */
    suspend fun verify(document: Document, issuerRoot: X509Certificate): Decision

    data class Decision(val outcome: ReaderPolicyOutcome, val detail: String? = null)
}

/**
 * Checks an application can turn off. Issuer signature, data integrity, device authentication,
 * key authorization and age proofs always run and have no setting.
 */
class ReaderPolicies(
    /** Signer certificate rules for the document type: ISO for mDLs and ETSI for EU PIDs. */
    val certificateProfile: Boolean = true,
    /** Validity period of the signed document. */
    val documentValidity: Boolean = true,
    /** Agreement between the issuing country or state in the certificates and the document. */
    val issuerJurisdiction: Boolean = true,
    additional: List<ReaderDocumentPolicy> = emptyList(),
) {
    val additional: List<ReaderDocumentPolicy> = additional.toList()

    init {
        val ids = this.additional.map { it.id }
        require(ids.distinct().size == ids.size && ids.none { it.isBlank() || it in BUILT_IN }) {
            "Additional policies need distinct identifiers"
        }
    }

    companion object {
        const val CERTIFICATE_PROFILE: String = "mso_mdoc/certificate_profile"
        const val DOCUMENT_VALIDITY: String = "mso_mdoc/mso"
        const val ISSUER_JURISDICTION: String = "issuer_jurisdiction"
        const val CREDENTIAL_STATUS: String = "credential-status"
        private val BUILT_IN = setOf(CERTIFICATE_PROFILE, DOCUMENT_VALIDITY, ISSUER_JURISDICTION)
    }
}
