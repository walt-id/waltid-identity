package id.walt.wallet2.mobile.migration

import kotlinx.serialization.json.*
import kotlin.test.Test
import kotlin.test.assertFailsWith

class MigrationHistoryTest {
    @Test
    fun acceptsTheFlatTs10PresentationExampleAndRequiresItsOutcomeSpecificFields() {
        // TS10 §4.1 shows a declined request with no presented claims, flat fields and a string flag.
        val event = Json.parseToJsonElement("""
            {"transactionIdentifier":"declined","time":"2025-08-01T22:45:31","transactionType":"Presentation",
             "transactionResult":"NotCompleted","interactingPartyIdentifier":{"type":"LEI","identifier":"example"},
             "interactingPartyType":"ServiceProvider","interactingPartyName":"Example","interactingPartyContact":["PL","info@example.org"],
             "isIntermediary":"FALSE","registrarURL":"https://example.org","purpose":[{"lang":"en","content":"Registration"}],
             "privacyPolicy":{"type":"http://data.europa.eu/eudi/policy/privacy-statement","policyURI":"https://example.org/privacy"},
             "dpaName":"Authority","dpaCountry":"PL","dpaContact":["privacy@example.org"],
             "listOfClaimsRequested":[{"credentialIdentifier":"test-pid","claims":["name"]}],"listOfClaimsPresented":[],
             "reasonOfNoncompletion":"Holder declined"}
        """).jsonObject
        validateMigrationHistory(listOf(event))
        for (key in listOf("interactingPartyIdentifier", "listOfClaimsPresented", "reasonOfNoncompletion"))
            assertFailsWith<IllegalArgumentException> { validateMigrationHistory(listOf(JsonObject(event - key))) }
        assertFailsWith<IllegalArgumentException> { validateMigrationHistory(listOf(event, event)) }
    }

    @Test
    fun acceptsNestedPresentationWithOffsetOnlyUnderItsOwnDetailMember() {
        val event = Json.parseToJsonElement("""
            {"transactionIdentifier":"shared","time":"2025-08-01T22:45:31+02:00","transactionType":"Presentation",
             "transactionResult":"Completed","presentation":{
             "interactingPartyIdentifier":{"type":"LEI","identifier":"example"},"interactingPartyName":"Example",
             "interactingPartyType":"ServiceProvider","interactingPartyContact":["PL","info@example.org"],
             "isIntermediary":false,"registrarURL":"https://example.org","purpose":"Registration",
             "privacyPolicy":{"type":"http://data.europa.eu/eudi/policy/privacy-statement","policyURI":"https://example.org/privacy"},
             "dpaName":"Authority","dpaCountry":"PL","dpaContact":["privacy@example.org"],
             "listOfClaimsRequested":[{"credentialIdentifier":"test-pid","claims":["name"]}],
             "listOfClaimsPresented":[{"credentialIdentifier":"test-pid","claims":["name"]}]}}
        """).jsonObject
        validateMigrationHistory(listOf(event))
        val detail = event.getValue("presentation").jsonObject
        val policy = detail.getValue("privacyPolicy").jsonObject
        fun changed(key: String, value: JsonElement) = JsonObject(event + ("presentation" to JsonObject(detail + (key to value))))
        val extended = JsonObject(policy + ("extra" to JsonPrimitive("retained")))
        validateMigrationHistory(listOf(changed("privacyPolicy", JsonArray(listOf(policy, extended)))))
        for (invalid in listOf(JsonObject(policy - "type"), JsonObject(policy - "policyURI"),
            JsonObject(policy + ("policyURI" to JsonPrimitive("relative"))),
            JsonObject(policy + ("policyURI" to JsonPrimitive("https:///privacy"))),
            JsonObject(policy + ("type" to JsonPrimitive("http://data.europa.eu/eudi/policy/privacy-policy"))))) {
            assertFailsWith<IllegalArgumentException> {
                validateMigrationHistory(listOf(changed("privacyPolicy", JsonArray(listOf(policy, invalid)))))
            }
        }
        for (invalid in listOf(changed("interactingPartyType", JsonPrimitive("PIDProvider")),
            changed("interactingPartyContact", JsonArray(listOf(JsonPrimitive("PL"), JsonPrimitive("DE")))),
            changed("interactingPartyContact", JsonArray(listOf(JsonPrimitive("info@example.org"))))))
            assertFailsWith<IllegalArgumentException> { validateMigrationHistory(listOf(invalid)) }
        val mismatched = JsonObject(event - "presentation" + ("credentialIssuance" to event.getValue("presentation")))
        assertFailsWith<IllegalArgumentException> { validateMigrationHistory(listOf(mismatched)) }
    }

    @Test
    fun issuanceAndReissuanceRequireIssuerRoles() {
        val event = Json.parseToJsonElement("""
            {"transactionIdentifier":"issue","time":"2025-08-01T22:45:31Z","transactionResult":"Completed",
             "interactingPartyIdentifier":{"type":"LEI","identifier":"example"},"interactingPartyName":"Example",
             "interactingPartyContact":["AT","info@example.org"],"credentialNumberRequested":1,"credentialNumberIssued":1,
             "credentialIdentifier":["badge"],"isUserTriggered":true}
        """).jsonObject
        for (kind in listOf("CredentialIssuance", "CredentialReissuance")) {
            fun check(role: String) = validateMigrationHistory(listOf(JsonObject(event +
                ("transactionType" to JsonPrimitive(kind)) + ("interactingPartyType" to JsonPrimitive(role)))))
            listOf("PIDProvider", "QEAAProvider", "NonQEAAProvider", "PubEEAProvider").forEach(::check)
            assertFailsWith<IllegalArgumentException> { check("ServiceProvider") }
        }
    }
}
