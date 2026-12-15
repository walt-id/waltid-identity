package id.walt.wallet2.history

import id.walt.dcql.DcqlMatcher
import id.walt.dcql.RawDcqlCredential
import id.walt.dcql.models.DcqlQuery
import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2.WalletPresentResult
import id.waltid.openid4vp.wallet.request.ResolvedAuthorizationRequest
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import java.security.MessageDigest
import java.util.Base64
import kotlin.test.*

class PresentationDisclosureHistoryTest {
    @Test fun auditMatchesVerifierPathsWhenTheHolderWithholdsBirthDate() = runTest {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        fun encoded(text: String) = encoder.encodeToString(text.toByteArray())
        fun disclosure(name: String, value: String) = encoded(JsonArray(listOf("synthetic-salt", name, value).map(::JsonPrimitive)).toString())
        val given = disclosure("given_name", "Alex")
        val family = disclosure("family_name", "Sample")
        val birth = disclosure("birth_date", "2001-02-03")
        val claims = buildJsonObject {
            put("vct", "urn:example:pid")
            put("iss", "https://issuer.example")
            put("age_over_18", true)
            put("_sd_alg", "sha-256")
            put("_sd", JsonArray(listOf(given, family, birth).map {
                JsonPrimitive(encoder.encodeToString(MessageDigest.getInstance("SHA-256").digest(it.toByteArray())))
            }))
        }
        val token = encoded("""{"alg":"ES256","typ":"dc+sd-jwt"}""") + "." + encoded(claims.toString()) + ".c2ln~" + given + "~" + family + "~"
        val query = Json.decodeFromString<DcqlQuery>("""{"credentials":[{"id":"pid","format":"dc+sd-jwt","meta":{"vct_values":["urn:example:pid"]},"claims":[{"id":"given","path":["given_name"]},{"id":"family","path":["family_name"]},{"id":"birth","path":["birth_date"]}],"claim_sets":[["given","family","birth"],["given","family"]]}]}""")
        val choice = query.credentials.single()
        val selected = choice.claims.orEmpty().take(2).associate { it.path.joinToString(".") to JsonPrimitive(true) }
        val request = ResolvedAuthorizationRequest.Plain(AuthorizationRequest(clientId = "redirect_uri:https://verifier.example", dcqlQuery = query))
        val events = mutableListOf<WalletHistoryEvent>()
        val observer = PresentationHistory(WalletHistoryWriter { events += it }, request)
        observer.begin()
        val response = buildJsonObject { put("pid", JsonArray(listOf(JsonPrimitive(token)))) }
        observer.prepared(request, response.toString(), mapOf("pid" to listOf(DcqlMatcher.DcqlMatchResult(
            RawDcqlCredential("private-card", "dc+sd-jwt", claims), selected, choice))))
        assertTrue(events.last().facts.disclosed.isEmpty())
        observer.finish(WalletPresentResult(transmissionSuccess = true))
        val actual = events.last()
        val wire = response.getValue("pid").jsonArray.single().jsonPrimitive.content.split('~')
        val verifier = Json.parseToJsonElement(String(Base64.getUrlDecoder().decode(wire.first().split('.')[1]))).jsonObject.keys
            .filterNot { it in setOf("vct", "iss", "_sd_alg", "_sd") } +
            wire.drop(1).filter(String::isNotEmpty).map { Json.parseToJsonElement(String(Base64.getUrlDecoder().decode(it))).jsonArray[1].jsonPrimitive.content }
        assertEquals(verifier.toSet(), actual.facts.disclosed.map { it.path.single() }.toSet())
        assertEquals(setOf("given_name", "family_name", "birth_date"), actual.facts.requested.map { it.path.single() }.toSet())
        assertEquals(setOf("given_name", "family_name"), actual.facts.selected.map { it.path.single() }.toSet())
        assertEquals("age_over_18", actual.facts.unavoidable.single().path.single())
        assertTrue(events.map { it.id }.distinct().size == 1)
        for (sensitive in listOf("2001-02-03", "Alex", "Sample", "private-card", given, token)) {
            assertFalse(sensitive in actual.portable().toString())
        }
    }
}
