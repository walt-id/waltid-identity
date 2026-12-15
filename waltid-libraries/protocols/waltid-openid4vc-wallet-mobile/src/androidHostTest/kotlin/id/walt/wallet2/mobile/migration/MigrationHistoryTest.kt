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
             "privacyPolicy":{"type":"PrivacyStatement","policyURI":"https://example.org/privacy"},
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
             "interactingPartyType":"ServiceProvider","interactingPartyContact":["info@example.org"],
             "isIntermediary":false,"registrarURL":"https://example.org","purpose":"Registration",
             "privacyPolicy":{"policyURI":"https://example.org/privacy"},
             "dpaName":"Authority","dpaCountry":"PL","dpaContact":["privacy@example.org"],
             "listOfClaimsRequested":[{"credentialIdentifier":"test-pid","claims":["name"]}],
             "listOfClaimsPresented":[{"credentialIdentifier":"test-pid","claims":["name"]}]}}
        """).jsonObject
        validateMigrationHistory(listOf(event))
        val mismatched = JsonObject(event - "presentation" + ("credentialIssuance" to event.getValue("presentation")))
        assertFailsWith<IllegalArgumentException> { validateMigrationHistory(listOf(mismatched)) }
    }
}
