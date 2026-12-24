package id.walt.ktorauthnz.methods

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class OidcLoginClaimsTest {

    private fun json(text: String?): JsonObject? = text?.let { Json.parseToJsonElement(it).jsonObject }

    private fun claims(idToken: String?, userInfo: String?) = oidcLoginClaims(json(idToken), json(userInfo))

    private fun JsonObject.pair() = this["email"]?.let { (it as JsonPrimitive).content } to this["email_verified"]

    @Test
    fun ordinaryClaimsKeepTheIdTokensValue() {
        val merged = claims("""{"name": "token", "picture": null}""", """{"name": "userinfo", "picture": "p", "given_name": "G"}""")
        assertEquals(json("""{"name": "token", "picture": null, "given_name": "G"}"""), merged)
    }

    @Test
    fun theFlagComesFromTheSourceOfTheAddress() {
        // The reviewer's case: the ID token's flag must not vouch for userinfo's address.
        assertEquals("a@x.example" to JsonPrimitive(false),
            claims("""{"email_verified": true}""", """{"email": "a@x.example", "email_verified": false}""").pair())
        assertEquals("t@x.example" to JsonPrimitive(true),
            claims("""{"email": "t@x.example", "email_verified": true}""", """{"email_verified": true}""").pair())
        // An ID token without an address does not add its flag to userinfo's address.
        assertEquals("a@x.example" to null, claims("""{"email_verified": true}""", """{"email": "a@x.example"}""").pair())
    }

    @Test
    fun aFalseFlagForTheSameAddressOrForNoneIsContradictoryEvidence() {
        assertEquals("a@x.example" to JsonPrimitive(false),
            claims("""{"email": "a@x.example", "email_verified": true}""", """{"email": "a@X.Example", "email_verified": false}""").pair())
        assertEquals("a@x.example" to JsonPrimitive(false),
            claims("""{"email": "a@x.example"}""", """{"email_verified": false}""").pair())
        assertEquals("a@x.example" to JsonPrimitive(false),
            claims("""{"email_verified": "false"}""", """{"email": "a@x.example", "email_verified": true}""").pair())
        assertEquals("a@x.example" to JsonPrimitive(false),
            claims("""{"email": "a@x.example", "email_verified": true}""", """{"email_verified": "False"}""").pair())
    }

    @Test
    fun theOtherSourcesFlagForTheSameAddressCountsWhereTheSourceOfTheAddressHasNone() {
        assertEquals("a@x.example" to JsonPrimitive(true),
            claims("""{"email": "a@x.example"}""", """{"email": "a@X.Example", "email_verified": true}""").pair())
        assertEquals("a@x.example" to null,
            claims("""{"email": "a@x.example"}""", """{"email": "b@x.example", "email_verified": true}""").pair())
    }

    @Test
    fun aFalseFlagForAnotherAddressSaysNothingAboutTheSelectedOne() {
        assertEquals("t@x.example" to JsonPrimitive(true),
            claims("""{"email": "t@x.example", "email_verified": true}""", """{"email": "u@x.example", "email_verified": false}""").pair())
    }

    /** A mail server may tell local parts apart by case (RFC 5321, 2.4), so they are other mailboxes; domains are not. */
    @Test
    fun localPartsThatDifferOnlyInCaseAreOtherMailboxes() {
        assertEquals("a@x.example" to null,
            claims("""{"email": "a@x.example"}""", """{"email": "A@x.example", "email_verified": true}""").pair())
        assertEquals("a@x.example" to JsonPrimitive(true),
            claims("""{"email": "a@x.example", "email_verified": true}""", """{"email": "A@x.example", "email_verified": false}""").pair())
        assertEquals("a@x.example" to null,
            claims("""{"email": "a@x.example"}""", """{"email": "A@x.example", "email_verified": false}""").pair())
    }

    @Test
    fun providersThatSendNoFlagStillSupplyTheirAddress() {
        assertEquals("t@x.example" to null, claims("""{"email": "t@x.example"}""", null).pair())
        assertEquals("u@x.example" to null, claims(null, """{"email": "u@x.example"}""").pair())
        assertEquals("t@x.example" to null, claims("""{"email": "t@x.example"}""", """{"email": "u@x.example"}""").pair())
    }

    @Test
    fun anUnusableIdTokenEmailIsNotReplacedByUserinfos() {
        for (unusable in listOf("7", "\" \"", "[\"u@x.example\"]", "null")) {
            val merged = claims("""{"email": $unusable}""", """{"email": "u@x.example", "email_verified": true}""")
            assertEquals(json("""{"email": $unusable, "email_verified": true}"""), merged, unusable)
        }
    }

    @Test
    fun withoutAnyAddressTheFlagStaysAnOrdinaryClaim() {
        val merged = claims("""{"email_verified": false}""", """{"email_verified": true}""")
        assertNull(merged["email"])
        assertEquals(JsonPrimitive(false), merged["email_verified"])
    }
}
