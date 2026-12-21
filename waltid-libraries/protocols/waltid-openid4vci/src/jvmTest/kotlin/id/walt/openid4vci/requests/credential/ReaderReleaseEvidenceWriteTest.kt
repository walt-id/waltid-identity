package id.walt.openid4vci.requests.credential

import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.keys.EcCurve
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeySpec
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.openid4vci.CredentialFormat
import id.walt.openid4vci.DefaultClient
import id.walt.openid4vci.attestation.AttestationStatusPolicy
import id.walt.openid4vci.attestation.AttestationStatusReference
import id.walt.openid4vci.attestation.VerifiedAttestationLifetime
import id.walt.openid4vci.attestation.VerifiedAttestationStatus
import id.walt.openid4vci.clientauth.attestation.VerifiedClientAttestation
import id.walt.openid4vci.metadata.issuer.CredentialConfiguration
import id.walt.openid4vci.proofs.VerifiedCredentialBinding
import id.walt.openid4vci.proofs.VerifiedJwtProof
import id.walt.openid4vci.proofs.attestation.VerifiedKeyAttestation
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * This release line reads the WAL-1808 evidence fields but must not write them: a v1.3.2 replica sharing the store
 * decodes accepted requests strictly and would reject the session on an unknown property.
 */
class ReaderReleaseEvidenceWriteTest {
    private val crypto2Runtime = CryptoRuntime(defaultSoftwareKeyProviders())

    @Test
    fun `a fully populated accepted request stores only the evidence fields v1_3_2 reads`() = runBlocking {
        val lifetime = VerifiedAttestationLifetime(issuedAt = 1, expiresAt = 2, clockSkewSeconds = 60)
        val status = VerifiedAttestationStatus(
            5, AttestationStatusPolicy(), AttestationStatusReference("https://wallet.example/status", 3),
        )
        val holder = p256Key("holder")
        val keyAttestation = VerifiedKeyAttestation(
            jwt = "", header = buildJsonObject {}, payload = buildJsonObject { put("key_storage", "iso_18045_high") },
            attesterKey = p256Key("attester"), attestedKeys = listOf(holder), lifetime = lifetime, status = status,
        )
        val proof = VerifiedJwtProof("", "ES256", buildJsonObject {}, buildJsonObject {}, holder, null, null, null, keyAttestation)
        val clientAttestation = VerifiedClientAttestation("client", buildJsonObject { put("kty", "EC") }, lifetime, status)

        val accepted = DefaultCredentialRequest(
            client = DefaultClient("client", emptyList(), emptySet(), emptySet()),
            credentialIdentifier = "credential", credentialConfigurationId = null, proofs = null,
            credentialResponseEncryption = null, accessTokenClientId = "client",
        ).accept(
            credentialIdentifier = "credential",
            credentialConfigurationId = "identity",
            configuration = CredentialConfiguration(CredentialFormat.SD_JWT_VC, vct = "https://example.com/type"),
            bindings = listOf(VerifiedCredentialBinding(holder, proofIndexes = setOf(0))),
            proofs = listOf(proof),
            clientAttestation = clientAttestation,
            clientAttestationRequired = true,
        )
        val stored = Json.encodeToJsonElement(accepted).jsonObject

        val storedKeyAttestation = stored.getValue("proofs").jsonArray.single().jsonObject.getValue("keyAttestation").jsonObject
        assertEquals(setOf("lifetime", "attestedKeyThumbprints", "status"), storedKeyAttestation.keys)
        assertEquals(setOf("subject", "confirmationJwk", "lifetime", "status"), stored.getValue("clientAttestation").jsonObject.keys)
        assertEquals(V1_3_2_STATUS_KEYS, (storedKeyAttestation.getValue("status") as JsonObject).keys)
    }

    private suspend fun p256Key(id: String) = crypto2Runtime.generateSoftwareKey(
        GenerateSoftwareKeyRequest(KeyId(id), KeySpec.Ec(EcCurve.P256), setOf(KeyUsage.SIGN, KeyUsage.VERIFY))
    )

    private companion object {
        val V1_3_2_STATUS_KEYS = setOf("capturedAt", "policy", "reference")
    }
}
