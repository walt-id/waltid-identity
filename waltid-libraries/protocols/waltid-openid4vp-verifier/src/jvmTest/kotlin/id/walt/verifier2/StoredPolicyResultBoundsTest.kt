package id.walt.verifier2

import id.walt.policies2.vc.CredentialPolicyResult
import id.walt.policies2.vc.policies.RevocationPolicy
import id.walt.policies2.vc.policies.WebhookPolicy
import id.walt.verifier2.handlers.vpresponse.Verifier2SessionCredentialPolicyValidation.CredentialPolicyResults
import id.walt.verifier2.verification2.forStorage
import id.walt.crypto.utils.MAX_STORED_JSON_ARRAY
import id.walt.crypto.utils.MAX_STORED_JSON_TEXT
import id.walt.crypto.utils.withoutBulkValues
import id.walt.verifier2.verification2.boundedForStorage
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `policy_results.vc_policies` held 3,228,057 bytes of a 10,046,803-byte portrait session - a third
 * copy of the credential beside the two deliberate audit copies. Policy results may reference instead
 * of repeat, because `credentialIndex` already identifies the credential.
 */
class StoredPolicyResultBoundsTest {

    private val portrait = "A".repeat(333_334)

    @Test
    fun aBulkStringBecomesADescriptor() {
        val bounded = JsonPrimitive(portrait).withoutBulkValues().jsonObject
        assertEquals(333_334, bounded["length"]!!.jsonPrimitive.content.toInt())
        assertEquals(true, bounded["truncated"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(MAX_STORED_JSON_TEXT, bounded["prefix"]!!.jsonPrimitive.content.length)
        assertTrue(bounded.toString().length < 2_000, "descriptor must not carry the payload")
    }

    @Test
    fun smallValuesSurviveUntouched() {
        // Element values are what diagnose an mdoc serialisation problem, so they must be kept.
        val kept = buildJsonObject {
            put("family_name", "Doe")
            put("age_over_18", true)
            put("birth_date", "1985-03-15")
            put("issue_count", 7)
        }
        assertEquals(kept, kept.withoutBulkValues())
    }

    @Test
    fun aBulkStringNestedInsideAnObjectIsFound() {
        // The portrait arrives as a leaf under namespace and element keys, never at the top.
        val nested = buildJsonObject {
            put("org.iso.18013.5.1", buildJsonObject {
                put("given_name", "Test")
                put("portrait", portrait)
            })
        }
        val bounded = nested.withoutBulkValues().jsonObject
        val ns = bounded["org.iso.18013.5.1"]!!.jsonObject
        assertEquals("Test", ns["given_name"]!!.jsonPrimitive.content)
        assertEquals(333_334, ns["portrait"]!!.jsonObject["length"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun aLongNumberArrayIsBounded() {
        // A decoded CBOR byte string arrives as an array of numbers.
        val bytes = buildJsonArray { repeat(5_000) { add(JsonPrimitive(it % 256)) } }
        val bounded = bytes.withoutBulkValues().jsonObject
        assertEquals(5_000, bounded["length"]!!.jsonPrimitive.content.toInt())
        assertEquals(MAX_STORED_JSON_ARRAY, (bounded["prefix"] as JsonArray).size)
    }

    @Test
    fun aShortArraySurvivesWhole() {
        val short = buildJsonArray { repeat(10) { add(JsonPrimitive(it)) } }
        assertEquals(short, short.withoutBulkValues())
    }

    @Test
    fun policyVerdictFieldsAreNeverChanged() {
        val result = CredentialPolicyResult(
            policy = RevocationPolicy(),
            success = false,
            result = JsonPrimitive(portrait),
            error = "signature mismatch",
            queryId = "my_mdl",
            credentialIndex = 3,
        ).boundedForStorage()

        assertEquals(false, result.success)
        assertEquals("signature mismatch", result.error)
        assertEquals("my_mdl", result.queryId)
        assertEquals(3, result.credentialIndex)
        assertTrue(result.result!!.jsonObject.containsKey("truncated"))
    }

    @Test
    fun aResultlessPolicyIsLeftAlone() {
        val result = CredentialPolicyResult(
            policy = RevocationPolicy(), success = true, result = null, credentialIndex = 0,
        ).boundedForStorage()
        assertNull(result.result)
        assertEquals(true, result.success)
    }

    @Test
    fun denialBudgetIsSharedAcrossCredentialsAndStartsFreshForEachSession() {
        val policy = WebhookPolicy("https://example.org/policy")
        val notes = buildJsonObject { repeat(40) { put("note_$it", "x".repeat(900)) } }
        fun denial(index: Int) = CredentialPolicyResult(policy, false, notes, "review_required", "ids", index)
        val later = denial(1)
        val input = CredentialPolicyResults(listOf(denial(0)), mapOf("ids" to listOf(later, denial(2).copy(result = JsonNull))))
        val stored = input.forStorage(emptyMap())
        assertEquals(denial(0), stored.vcPolicies.single())
        val specific = stored.specificVcPolicies.getValue("ids")
        assertEquals(later.copy(result = null, resultTruncated = true), specific.first())
        assertEquals(JsonNull, specific.last().result)
        assertFalse(specific.last().resultTruncated)
        assertFalse(stored.overallSuccess)
        assertEquals(later, CredentialPolicyResults(listOf(later), emptyMap()).forStorage(emptyMap()).vcPolicies.single())
    }

    @Test
    fun nestedDenialsUseTheSameOmissionMarkerBeyondTheDepthLimit() {
        val policy = WebhookPolicy("https://example.org/policy")
        val nested = (1..64).fold<Int, JsonElement>(JsonNull) { value, _ -> JsonArray(listOf(value)) }
        val within = CredentialPolicyResult(policy, false, nested, "Denied", "ids", 0)
        val deeper = within.copy(result = JsonArray(listOf(nested)), credentialIndex = 1)
        val results = CredentialPolicyResults(listOf(within, deeper), emptyMap()).forStorage(emptyMap()).vcPolicies
        assertEquals(listOf(within, deeper.copy(result = null, resultTruncated = true)), results)
    }

    @Test
    fun repeatedProviderReasonsShareTheBudgetAndKeepCredentialAttribution() {
        val policy = WebhookPolicy("https://example.org/policy")
        val reason = "審査".repeat(512)
        val denials = List(40) { index -> CredentialPolicyResult(policy, false, JsonNull, reason, "ids", index) }
        val stored = CredentialPolicyResults(denials, emptyMap()).forStorage(emptyMap()).vcPolicies
        var bytes = 0
        stored.forEachIndexed { index, entry ->
            val retained = requireNotNull(entry.error)
            assertTrue(retained.isNotEmpty() && reason.startsWith(retained))
            assertEquals(denials[index].copy(error = retained), entry)
            bytes += JsonPrimitive(retained).toString().encodeToByteArray().size * 2
        }
        assertTrue(bytes <= 128 * 1024)
    }
}
