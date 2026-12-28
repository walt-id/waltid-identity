package id.walt.wallet2.history

import id.walt.dcql.DcqlMatcher
import id.walt.dcql.DcqlMatchingContext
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
    private fun encoded(text: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray())

    @Test fun reviewShowsEachDisclosedFieldOnceUnderTheActualCredentialType() = runTest {
        val payload = Json.parseToJsonElement("""{"vct":"urn:pid","roles":["a","b"],"address":{"locality":"Town","0":"zero"}}""").jsonObject
        val card = RawDcqlCredential("card", "dc+sd-jwt", payload)
        val token = encoded("""{"alg":"ES256","typ":"dc+sd-jwt"}""") + "." + encoded(payload.toString()) + ".c2ln~"
        val response = buildJsonObject { putJsonArray("pid") { add(token) } }
        for (types in listOf(listOf("urn:pid"), listOf("urn:staff", "urn:pid"), listOf("urn:base"))) {
            val query = Json.decodeFromString<DcqlQuery>("""{"credentials":[{
                "id":"pid","format":"dc+sd-jwt","meta":{"vct_values":${Json.encodeToString(types)}},
                "claims":[{"id":"roles","path":["roles",null]},{"id":"address","path":["address"]},
                    {"id":"star","path":["address","*"]},{"id":"street","path":["address","street"]}],
                "claim_sets":[["roles","address","star","street"],["roles","address"]]
            }]}""")
            val matches = DcqlMatcher.findMatches(query, listOf(card),
                DcqlMatchingContext(mapOf(card to setOf("urn:pid", "urn:base")))).getOrThrow()
            val request = ResolvedAuthorizationRequest.Plain(AuthorizationRequest(clientId = "redirect_uri:https://verifier.example", dcqlQuery = query))
            val events = mutableListOf<WalletHistoryEvent>()
            val observer = PresentationHistory(WalletHistoryWriter { events += it }, request)
            observer.begin()
            observer.prepared(request, response.toString(), matches)
            fun rows(): List<HistoryDetailRow> = events.last().run {
                HistoryEntry(id, time.toString(), type, portable().getValue("transactionResult").jsonPrimitive.content, HistoryProvenance.Wallet, facts)
                    .details().sections.single { it.kind == HistorySection.Kind.Claims }.rows
            }
            val facts = events.last().facts
            assertEquals(2, facts.selected.size)
            assertEquals(4, facts.constructed.size)
            assertEquals(setOf("urn:pid"), (facts.selected + facts.constructed + facts.unavoidable).map { it.credentialType }.toSet())
            assertTrue(facts.disclosed.isEmpty())
            assertEquals(4, rows().count { it.value == "Prepared · delivery unconfirmed" })
            observer.finish(WalletPresentResult(transmissionSuccess = true))
            val completed = events.last()
            assertEquals(facts.constructed, completed.facts.disclosed)
            val stored = Json.decodeFromJsonElement<HistoryFacts>(completed.portable().getValue("walletHistory"))
            val requested = stored.requested.first()
            assertEquals(types, requested.acceptedTypes.ifEmpty { listOf(requested.credentialType) })
            assertEquals(completed.facts, stored)
            val reviewed = rows()
            assertEquals(6, reviewed.size)
            assertEquals(setOf("Address › *", "Address › Street"), reviewed.filter { it.value == "Not shared" }.map { it.label }.toSet())
        }
    }

    @Test fun w3cEvidenceUsesTheEmbeddedSubjectAndOnlyTheDisclosuresSent() = runTest {
        fun jwt(body: String) = encoded("""{"alg":"ES256"}""") + "." + encoded(body) + ".c2ln"
        fun vc(subject: String) = jwt("""{"vc":{"type":["VerifiableCredential","Staff"],"credentialSubject":$subject}}""")
        val full = vc("""{"department":"IT","employeeNumber":"42"}""")
        val vp = jwt("""{"vp":{"verifiableCredential":["$full"]}}""")
        val disclosure = encoded("""["salt","department","IT"]""")
        val digest = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(disclosure.toByteArray()))
        val selective = vc("""{"_sd":["$digest"]}""") + "~$disclosure~"
        val query = Json.decodeFromString<DcqlQuery>("""{"credentials":[{"id":"card","format":"jwt_vc_json",
            "meta":{"type_values":[["Staff"]]},"claims":[{"path":["credentialSubject","department"]}]}]}""")
        val request = ResolvedAuthorizationRequest.Plain(AuthorizationRequest(clientId = "redirect_uri:https://verifier.example", dcqlQuery = query))
        val card = RawDcqlCredential("card", "jwt_vc_json", Json.parseToJsonElement(
            """{"type":["VerifiableCredential","Staff"],"credentialSubject":{"department":"IT","employeeNumber":"42"}}""").jsonObject)
        val match = DcqlMatcher.DcqlMatchResult(card, null, query.credentials.single())
        val department = HistoryClaim("Staff", listOf("credentialSubject", "department"))
        val all = listOf(department, HistoryClaim("Staff", listOf("credentialSubject", "employeeNumber")))
        for ((token, expected) in listOf(vp to all, selective to listOf(department))) {
            val store = RecordingHistory()
            val observer = PresentationHistory(store, request)
            observer.begin()
            observer.prepared(request, """{"card":["$token"]}""", mapOf("card" to listOf(match)))
            assertTrue(store.events.values.single().facts.disclosed.isEmpty())
            observer.finish(WalletPresentResult(transmissionSuccess = true))
            val event = store.events.values.single()
            assertEquals(expected, event.facts.disclosed)
            assertEquals(if (token == vp) all else emptyList(), event.facts.unavoidable)
            assertEquals(listOf(department), event.facts.requested)
            assertEquals(expected, Json.decodeFromJsonElement<HistoryFacts>(event.portable().getValue("walletHistory")).disclosed)
        }
    }

    @Test fun auditMatchesVerifierPathsWhenTheHolderWithholdsBirthDate() = runTest {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        fun disclosure(name: String, value: String) = encoded(JsonArray(listOf("synthetic-salt", name, value).map(::JsonPrimitive)).toString())
        val given = disclosure("given_name", "Alex")
        val family = disclosure("family_name", "Sample")
        val birth = disclosure("birth_date", "2001-02-03")
        val claims = buildJsonObject {
            put("vct", "urn:example:pid")
            put("vct#integrity", "sha256-example")
            put("aka_vcts", JsonArray(listOf(JsonPrimitive("urn:example:other"))))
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
            .filterNot { it in setOf("vct", "vct#integrity", "aka_vcts", "iss", "_sd_alg", "_sd") } +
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
