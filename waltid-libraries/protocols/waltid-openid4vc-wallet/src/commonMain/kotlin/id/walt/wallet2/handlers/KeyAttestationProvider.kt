package id.walt.wallet2.handlers

import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.Jwk
import id.walt.crypto2.keys.EncodedKey
import id.walt.crypto2.keys.Key
import id.walt.crypto2.keys.toPublicJwk
import id.walt.crypto2.serialization.BinaryData
import id.walt.openid4vci.metadata.issuer.KeyAttestationsRequired
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.encodeToString
import kotlin.time.Clock

/** A wallet-provider service, separate from the credential holder's proof-signing key. */
interface KeyAttestationProvider {
    /** Public verification capability for the JWT returned by [attest]. Issuer trust is independent. */
    val verificationKey: Key

    /** The provider must only assert properties it can substantiate for `request.proofKey`. */
    suspend fun attest(request: KeyAttestationRequest): String
}

/**
 * Inputs for one signed key attestation. A nonce retry or signing retry can request new evidence.
 *
 * @constructor Describe the public proof key and the issuer requirements the provider must satisfy.
 */
data class KeyAttestationRequest(
    /** Exact credential issuer identifier, including any tenant path. */
    val credentialIssuer: String,
    /** Public JWK to attest. Verify control and requested properties independently. */
    val proofKey: EncodedKey.Jwk,
    /** Fresh issuer challenge for this proof, when required. */
    val nonce: String?,
    /** Issuer constraints. Reject requests for assurances the provider cannot establish. */
    val requirements: KeyAttestationsRequired,
    /** Wallet OAuth client id. The provider stores it as the unit subject, not the issuer URL. */
    val clientId: String? = null,
)

internal const val WALLET_PROVIDER_REQUIRED_RECOVERY =
    "This issuer requires Wallet Provider attestation. Set up a wallet with a compatible Wallet Provider, then request a new offer."

internal class WalletProviderRequiredException(
    message: String = "No key-attestation provider is configured for this credential issuer",
) : IllegalArgumentException(message)

internal suspend fun keyAttestationForProof(
    provider: KeyAttestationProvider?,
    requirements: KeyAttestationsRequired?,
    proofKey: Key,
    credentialIssuer: String,
    nonce: String?,
    acceptedAlgorithms: Set<String>?,
    clientId: String? = null,
): String? = requirements?.let { required ->
    val attester = provider ?: throw WalletProviderRequiredException(
        "Issuer requires key attestation but no wallet-provider service is configured",
    )
    val publicKey = requireNotNull(proofKey.capabilities.publicKeyExporter) {
        "Credential proof key cannot export public material for attestation"
    }.exportPublicKey().toPublicJwk(proofKey.spec)
    attester.validatedAttestation(
        KeyAttestationRequest(credentialIssuer, publicKey, nonce, required, clientId), acceptedAlgorithms,
    )
}

/** Validate the provider's signed answer before embedding it in a credential proof. */
internal suspend fun KeyAttestationProvider.validatedAttestation(
    request: KeyAttestationRequest, acceptedAlgorithms: Set<String>? = null,
): String {
    val jwt = attest(request)
    val decoded = CompactJws.decodeUnverified(jwt)
    require(acceptedAlgorithms == null || decoded.algorithm.identifier in acceptedAlgorithms) {
        "Issuer does not support the key-attestation algorithm"
    }
    require(decoded.protectedHeader["typ"]?.jsonPrimitive?.content == "key-attestation+jwt") {
        "Key attestation has an invalid JWT type"
    }
    val verified = CompactJws.verify(jwt, verificationKey, decoded.algorithm)
    decoded.protectedHeader["jwk"]?.let { headerKey ->
        val declaredKey = headerKey as? JsonObject
            ?: throw IllegalArgumentException("Key attestation header JWK must be an object")
        val verificationPublicKey = requireNotNull(verificationKey.capabilities.publicKeyExporter) {
            "Attester verification key cannot be compared with the JWT header"
        }.exportPublicKey().toPublicJwk(verificationKey.spec)
        require(publicJwkThumbprint(declaredKey) == Jwk.sha256Thumbprint(verificationPublicKey)) {
            "Key attestation header does not identify the configured attester"
        }
    }
    val payload = Json.parseToJsonElement(verified.payload.decodeToString()) as? JsonObject
        ?: throw IllegalArgumentException("Key attestation payload must be a JSON object")
    val now = Clock.System.now().toEpochMilliseconds() / 1000
    val issuedAt = payload["iat"]?.jsonPrimitive?.content?.toLongOrNull()
        ?: throw IllegalArgumentException("Key attestation is missing iat")
    val expiresAt = payload["exp"]?.jsonPrimitive?.content?.toLongOrNull()
        ?: throw IllegalArgumentException("Key attestation is missing exp for JWT proof")
    require(payload["iat"]?.jsonPrimitive?.isString == false && payload["exp"]?.jsonPrimitive?.isString == false) {
        "Key attestation iat and exp must be numbers"
    }
    require(issuedAt <= now + 60 && expiresAt > now && expiresAt > issuedAt) {
        "Key attestation is not currently valid"
    }
    val nonce = payload["nonce"]?.let { claim ->
        require(claim is JsonPrimitive && claim.isString) { "Key attestation nonce must be a string" }
        claim.content
    }
    if (request.nonce != null) {
        require(nonce == request.nonce) {
            "Key attestation nonce does not match the issuer nonce"
        }
    }
    val attestedKeys = payload["attested_keys"] as? JsonArray
        ?: throw IllegalArgumentException("Key attestation is missing attested_keys")
    require(attestedKeys.isNotEmpty()) { "Key attestation has no attested keys" }
    val attestedThumbprints = attestedKeys.map { element ->
        publicJwkThumbprint(element as? JsonObject
            ?: throw IllegalArgumentException("Key attestation must contain only public JWKs"))
    }
    val proofThumbprint = Jwk.sha256Thumbprint(request.proofKey)
    require(proofThumbprint in attestedThumbprints) { "Key attestation does not contain the credential proof key" }
    requireMatchesRequirement(payload, "key_storage", request.requirements.keyStorage)
    requireMatchesRequirement(payload, "user_authentication", request.requirements.userAuthentication)
    return jwt
}

private suspend fun publicJwkThumbprint(jwk: JsonObject): String {
    require(!Jwk.containsPrivateMaterial(jwk)) { "Key attestation must contain only public JWKs" }
    val encoded = EncodedKey.Jwk(
        BinaryData(Json.encodeToString(JsonObject.serializer(), jwk).encodeToByteArray()),
        privateMaterial = false,
    )
    Jwk.metadata(encoded)
    return Jwk.sha256Thumbprint(encoded)
}

private fun requireMatchesRequirement(payload: JsonObject, claim: String, accepted: Set<String>?) {
    val values = payload[claim]?.let { element ->
        val array = element as? JsonArray
            ?: throw IllegalArgumentException("Key attestation $claim must be an array of strings")
        require(array.isNotEmpty() && array.all { it is JsonPrimitive && it.isString && it.content.isNotEmpty() }) {
            "Key attestation $claim must be a nonempty array of strings"
        }
        array.map { it.jsonPrimitive.content }
    }
    if (accepted == null) return
    require(values != null && values.any { it in accepted }) {
        "Key attestation does not meet the issuer's $claim requirement"
    }
}
