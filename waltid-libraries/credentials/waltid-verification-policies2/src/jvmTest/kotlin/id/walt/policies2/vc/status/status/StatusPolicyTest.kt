@file:OptIn(ExperimentalSerializationApi::class, ExperimentalUnsignedTypes::class)

package id.walt.policies2.vc.status.status

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.CborMap
import id.walt.credentials.CredentialParser
import id.walt.credentials.status.CredentialStatusLimits
import id.walt.credentials.status.MsoStatusTestIssuer
import id.walt.credentials.status.StatusListTestServer
import id.walt.credentials.status.StatusTestIssuer
import id.walt.mdoc.objects.mso.Status
import id.walt.mdoc.objects.mso.UniformResourceIdentifier
import id.walt.policies2.vc.policies.status.model.IETFEntry
import id.walt.policies2.vc.policies.status.model.IETFStatusPolicyAttribute
import kotlinx.serialization.json.decodeFromJsonElement
import id.walt.policies2.vc.VCPolicyList
import id.walt.policies2.vc.policies.AuthenticatedStatusRejection
import id.walt.policies2.vc.policies.RevocationPolicy
import id.walt.policies2.vc.policies.StatusPolicy
import id.walt.policies2.vc.policies.VerifiedStatusSignerTrust
import id.walt.policies2.vc.policies.PolicyExecutionContext
import id.walt.policies2.vc.policies.PolicyServiceKey
import id.walt.policies2.vc.policies.status.StatusPolicyImplementation.verifyWithAttributes
import id.walt.policies2.vc.policies.status.model.AutoStatusPolicyAttribute
import id.walt.policies2.vc.policies.status.model.W3CStatusPolicyAttribute
import id.walt.policies2.vc.policies.status.model.W3CStatusPolicyListArguments
import id.walt.policies2.vc.policies.status.signature.StatusListSignerAuthorizer
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.Arguments.arguments
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.MethodSource
import java.util.stream.Stream
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.Test

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StatusPolicyTest {
    private val jsonModule = Json { ignoreUnknownKeys = true }

    @BeforeAll
    fun startServer() = runBlocking {
        server.start()
    }

    @AfterAll
    fun stopServer() {
        server.stop()
    }

    @ParameterizedTest
    @MethodSource
    fun verify(context: StatusResourceData) = runTest {
        val json = context.holderCredential
        val credential = CredentialParser.parseOnly(rawCredential = jsonModule.encodeToString(json))
        val attribute = when (context) {
            is MultiStatusResourceData -> W3CStatusPolicyListArguments(list = context.attribute.map { it as W3CStatusPolicyAttribute })
            is SingleStatusResourceData -> context.attribute
        }
        val sut = StatusPolicy(argument = attribute)
        val result = sut.verify(credential = credential)
        assertEquals(expected = context.valid, actual = result.isSuccess, message = result.exceptionOrNull()?.message)
        assertEquals(expected = !context.valid, actual = result.isFailure, message = result.exceptionOrNull()?.message)
        context.exception?.run { assertTrue(actual = result.exceptionOrNull()!!.localizedMessage.contains(this)) }
    }

    private val revocation = W3CStatusPolicyAttribute(purpose = "revocation", type = "BitstringStatusList")
    private val suspension = revocation.copy(purpose = "suspension")

    private fun holder(name: String, group: String = "bitstringstatuslist") =
        server.credentials.getValue(group).single { it.id == "$group-$name" }.data.holderCredential

    private suspend fun credential(status: JsonElement?) = CredentialParser.parseOnly(
        JsonObject((holder("unrevoked") - "credentialStatus") +
            if (status == null) emptyMap() else mapOf("credentialStatus" to status)).toString()
    )

    @Test
    fun `explicit w3c accepts an array`() = runTest {
        val clear = holder("unrevoked").getValue("credentialStatus")
        StatusPolicy(revocation).verify(credential(JsonArray(listOf(clear)))).getOrThrow()
    }

    @Test
    fun `w3c-list accepts an object`() = runTest {
        val clear = holder("unrevoked").getValue("credentialStatus")
        StatusPolicy(W3CStatusPolicyListArguments(listOf(revocation))).verify(credential(clear)).getOrThrow()
    }

    @Test
    fun `revocation infers the list type for each reference`() = runTest {
        val clear = holder("unrevoked").getValue("credentialStatus")
        val legacy = holder("unrevoked.waltid", "statuslist2021").getValue("credentialStatus")
        val policy = RevocationPolicy()
        policy.verify(credential(clear)).getOrThrow()
        policy.verify(credential(JsonArray(listOf(legacy, clear)))).getOrThrow()
        val wrongType = StatusPolicy(revocation).verify(credential(legacy))
        assertTrue(wrongType.exceptionOrNull()?.message.orEmpty().contains("Type validation failed"))
    }

    @Test
    fun `requested purposes select entries independently of position and unrelated failures`() = runTest {
        val entries = holder("multi-status-first-not-valid").getValue("credentialStatus").jsonArray
        val policy = StatusPolicy(W3CStatusPolicyListArguments(listOf(suspension)))
        policy.verify(credential(entries)).getOrThrow()
        val suspended = holder("multi-status-last-not-valid").getValue("credentialStatus").jsonArray
        RevocationPolicy().verify(credential(JsonArray(suspended.reversed()))).getOrThrow()
        val both = StatusPolicy(W3CStatusPolicyListArguments(listOf(revocation, suspension)))
        val missing = both.verify(credential(JsonArray(listOf(entries.last(), entries.last()))))
        assertTrue(missing.exceptionOrNull()?.message.orEmpty().contains("revocation"))
    }

    @Test
    fun `a clear first match cannot hide a revoked second match`() = runTest {
        val entries = JsonArray(listOf("unrevoked", "revoked").map { holder(it).getValue("credentialStatus") })
        val list = StatusPolicy(W3CStatusPolicyListArguments(listOf(revocation)))
        for (policy in listOf(StatusPolicy(revocation), list, RevocationPolicy())) {
            val result = policy.verify(credential(entries))
            assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("Status validation failed"), policy.id)
        }
    }

    @Test
    fun `a W3C revocation does not report a token or identifier list rejection`() = runTest {
        val entries = JsonArray(listOf("unrevoked", "revoked").map { holder(it).getValue("credentialStatus") })
        val credential = credential(entries)
        for (policy in listOf(StatusPolicy(), StatusPolicy(revocation))) {
            val rejections = mutableListOf<AuthenticatedStatusRejection.Mechanism>()
            val result = policy.verifyAndReportRevocation(credential, PolicyExecutionContext.Empty, emptyList()) {
                rejections += it
            }
            assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("Status validation failed"))
            assertTrue(rejections.isEmpty())
        }
    }

    @Test
    fun `repeated rules pair by declaration order and require one rule per match`() = runTest {
        val clear = holder("unrevoked").getValue("credentialStatus")
        val custom = holder("custom-valid").getValue("credentialStatus")
        val policy = StatusPolicy(W3CStatusPolicyListArguments(listOf(revocation, revocation.copy(values = listOf(3u)))))
        policy.verify(credential(JsonArray(listOf(clear, custom)))).getOrThrow()
        val reversed = policy.verify(credential(JsonArray(listOf(custom, clear))))
        assertTrue(reversed.exceptionOrNull()?.message.orEmpty().contains("Status validation failed"))
        val extra = policy.verify(credential(JsonArray(listOf(clear, custom, clear))))
        assertTrue(extra.exceptionOrNull()?.message.orEmpty().contains("one per credentialStatus entry"))
    }

    @Test
    fun `explicit policies preflight the signed array before any lookup`() = runTest {
        StatusListTestServer("application/vc+jwt").use { endpoint ->
            val issuer = StatusTestIssuer.create(endpoint.uri)
            endpoint.body = issuer.w3cList().encodeToByteArray()
            val policy = Json.decodeFromString<VCPolicyList>("""["revoked-status-list"]""").policies.single()
            val single = issuer.w3cCredential()
            val both = StatusPolicy(W3CStatusPolicyListArguments(listOf(revocation, suspension)))
            assertTrue(both.verify(single).isFailure)
            assertTrue(policy.verify(issuer.w3cCredential(extraEntries = listOf(JsonNull))).isFailure)
            val limit = CredentialStatusLimits().maxReferencesPerCredential
            val others = List(limit) { holder("refresh").getValue("credentialStatus") }
            val tooMany = policy.verify(issuer.w3cCredential(extraEntries = others))
            assertEquals("Too many status references in one credential", tooMany.exceptionOrNull()?.message)
            assertEquals(0, endpoint.requests.get())

            policy.verify(single).getOrThrow()
            policy.verify(issuer.w3cCredential(extraEntries = others.dropLast(1))).getOrThrow()
            assertEquals(2, endpoint.requests.get())
        }
    }

    @Test
    fun `present invalid references fail while an absent claim remains unavailable`() = runTest {
        val clear = holder("unrevoked").getValue("credentialStatus")
        val policy = RevocationPolicy()
        assertEquals(JsonPrimitive(false), policy.verify(credential(null)).getOrThrow().jsonObject["policy_available"])
        for (invalid in listOf(JsonNull, JsonArray(emptyList()))) {
            assertTrue(policy.verify(credential(invalid)).isFailure)
        }
        val unsupported = JsonObject(clear.jsonObject + ("type" to JsonPrimitive("UnknownEntry")))
        val failure = policy.verify(credential(JsonArray(listOf(clear, unsupported))))
        assertTrue(failure.exceptionOrNull()?.message.orEmpty().contains("Unsupported credential status type"))
    }

    @ParameterizedTest
    @CsvSource(
        "https://issuer.example/Code, https://issuer.example/code, 0, 1, true",
        "https://issuer.example/Code, https://issuer.example/code, 1, 0, false",
        "Message, message, 0, 1, true",
        "Message, message, 1, 0, false",
    )
    fun `case-sensitive purposes keep their own values in either entry order`(
        upper: String, lower: String, upperIndex: String, lowerIndex: String, valid: Boolean,
    ) = runTest {
        val rules = listOf(revocation.copy(purpose = upper, value = 1u), revocation.copy(purpose = lower))
        val policy = StatusPolicy(W3CStatusPolicyListArguments(rules))
        StatusListTestServer("application/vc+jwt").use { endpoint ->
            val issuer = StatusTestIssuer.create(endpoint.uri)
            endpoint.body = issuer.w3cList(value = 1u, purposes = listOf(upper, lower)).encodeToByteArray()
            // The signed list sets index 0 to one and leaves index 1 clear.
            val indices = mapOf(upper to upperIndex, lower to lowerIndex)
            for ((first, second) in listOf(lower to upper, upper to lower)) {
                val other = buildJsonObject {
                    put("type", "BitstringStatusListEntry")
                    put("statusPurpose", second)
                    put("statusListIndex", indices.getValue(second))
                    put("statusListCredential", endpoint.uri)
                }
                val vc = issuer.w3cCredential(
                    purpose = first, index = JsonPrimitive(indices.getValue(first)), extraEntries = listOf(other),
                )
                val result = policy.verify(vc)
                if (valid) result.getOrThrow()
                else assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("Status validation failed"))
            }
        }
    }

    @ParameterizedTest
    @CsvSource("Revocation, revocation", "Suspension, suspension")
    fun `published configuration aliases match lowercase issuer purposes`(alias: String, purpose: String) = runTest {
        StatusListTestServer("application/vc+jwt").use { endpoint ->
            val issuer = StatusTestIssuer.create(endpoint.uri)
            endpoint.body = issuer.w3cList(purpose = purpose).encodeToByteArray()
            StatusPolicy(revocation.copy(purpose = alias)).verify(issuer.w3cCredential(purpose = purpose)).getOrThrow()
        }
    }

    @Test
    fun `revocation shortcut requires the exact issuer purpose`() = runTest {
        StatusListTestServer("application/vc+jwt").use { endpoint ->
            val issuer = StatusTestIssuer.create(endpoint.uri)
            endpoint.body = issuer.w3cList(purpose = "Revocation").encodeToByteArray()
            val result = RevocationPolicy().verify(issuer.w3cCredential(purpose = "Revocation"))
            assertEquals("No credentialStatus entry for purpose revocation", result.exceptionOrNull()?.message)
            assertEquals(0, endpoint.requests.get())
        }
    }

    @Test
    fun `a single custom rule requires the exact purpose`() = runTest {
        StatusListTestServer("application/vc+jwt").use { endpoint ->
            val issuer = StatusTestIssuer.create(endpoint.uri)
            val lower = "https://issuer.example/code"
            endpoint.body = issuer.w3cList(purpose = lower).encodeToByteArray()
            val rule = revocation.copy(purpose = "https://issuer.example/Code")
            val result = StatusPolicy(rule).verify(issuer.w3cCredential(purpose = lower))
            assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("No credentialStatus entry"))
            assertEquals(0, endpoint.requests.get())
        }
    }

    @Test
    fun `status reference URLs are informational for selected and sibling entries`() = runTest {
        StatusListTestServer("application/vc+jwt").use { endpoint ->
            val issuer = StatusTestIssuer.create(endpoint.uri)
            endpoint.body = issuer.w3cList(purposes = listOf("revocation", "message")).encodeToByteArray()
            val urls = JsonArray(listOf(JsonPrimitive("https://example.org/a"), JsonPrimitive("https://example.org/b")))
            val policy = StatusPolicy(revocation.copy(purpose = "message"))
            for (reference in listOf(urls.first(), urls)) {
                val message = buildJsonObject {
                    put("type", "BitstringStatusListEntry")
                    put("statusPurpose", "message")
                    put("statusListIndex", "1")
                    put("statusListCredential", endpoint.uri)
                    put("statusReference", reference)
                }
                val vc = issuer.w3cCredential(extraEntries = listOf(message))
                RevocationPolicy().verify(vc).getOrThrow()
                policy.verify(vc).getOrThrow()
            }
            assertEquals(4, endpoint.requests.get())
            val malformed = issuer.w3cCredential(reference = JsonArray(listOf(urls.first(), JsonNull)))
            assertTrue(RevocationPolicy().verify(malformed).isFailure)
            assertEquals(4, endpoint.requests.get())
        }
    }

    @Test
    fun `explicit authorizer permits delegated status-list issuer`() = runTest {
        val context = server.credentials.getValue("authorization").single().data as SingleStatusResourceData
        val credential = CredentialParser.parseOnly(jsonModule.encodeToString(context.holderCredential))
        val result = StatusPolicy(context.attribute).verify(
            credential,
            PolicyExecutionContext(
                mapOf(
                    PolicyServiceKey.STATUS_LIST_SIGNER_AUTHORIZER to StatusListSignerAuthorizer { true }
                )
            ),
        )

        assertTrue(result.isSuccess, result.exceptionOrNull()?.message)
    }

    @Test
    fun `automatic and explicit W3C checks use the configured W3C authorizer`() = runTest {
        val w3c = server.credentials.getValue("bitstring-authorization").single().data as SingleStatusResourceData
        val w3cArgument = w3c.attribute as W3CStatusPolicyAttribute
        val ietf = server.credentials.values.flatten().map { it.data }
            .filterIsInstance<SingleStatusResourceData>()
            .first { it.valid && it.attribute is IETFStatusPolicyAttribute && it.attribute.getAllowedValues() == listOf(0u) }
        val w3cOnly = w3c.holderCredential
        val ietfStatus = ietf.holderCredential.getValue("status").jsonObject
        val ietfUri = ietfStatus.getValue("status_list").jsonObject.getValue("uri").jsonPrimitive.content
        val mixed = JsonObject(w3cOnly + ("status" to ietfStatus))
        val issuingCaEvidence = listOf(VerifiedStatusSignerTrust.IssuingCa(MsoStatusTestIssuer.create().ca.encodedPem))
        val policies = listOf(StatusPolicy(w3cArgument), StatusPolicy())
        for (claims in listOf(w3cOnly, mixed)) {
            val credential = CredentialParser.parseOnly(jsonModule.encodeToString(claims))
            var w3cCalls = 0
            val configured = StatusListSignerAuthorizer { _ ->
                w3cCalls++
                true
            }
            var ietfCalls = 0
            val ietfOnly = StatusListSignerAuthorizer { request ->
                assertEquals(ietfUri, request.statusListUri)
                ietfCalls++
                true
            }
            verifyWithAttributes(credential, w3cArgument, ietfOnly, configured).getOrThrow()
            assertEquals(1, w3cCalls)
            assertEquals(0, ietfCalls)
            w3cCalls = 0
            verifyWithAttributes(credential, AutoStatusPolicyAttribute(), ietfOnly, configured).getOrThrow()
            assertEquals(1, w3cCalls)
            assertEquals(if (claims == mixed) 1 else 0, ietfCalls)

            val w3cRequestAuthorizer = StatusListSignerAuthorizer { request -> request.statusListUri != ietfUri }
            val context = PolicyExecutionContext(
                mapOf(PolicyServiceKey.STATUS_LIST_SIGNER_AUTHORIZER to w3cRequestAuthorizer),
            )
            for (policy in policies) {
                val denied = policy.verifyWithStatusSignerTrust(credential, PolicyExecutionContext.Empty, issuingCaEvidence)
                assertTrue(denied.isFailure)
                assertTrue(denied.exceptionOrNull()?.message.orEmpty().contains("status-list", ignoreCase = true))
                policy.verifyWithStatusSignerTrust(credential, context, issuingCaEvidence).getOrThrow()
            }
        }
    }

    @Test
    fun `automatic status policy validates the existing format and failure matrix`() = runTest {
        for ((group, resources) in server.credentials) {
            for (resource in resources) {
                val context = resource.data
                // Custom-valued entries have explicit acceptance rules, covered by verify above.
                val attributes = when (context) {
                    is SingleStatusResourceData -> listOf(context.attribute)
                    is MultiStatusResourceData -> context.attribute
                }
                if (attributes.any { it.getAllowedValues() != listOf(0u) }) continue
                val credential = CredentialParser.parseOnly(jsonModule.encodeToString(context.holderCredential))
                val result = StatusPolicy().verify(credential)
                assertEquals(context.valid && group != "revocationlist2020", result.isSuccess, "$group/${resource.id}: ${result.exceptionOrNull()?.message}")
            }
        }
    }

    @Test
    fun `automatic detection preserves explicit nonzero acceptance values`() = runTest {
        val context = server.credentials.getValue("bitstringstatuslist")
            .first { it.id.contains("custom-valid") }.data as SingleStatusResourceData
        val credential = CredentialParser.parseOnly(jsonModule.encodeToString(context.holderCredential))
        assertTrue(StatusPolicy().verify(credential).isFailure)
        val result = StatusPolicy(AutoStatusPolicyAttribute(values = context.attribute.getAllowedValues())).verify(credential)
        assertTrue(result.isSuccess, result.exceptionOrNull()?.message)
        val values = context.attribute.getAllowedValues().joinToString(",")
        val policies = Json.decodeFromString<VCPolicyList>("""[{"policy":"credential-status","argument":{"values":[$values]}}]""")
        assertTrue(policies.policies.single().verify(credential).isSuccess)
    }

    @Test
    fun `automatic detection rejects unsupported siblings beside a clear token status list`() = runTest {
        val context = server.credentials.values.flatten().map { it.data }
            .filterIsInstance<SingleStatusResourceData>()
            .first { it.valid && "status" in it.holderCredential }
        val original = context.holderCredential
        assertTrue(StatusPolicy().verify(CredentialParser.parseOnly(jsonModule.encodeToString(original))).isSuccess)
        val withSibling = JsonObject(original + ("status" to JsonObject(
            original.getValue("status").jsonObject + ("unsupported_method" to JsonObject(emptyMap()))
        )))
        val result = StatusPolicy().verify(CredentialParser.parseOnly(jsonModule.encodeToString(withSibling)))
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("unsupported_method"))
    }

    @Test
    fun `automatic mdoc status rejects unsupported siblings while explicit IETF still evaluates its list`() = runTest {
        val issuer = MsoStatusTestIssuer.create()
        StatusListTestServer("application/statuslist+cwt").use { endpoint ->
            endpoint.body = issuer.statusList(endpoint.uri, value = 0u)
            val status = Status(statusList = Status.StatusListInfo(0u, UniformResourceIdentifier(endpoint.uri)))
            val verified = StatusPolicy().verify(issuer.credential(status))
            assertTrue(verified.isSuccess, verified.exceptionOrNull()?.message)
            val credential = issuer.credential(status.copy(type = "UnsupportedStatus",
                uri = UniformResourceIdentifier("https://status.example/etsi")))
            val result = StatusPolicy().verify(credential)
            assertTrue(result.isFailure, "Unsupported MSO members must not disappear during extraction")
            assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("type"))
            val explicit = StatusPolicy(IETFStatusPolicyAttribute(value = 0u)).verify(credential)
            assertTrue(explicit.isSuccess, explicit.exceptionOrNull()?.message)
            val unknown = issuer.credential(status, extraStatusMembers = mapOf("future_mechanism" to CborMap(emptyMap())))
            val unknownResult = StatusPolicy().verify(unknown)
            assertTrue(unknownResult.isFailure)
            assertTrue(unknownResult.exceptionOrNull()?.message.orEmpty().contains("future_mechanism"))
            val explicitUnknown = StatusPolicy(IETFStatusPolicyAttribute(value = 0u)).verify(unknown)
            assertTrue(explicitUnknown.isSuccess, explicitUnknown.exceptionOrNull()?.message)
        }
    }

    companion object {

        private val server = StatusCredentialTestServer()

        @JvmStatic
        fun verify(): Stream<Arguments> = server.credentials.values.flatten().map { it.data }.stream().map { arguments(it) }
    }
}
