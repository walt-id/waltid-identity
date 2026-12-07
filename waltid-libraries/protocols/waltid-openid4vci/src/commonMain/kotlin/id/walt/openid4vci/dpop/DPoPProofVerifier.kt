package id.walt.openid4vci.dpop

import kotlin.jvm.JvmOverloads

/**
 * Inputs needed to verify one RFC 9449 DPoP proof. [targetUri] must come from
 * trusted server configuration, not from a client-controlled forwarding header.
 */
data class DPoPProofVerificationRequest(
    val proofJwt: String,
    val method: String,
    val targetUri: String,
    val accessToken: String? = null,
    /** The verified access token's cnf.jkt, checked before recording a protected-resource proof. */
    val expectedJwkThumbprint: String?,
) {
    // Keep the published constructor and copy overloads, including Kotlin's default-argument bridges.
    @JvmOverloads
    constructor(proofJwt: String, method: String, targetUri: String, accessToken: String? = null) :
        this(proofJwt, method, targetUri, accessToken, null)

    fun copy(
        proofJwt: String = this.proofJwt,
        method: String = this.method,
        targetUri: String = this.targetUri,
        accessToken: String? = this.accessToken,
    ): DPoPProofVerificationRequest = copy(proofJwt, method, targetUri, accessToken, expectedJwkThumbprint)
}

internal class DPoPKeyBindingException : IllegalArgumentException("Invalid DPoP key binding")

data class VerifiedDPoPProof(
    val jwkThumbprint: String,
)

/** Verifies possession of the DPoP key used to protect an OAuth request. */
fun interface DPoPProofVerifier {
    suspend fun verify(request: DPoPProofVerificationRequest): VerifiedDPoPProof
}
