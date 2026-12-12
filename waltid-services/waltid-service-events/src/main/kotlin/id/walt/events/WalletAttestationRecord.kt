package id.walt.events

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonIgnoreUnknownKeys

/**
 * The wallet attestations an issuer accepted for a request, reduced for audit and risk consumers. Rejected
 * attestations are never recorded.
 *
 * Holds no attestation JWTs, keys, key thumbprints or certificates. The status reference identifies one wallet
 * instance; it is included so consumers can re-check revocation.
 *
 * Stored with the event, so every record type ignores fields that a later version adds.
 */
@OptIn(ExperimentalSerializationApi::class)
@JsonIgnoreUnknownKeys
@Serializable
data class WalletAttestationRecord(
    /** The wallet instance attestation (WIA) bound to the access token. */
    val clientAttestation: ClientAttestationRecord? = null,
    /** The key attestations of the credential request's proofs, each once. */
    val keyAttestations: List<KeyAttestationRecord>? = null,
)

@OptIn(ExperimentalSerializationApi::class)
@JsonIgnoreUnknownKeys
@Serializable
data class ClientAttestationRecord(
    /** The `sub` claim: the OAuth client id the wallet authenticated as. */
    val clientId: String,
    /** The `iss` claim: the wallet provider that signed the attestation. */
    val issuer: String? = null,
    val issuedAt: Long? = null,
    val expiresAt: Long? = null,
    val status: AttestationStatusRecord? = null,
    val trust: AttestationTrustRecord? = null,
)

@OptIn(ExperimentalSerializationApi::class)
@JsonIgnoreUnknownKeys
@Serializable
data class KeyAttestationRecord(
    /** The `iss` claim: the wallet provider that signed the attestation. */
    val issuer: String? = null,
    val issuedAt: Long? = null,
    val expiresAt: Long? = null,
    val keyStorage: List<String>? = null,
    val userAuthentication: List<String>? = null,
    val certification: String? = null,
    val attestedKeyCount: Int,
    val status: AttestationStatusRecord? = null,
    val trust: AttestationTrustRecord? = null,
)

/** A Token Status List reference: the list `uri` and the instance's `index` in it. */
@OptIn(ExperimentalSerializationApi::class)
@JsonIgnoreUnknownKeys
@Serializable
data class AttestationStatusRecord(
    val uri: String,
    val index: Int,
)

/**
 * The trust-list entry that admitted the attestation signer. Absent when a configured key or trust anchor
 * admitted it without a trust registry.
 */
@OptIn(ExperimentalSerializationApi::class)
@JsonIgnoreUnknownKeys
@Serializable
data class AttestationTrustRecord(
    val decision: String,
    val sourceId: String? = null,
    val sourceFamily: String? = null,
    val sourceAuthenticity: String? = null,
    val entityId: String? = null,
    val entityName: String? = null,
    val entityType: String? = null,
    val serviceId: String? = null,
)
