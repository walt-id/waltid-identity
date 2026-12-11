package id.walt.openid4vci.clientauth.attestation.verifier

import id.walt.crypto.keys.Key
import id.walt.openid4vci.attestation.AttestationStatusClaim
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject

class KeyBasedClientAttestationVerifier(
    private val trustedAttesterKeys: suspend (
        header: JsonObject,
        payload: JsonObject,
    ) -> List<Key>,
) : ClientAttestationVerifier {

    override suspend fun verifyAttestationJwt(
        jwt: String,
        header: JsonObject,
        payload: JsonObject,
    ): ClientAttestationVerificationResult {
        val trustedKeys = trustedAttesterKeys(header, payload)
        if (trustedKeys.isEmpty()) {
            return ClientAttestationVerificationResult.Rejected("Client attester is not trusted")
        }

        for (key in trustedKeys) {
            if (key.verifyJws(jwt).isSuccess) {
                if (!AttestationStatusClaim.CLIENT_ATTESTATION.presentIn(payload)) return ClientAttestationVerificationResult.Verified
                return try {
                    ClientAttestationVerificationResult.VerifiedWithSigner(key.getPublicKey().exportJWKObject())
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Preserve signature trust; the status validator treats unavailable trusted
                    // signer context as a retryable technical failure when a reference is supplied.
                    ClientAttestationVerificationResult.Verified
                }
            }
        }

        return ClientAttestationVerificationResult.Rejected("Client attestation signature is invalid")
    }
}
