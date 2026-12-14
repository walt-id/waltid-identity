@file:OptIn(ExperimentalSerializationApi::class, ExperimentalUnsignedTypes::class)

package id.walt.policies2.vc.status.status

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.CborMap
import id.walt.credentials.CredentialParser
import id.walt.credentials.status.MsoStatusTestIssuer
import id.walt.credentials.status.StatusListTestServer
import id.walt.mdoc.objects.mso.Status
import id.walt.mdoc.objects.mso.UniformResourceIdentifier
import id.walt.policies2.vc.policies.status.model.IETFEntry
import id.walt.policies2.vc.policies.status.model.IETFStatusPolicyAttribute
import kotlinx.serialization.json.decodeFromJsonElement
import id.walt.policies2.vc.VCPolicyList
import id.walt.policies2.vc.policies.StatusPolicy
import id.walt.policies2.vc.policies.PolicyExecutionContext
import id.walt.policies2.vc.policies.PolicyServiceKey
import id.walt.policies2.vc.policies.status.model.AutoStatusPolicyAttribute
import id.walt.policies2.vc.policies.status.model.W3CStatusPolicyAttribute
import id.walt.policies2.vc.policies.status.model.W3CStatusPolicyListArguments
import id.walt.policies2.vc.policies.status.signature.StatusListSignerAuthorizer
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.Arguments.arguments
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
