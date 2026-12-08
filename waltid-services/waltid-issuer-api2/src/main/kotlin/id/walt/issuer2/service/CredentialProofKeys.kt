package id.walt.issuer2.service

import id.walt.crypto2.jose.Jwk
import id.walt.crypto2.keys.EncodedKey
import id.walt.crypto2.serialization.BinaryData
import id.walt.issuer2.domain.IssuanceRequest
import id.walt.openid4vci.errors.CredentialError
import id.walt.openid4vci.errors.CredentialErrorCodes
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject

internal suspend fun JsonObject.thumbprint(): String =
    Jwk.sha256Thumbprint(EncodedKey.Jwk(BinaryData(toString().encodeToByteArray()), privateMaterial = false))

internal suspend fun validateExpectedCredentialProofKeys(
    publicKeys: List<JsonObject>,
    issuanceRequest: IssuanceRequest,
): CredentialError? {
    val expectedJwks = issuanceRequest.expectedCredentialProofKeyJwks ?: return null
    return try {
        val presentedThumbprints = publicKeys.map { it.thumbprint() }
        val expectedThumbprints = expectedJwks.map { it.thumbprint() }
        val matches = if (expectedThumbprints.size == 1) {
            presentedThumbprints.isNotEmpty() && presentedThumbprints.all { it == expectedThumbprints.single() }
        } else {
            presentedThumbprints == expectedThumbprints
        }
        if (matches) null else CredentialError(
            CredentialErrorCodes.INVALID_PROOF, "Credential proof key does not match the issuance session",
        )
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        CredentialError(CredentialErrorCodes.INVALID_PROOF, "Credential proof key could not be compared")
    }
}
