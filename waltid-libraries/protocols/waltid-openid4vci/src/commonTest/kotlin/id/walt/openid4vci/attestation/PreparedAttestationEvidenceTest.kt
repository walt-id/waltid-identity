package id.walt.openid4vci.attestation

import id.walt.openid4vci.clientauth.attestation.VerifiedClientAttestation
import id.walt.openid4vci.proofs.attestation.AcceptedKeyAttestation
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals

/** Evidence fields are declared one release before they are written. */
class PreparedAttestationEvidenceTest {
    private val lifetime = VerifiedAttestationLifetime(issuedAt = 1, expiresAt = 2, clockSkewSeconds = 60)

    @Test
    fun `unset fields leave the stored format readable by earlier strict versions`() {
        val storedLifetime = """"lifetime":{"issuedAt":1,"expiresAt":2,"clockSkewSeconds":60}"""
        assertEquals(
            """{"subject":"wallet","confirmationJwk":{},$storedLifetime}""",
            Json.encodeToString(VerifiedClientAttestation("wallet", JsonObject(emptyMap()), lifetime)),
        )
        assertEquals(
            """{$storedLifetime,"attestedKeyThumbprints":["thumbprint"]}""",
            Json.encodeToString(AcceptedKeyAttestation(lifetime, setOf("thumbprint"))),
        )
    }

    @Test
    fun `a newer record keeps declared fields and ignores later ones at every level`() {
        val later = """"addedLater":{"a":1}"""
        val storedLifetime = """"lifetime":{"issuedAt":1,"expiresAt":2,"clockSkewSeconds":60,$later}"""
        val status = """"status":{"capturedAt":5,"policy":{},"reference":{"uri":"https://wallet.example/status","index":3,$later},$later}"""
        val trust = """"trust":{"decision":"TRUSTED","entityId":"provider",$later}"""
        val expectedTrust = AttestationTrustMatch("TRUSTED", entityId = "provider")
        val expectedStatus = VerifiedAttestationStatus(
            5, AttestationStatusPolicy(), AttestationStatusReference("https://wallet.example/status", 3),
        )

        assertEquals(
            VerifiedClientAttestation("wallet", JsonObject(emptyMap()), lifetime, expectedStatus, expectedTrust),
            Json.decodeFromString("""{"subject":"wallet","confirmationJwk":{},$storedLifetime,$status,$trust,$later}"""),
        )
        assertEquals(
            AcceptedKeyAttestation(
                lifetime, setOf("thumbprint"), expectedStatus, listOf("iso_18045_high"), listOf("iso_18045_moderate"),
                "https://wallet.example/certification", expectedTrust,
            ),
            Json.decodeFromString(
                """{$storedLifetime,"attestedKeyThumbprints":["thumbprint"],$status,"keyStorage":["iso_18045_high"],""" +
                    """"userAuthentication":["iso_18045_moderate"],"certification":"https://wallet.example/certification",$trust,$later}""",
            ),
        )
    }
}
