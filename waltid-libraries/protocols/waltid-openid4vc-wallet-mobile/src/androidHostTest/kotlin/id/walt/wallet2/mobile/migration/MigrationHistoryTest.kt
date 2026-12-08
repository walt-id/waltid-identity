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
}
