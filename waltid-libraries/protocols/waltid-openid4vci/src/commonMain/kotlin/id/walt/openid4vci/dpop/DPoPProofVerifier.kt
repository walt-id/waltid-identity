package id.walt.openid4vci.dpop

import kotlin.jvm.JvmOverloads

/**
 * Inputs needed to verify one RFC 9449 DPoP proof. [targetUri] must come from
 * trusted server configuration, not from a client-controlled forwarding header.
 */
data class DPoPProofVerificationRequest @JvmOverloads constructor(
    val proofJwt: String,
    val method: String,
    val targetUri: String,
    val accessToken: String? = null,
    /** The verified access token's cnf.jkt, checked before recording a protected-resource proof. */
    val expectedJwkThumbprint: String? = null,
)

internal class DPoPKeyBindingException : IllegalArgumentException("Invalid DPoP key binding")

data class VerifiedDPoPProof(
    val jwkThumbprint: String,
)

/** Verifies possession of the DPoP key used to protect an OAuth request. */
fun interface DPoPProofVerifier {
    suspend fun verify(request: DPoPProofVerificationRequest): VerifiedDPoPProof
}
