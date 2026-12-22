package id.walt.policies2.vc.policies

import id.walt.credentials.formats.DigitalCredential
import id.walt.credentials.formats.MdocsCredential
import kotlinx.serialization.json.JsonElement

/** Provides trust established while verifying this credential's issuer. */
interface StatusSignerTrustPolicy {
    suspend fun verifyWithStatusSignerTrust(
        credential: DigitalCredential,
        context: PolicyExecutionContext,
        checkTokenStatus: Boolean = false,
        onVerifiedTrust: (VerifiedStatusSignerTrust) -> Unit,
    ): Result<JsonElement>
}

sealed class VerifiedStatusSignerTrust {
    internal class IssuingCa(val certificate: String) : VerifiedStatusSignerTrust()
    internal class PidProvider(val verifyRevocationChain: suspend (List<String>, String?) -> Boolean) : VerifiedStatusSignerTrust()
}

internal fun MdocsCredential.requireMatchingDocumentType(): String {
    val signedType = documentMso.docType
    require(document.docType == signedType && docType == signedType) { "Document and MSO types must agree" }
    return signedType
}
