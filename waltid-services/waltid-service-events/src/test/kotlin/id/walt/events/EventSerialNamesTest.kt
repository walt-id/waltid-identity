package id.walt.events

import kotlinx.serialization.descriptors.elementNames
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class EventSerialNamesTest {

    @Test
    fun `events keep the type names they were stored and exported with before the move`() {
        val subclassNames = Event.serializer().descriptor.getElementDescriptor(1).elementNames.toSet()
        assertEquals(
            listOf(
                "CredentialWalletEvent", "DidEvent", "IssuanceEvent", "IssuanceWalletEvent", "KeyEvent",
                "PresentationWalletEvent", "VerificationEvent",
            ).map { "id.walt.commons.events.$it" }.toSet() + "id.walt.events.UsageEvent",
            subclassNames,
        )
    }

    @Test
    fun `an event stored before the move is read`() {
        val stored = """
            {"type":"id.walt.commons.events.IssuanceEvent","eventType":"IssuanceEvent","_id":"e1","originator":null,
             "organization":"org","target":"org.tenant","timestamp":1,"action":{"type":"issued"},
             "status":{"type":"success"},"callId":null,"error":null,"sessionId":"s1","credentialConfigurationId":"c1",
             "format":"jwt_vc_json"}
        """.trimIndent()

        val event = Json.decodeFromString(Event.serializer(), stored)

        assertIs<IssuanceEvent>(event)
        assertEquals("s1", event.sessionId)
        assertNull(event.walletAttestation)
    }

    @Test
    fun `an issuance event keeps its wallet attestation record`() {
        val record = WalletAttestationRecord(
            clientAttestation = ClientAttestationRecord(
                clientId = "wallet-instance", issuer = "https://wallet.example", issuedAt = 1, expiresAt = 2,
                status = AttestationStatusRecord("https://wallet.example/status/1", 7),
                trust = AttestationTrustRecord(decision = "TRUSTED", sourceId = "lote", entityId = "provider"),
            ),
            keyAttestations = listOf(KeyAttestationRecord(keyStorage = listOf("iso_18045_high"), attestedKeyCount = 1)),
        )
        val event = IssuanceEvent(
            originator = null, organization = "org", target = "org.tenant", timestamp = 1, action = Action("issued"),
            status = Status("success"), callId = null, error = null, sessionId = "s1", credentialConfigurationId = "c1",
            format = "dc+sd-jwt", walletAttestation = record,
        )
        val json = Json { explicitNulls = false }

        val decoded = assertIs<IssuanceEvent>(json.decodeFromString(Event.serializer(), json.encodeToString(Event.serializer(), event)))

        assertEquals(record, decoded.walletAttestation)
    }

    @Test
    fun `a wallet attestation record written by a later version is read`() {
        val stored = """
            {"type":"id.walt.commons.events.IssuanceEvent","eventType":"IssuanceEvent","_id":"e1","originator":null,
             "organization":"org","target":"org.tenant","timestamp":1,"action":{"type":"issued"},
             "status":{"type":"success"},"callId":null,"error":null,"sessionId":"s1","credentialConfigurationId":"c1",
             "format":"dc+sd-jwt","walletAttestation":{"laterField":1,
               "clientAttestation":{"clientId":"wallet-instance","laterField":1,
                 "status":{"uri":"https://wallet.example/status/1","index":7,"laterField":1},
                 "trust":{"decision":"TRUSTED","laterField":1}},
               "keyAttestations":[{"attestedKeyCount":1,"laterField":1}]}}
        """.trimIndent()

        val event = assertIs<IssuanceEvent>(Json.decodeFromString(Event.serializer(), stored))

        assertEquals(
            WalletAttestationRecord(
                clientAttestation = ClientAttestationRecord(
                    clientId = "wallet-instance",
                    status = AttestationStatusRecord("https://wallet.example/status/1", 7),
                    trust = AttestationTrustRecord(decision = "TRUSTED"),
                ),
                keyAttestations = listOf(KeyAttestationRecord(attestedKeyCount = 1)),
            ),
            event.walletAttestation,
        )
    }
}
