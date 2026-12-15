package id.walt.openid4vci.attestation

import id.walt.openid4vci.clientauth.attestation.VerifiedClientAttestation
import id.walt.openid4vci.clientauth.attestation.verifiedClientAttestation
import id.walt.openid4vci.proofs.attestation.AcceptedKeyAttestation
import id.walt.openid4vci.proofs.VerifiedAttestationProof
import id.walt.openid4vci.proofs.attestation.VerifiedKeyAttestation
import id.walt.openid4vci.responses.credential.CredentialAttestationEvidence
import id.walt.openid4vci.responses.credential.attestationEvidence
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class AttestationEvidenceCompatibilityTest {
    private val lifetime = VerifiedAttestationLifetime(issuedAt = 1, expiresAt = 2, clockSkewSeconds = 60)

    @Test
    fun `an access token claim minted before the trust match still decodes`() {
        val claims = buildJsonObject {
            putJsonObject("walt_client_attestation") {
                put("subject", "wallet")
                putJsonObject("confirmationJwk") { put("kty", "EC") }
                putJsonObject("lifetime") { put("issuedAt", 1); put("expiresAt", 2); put("clockSkewSeconds", 60) }
            }
        }

        assertNull(assertNotNull(claims.verifiedClientAttestation()).trust)
    }

    @Test
    fun `the access token claim names the trust match only when a registry decided`() {
        val anchored = VerifiedClientAttestation("wallet", JsonObject(mapOf("kty" to JsonPrimitive("EC"))), lifetime)
        // Without a match the claim is unchanged, so instances without this field still decode it.
        assertFalse("trust" in Json.encodeToJsonElement(anchored).jsonObject)

        val trusted = anchored.copy(
            trust = AttestationTrustMatch("TRUSTED", sourceId = "wallet-provider-lote", entityId = "wallet-provider"),
        )
        val claims = JsonObject(mapOf("walt_client_attestation" to Json.encodeToJsonElement(trusted)))
        assertEquals(trusted, claims.verifiedClientAttestation())
    }

    @Test
    fun `a key attestation accepted before the assurances were captured still decodes`() {
        val stored = """{"lifetime":{"issuedAt":1,"expiresAt":2,"clockSkewSeconds":60},"attestedKeyThumbprints":["thumbprint"]}"""

        val decoded = Json.decodeFromString(AcceptedKeyAttestation.serializer(), stored)

        assertEquals(AcceptedKeyAttestation(lifetime, setOf("thumbprint")), decoded)
        assertNull(decoded.keyStorage)
        assertNull(decoded.trust)
    }

    @Test
    fun `fields added by a later version are ignored by the default Json`() {
        val laterTrust = """{"decision":"TRUSTED","entityId":"wallet-provider","laterField":1}"""
        val claims = Json.parseToJsonElement(
            """{"walt_client_attestation":{"subject":"wallet","confirmationJwk":{"kty":"EC"},""" +
                """"lifetime":{"issuedAt":1,"expiresAt":2,"clockSkewSeconds":60},"trust":$laterTrust,"laterField":true}}""",
        ).jsonObject
        val stored = """{"lifetime":{"issuedAt":1,"expiresAt":2,"clockSkewSeconds":60},""" +
            """"attestedKeyThumbprints":["thumbprint"],"trust":$laterTrust,"laterField":"x"}"""
        val trust = AttestationTrustMatch("TRUSTED", entityId = "wallet-provider")

        assertEquals(trust, assertNotNull(claims.verifiedClientAttestation()).trust)
        assertEquals(trust, Json.decodeFromString(AcceptedKeyAttestation.serializer(), stored).trust)
    }

    @Test
    fun `codes and nested evidence fields added by a later version still decode`() {
        val laterTrust = """{"decision":"TRUSTED_WITH_CONDITIONS","sourceFamily":"LATER_FAMILY",""" +
            """"sourceAuthenticity":"LATER_STATE","entityType":"LATER_ENTITY_TYPE"}"""
        val laterStatus = """{"capturedAt":5,"policy":{},"reference":{"uri":"https://wallet.example/status/1","index":3,"laterField":1},""" +
            """"laterField":2}"""
        val laterLifetime = """{"issuedAt":1,"expiresAt":2,"clockSkewSeconds":60,"laterField":3}"""
        val claims = Json.parseToJsonElement(
            """{"walt_client_attestation":{"subject":"wallet","confirmationJwk":{"kty":"EC"},"lifetime":$laterLifetime,""" +
                """"status":$laterStatus,"trust":$laterTrust}}""",
        ).jsonObject
        val stored = """{"lifetime":$laterLifetime,"attestedKeyThumbprints":["thumbprint"],"status":$laterStatus,"trust":$laterTrust}"""
        val trust = AttestationTrustMatch(
            "TRUSTED_WITH_CONDITIONS", sourceFamily = "LATER_FAMILY", sourceAuthenticity = "LATER_STATE", entityType = "LATER_ENTITY_TYPE",
        )
        val status = VerifiedAttestationStatus(5, AttestationStatusPolicy(), AttestationStatusReference("https://wallet.example/status/1", 3))

        val client = assertNotNull(claims.verifiedClientAttestation())
        assertEquals(trust, client.trust)
        assertEquals(status, client.status)
        assertEquals(lifetime, client.lifetime)
        val key = Json.decodeFromString(AcceptedKeyAttestation.serializer(), stored)
        assertEquals(AcceptedKeyAttestation(lifetime, setOf("thumbprint"), status = status, trust = trust), key)
    }

    @Test
    fun `evidence is absent without attestations and lists each key attestation once`() {
        val keyAttestation = AcceptedKeyAttestation(lifetime, setOf("thumbprint"), keyStorage = listOf("iso_18045_high"))

        assertNull(CredentialAttestationEvidence.of(null, emptyList()))
        assertEquals(
            listOf(keyAttestation),
            assertNotNull(CredentialAttestationEvidence.of(null, listOf(keyAttestation, keyAttestation.copy()))).keyAttestations,
        )
    }

    @Test
    fun `copies of one key attestation verified at different seconds are listed once`() {
        fun status(capturedAt: Long, index: Int) = VerifiedAttestationStatus(
            capturedAt = capturedAt, policy = AttestationStatusPolicy(),
            reference = AttestationStatusReference("https://wallet.example/status/1", index),
        )
        val first = AcceptedKeyAttestation(lifetime, setOf("thumbprint"), status = status(capturedAt = 10, index = 4))

        val evidence = CredentialAttestationEvidence.of(
            null,
            listOf(first, first.copy(status = status(capturedAt = 11, index = 4)), first.copy(status = status(capturedAt = 11, index = 5))),
        )

        assertEquals(listOf(first, first.copy(status = status(capturedAt = 11, index = 5))), assertNotNull(evidence).keyAttestations)
    }

    @Test
    fun `the report takes the assurances a verifier validated and never reads the raw payload`() = runTest {
        // Another proof verifier may pass unvalidated claims through; without validated values nothing is reported.
        val unvalidated = VerifiedKeyAttestation(
            jwt = "unused", header = JsonObject(emptyMap()),
            payload = Json.parseToJsonElement(
                """{"key_storage":[{"level":"high"},"iso_18045_high","",7],"user_authentication":"iso_18045_high","certification":7}""",
            ).jsonObject,
            attesterKey = generateTestP256Key("attester"), attestedKeys = emptyList(), lifetime = lifetime,
        )

        val reported = assertNotNull(attestationEvidence(null, listOf(VerifiedAttestationProof(unvalidated)))).keyAttestations.single()

        assertNull(reported.keyStorage)
        assertNull(reported.userAuthentication)
        assertNull(reported.certification)
        val validated = unvalidated.copy(keyStorage = listOf("iso_18045_high"), certification = "https://certification.example/wscd")
        val reportedValidated = assertNotNull(attestationEvidence(null, listOf(VerifiedAttestationProof(validated)))).keyAttestations.single()
        assertEquals(listOf("iso_18045_high"), reportedValidated.keyStorage)
        assertEquals("https://certification.example/wscd", reportedValidated.certification)
    }

    @Test
    fun `a key attestation without lifetime evidence is left out instead of failing an issued response`() = runTest {
        val verified = VerifiedKeyAttestation(
            jwt = "unused", header = JsonObject(emptyMap()), payload = JsonObject(emptyMap()),
            attesterKey = generateTestP256Key("attester"), attestedKeys = emptyList(),
        )

        assertNull(attestationEvidence(null, listOf(VerifiedAttestationProof(verified))))
        assertEquals(
            1,
            attestationEvidence(null, listOf(VerifiedAttestationProof(verified.copy(lifetime = lifetime))))?.keyAttestations?.size,
        )
    }
}
