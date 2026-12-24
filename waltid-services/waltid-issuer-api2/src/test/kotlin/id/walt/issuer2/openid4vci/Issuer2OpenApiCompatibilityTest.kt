package id.walt.issuer2.openid4vci

import id.walt.commons.web.modules.OpenApiModule
import id.walt.commons.config.ConfigManager
import id.walt.commons.persistence.InMemoryPersistence
import id.walt.issuer2.application.Issuer2Module
import id.walt.issuer2.configurePlugins
import id.walt.issuer2.repository.ConfiguredCredentialStatusConsumptionRepository
import id.walt.issuer2.repository.CredentialStatusConsumption
import id.walt.issuer2.controller.openapi.Issuer2RequestExamples
import id.walt.issuer2.models.CredentialOfferCreateRequest
import id.walt.issuer2.models.CredentialOfferRequestBody
import id.walt.issuer2.models.MultiCredentialOfferCreateRequest
import id.walt.issuer2.testsupport.*
import io.github.smiley4.ktoropenapi.OpenApi
import io.github.smiley4.ktoropenapi.openApi
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.*
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import kotlin.test.*
import kotlin.time.Duration

/**
 * Matches the content-negotiation JSON installed by the shipped service
 * (`explicitNulls = false`, unknown keys rejected).
 */
private val shippedIssuer2Json = Json {
    explicitNulls = false
    encodeDefaults = true
}

class Issuer2OpenApiCompatibilityTest {
    @AfterEach
    fun clear() = clearIssuer2TestEnvironment()

    @Test
    fun `generated OpenAPI describes both offer contracts and both public session shapes without a discriminator`() = testApplication {
        application {
            install(OpenApi) {
                schemas { generator = OpenApiModule.createGenerator() }
                examples { exampleEncoder = OpenApiModule.createExampleEncoder() }
            }
            routing { route("api.json") { openApi() } }
        }
        installIssuer2WithConfigFiles()
        val specification = Json.parseToJsonElement(apiClient().get("/api.json").bodyAsText()).jsonObject
        val schemas = specification.getValue("components").jsonObject.getValue("schemas").jsonObject
        fun resolve(schema: JsonElement): JsonObject = schema.jsonObject.let {
            it["\$ref"]?.jsonPrimitive?.content?.substringAfterLast('/')?.let { name -> schemas.getValue(name).jsonObject } ?: it
        }
        fun body(operation: JsonObject) = operation.getValue("content").jsonObject
            .getValue("application/json").jsonObject.getValue("schema")
        val paths = specification.getValue("paths").jsonObject
        for (path in listOf("/issuer2/profiles", "/issuer2/profiles/{profileId}")) {
            val profileExamples = paths.getValue(path).jsonObject.getValue("get").jsonObject
                .getValue("responses").jsonObject.getValue("200").jsonObject
                .getValue("content").jsonObject.getValue("application/json").jsonObject
                .getValue("examples").jsonObject
            assertTrue(profileExamples.isNotEmpty())
            val redactedKey = buildJsonObject { put("type", "redacted") }
            for (example in profileExamples.values) {
                val value = example.jsonObject.getValue("value")
                val profiles = if (value is JsonArray) value else listOf(value)
                assertTrue(profiles.isNotEmpty())
                profiles.forEach {
                    assertTrue(it.jsonObject["issuerKey"] == redactedKey, "Expected a redacted signing key in $path example")
                }
            }
        }
        val challenge = paths.getValue("/openid4vci/challenge").jsonObject.getValue("post").jsonObject
        assertFalse(challenge.containsKey("requestBody"), "Challenge endpoint accepts an empty body")
        val challengeResponses = challenge.getValue("responses").jsonObject
        assertTrue(challengeResponses.keys.containsAll(setOf("200", "404", "500")))
        val challengeBody = resolve(body(challengeResponses.getValue("200").jsonObject))
        assertTrue("attestation_challenge" in challengeBody.getValue("properties").jsonObject)
        for (endpoint in listOf("par", "token")) {
            val responses = paths.getValue("/openid4vci/$endpoint").jsonObject.getValue("post").jsonObject
                .getValue("responses").jsonObject
            val badRequest = responses.getValue("400").jsonObject
            assertTrue("OAuth-Client-Attestation-Challenge" in badRequest.getValue("headers").jsonObject)
            assertTrue(badRequest.toString().contains("use_attestation_challenge"))
        }
        for (endpoint in listOf("par", "token", "credential", "deferred_credential", "notification")) {
            val responses = paths.getValue("/openid4vci/$endpoint").jsonObject.getValue("post").jsonObject.getValue("responses").jsonObject
            val unavailable = responses.getValue("503").jsonObject
            assertTrue("error" in resolve(body(unavailable)).getValue("properties").jsonObject, endpoint)
            assertTrue(unavailable.toString().contains("temporarily_unavailable"), endpoint)
            if (endpoint in listOf("credential", "deferred_credential", "notification")) {
                val challenge = responses.getValue("401").jsonObject.getValue("headers").jsonObject.getValue("WWW-Authenticate")
                assertTrue(challenge.toString().contains("invalid_dpop_proof"), endpoint)
            }
        }
        val offer = paths.getValue("/issuer2/credential-offers").jsonObject.getValue("post").jsonObject
        val requests = resolve(body(offer.getValue("requestBody").jsonObject)).getValue("anyOf").jsonArray.map(::resolve)
        assertEquals(2, requests.size)
        assertTrue(requests.any { "profileId" in it.getValue("properties").jsonObject })
        assertTrue(requests.any { "credentials" in it.getValue("properties").jsonObject })
        requests.forEach {
            assertFalse(it.containsKey("discriminator"), it.toString())
            assertFalse(it.getValue("properties").jsonObject.containsKey("type"), it.toString())
        }
        val examples = offer.getValue("requestBody").jsonObject.getValue("content").jsonObject
            .getValue("application/json").jsonObject.getValue("examples").jsonObject
        val statusExamples = examples.filterKeys { "status" in it }
        assertEquals(8, statusExamples.size)
        assertEquals(3, statusExamples.keys.count { "preallocated status groups" in it })
        statusExamples.values.forEach { example ->
            val value = example.jsonObject.getValue("value").jsonObject
            val statuses = if ("profileId" in value) {
                val request = Json.decodeFromJsonElement<CredentialOfferCreateRequest>(value)
                listOf(assertNotNull(request.runtimeOverrides?.credentialStatus))
            } else {
                val request = Json.decodeFromJsonElement<MultiCredentialOfferCreateRequest>(value)
                request.credentials.map { assertNotNull(it.runtimeOverrides?.credentialStatus) }
            }
            assertEquals(statuses.size, statuses.distinct().size)
        }
        val webhookExample = examples.getValue(
            "[pre-authorized][single][by-reference][webhook runtime override]"
        ).jsonObject.getValue("value")
        val webhookRequest = Json.decodeFromJsonElement<CredentialOfferCreateRequest>(webhookExample)
        val webhook = assertNotNull(webhookRequest.runtimeOverrides?.notifications?.webhook)
        assertEquals("https://example.com/webhook/issuance-status", webhook.url)
        assertEquals(8, webhook.retryPolicy.maxAttempts)
        assertEquals(2, webhook.retryPolicy.initialBackoffSeconds)
        assertEquals(120, webhook.retryPolicy.maxBackoffSeconds)
        assertEquals(2.0, webhook.retryPolicy.backoffMultiplier)
        val responses = resolve(body(offer.getValue("responses").jsonObject.getValue("201").jsonObject))
            .getValue("anyOf").jsonArray.map(::resolve)
        assertEquals(1, responses.count { "profileId" in it.getValue("properties").jsonObject })
        assertTrue(responses.none { "credentials" in it.getValue("properties").jsonObject })
        val session = paths.getValue("/issuer2/sessions/{sessionId}").jsonObject.getValue("get").jsonObject
        val sessionShapes = resolve(body(session.getValue("responses").jsonObject.getValue("200").jsonObject))
            .getValue("anyOf").jsonArray.map(::resolve)
        assertTrue(sessionShapes.any { "profileId" in it.getValue("properties").jsonObject })
        assertTrue(sessionShapes.any { "issuanceRequests" in it.getValue("properties").jsonObject })
        fun enumValues(schema: JsonElement): Set<String> {
            val resolved = resolve(schema)
            val direct = resolved["enum"]?.jsonArray.orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull }
            val composed = listOf("allOf", "anyOf", "oneOf").flatMap { resolved[it]?.jsonArray.orEmpty() }
            return direct.toSet() + composed.flatMap { enumValues(it) }
        }
        val notificationFields = setOf("walletNotificationId", "walletNotificationEvent", "walletNotificationEventDescription")
        for (shape in sessionShapes) {
            val properties = shape.getValue("properties").jsonObject
            assertFalse("credentialStatusIssuance" in properties)
            assertFalse("issuanceClaimId" in properties)
            val report = if ("issuanceResults" in properties) {
                val results = resolve(properties.getValue("issuanceResults"))
                resolve(results.getValue("additionalProperties")).getValue("properties").jsonObject
            } else properties
            assertTrue(report.keys.containsAll(notificationFields), report.toString())
            assertFalse("walletNotification" in report, "Storage-only notification model must not appear in Swagger")
            assertEquals(
                setOf("credential_accepted", "credential_failure", "credential_deleted"),
                enumValues(report.getValue("walletNotificationEvent")),
                report.getValue("walletNotificationEvent").toString(),
            )
        }
        assertFalse(specification.toString().contains("CredentialOfferCredentialResponse"))
    }

    @Test
    fun `OAuth discovery schema exposes optional signed metadata in JSON and signing failure`() = testApplication {
        application {
            install(OpenApi) {
                schemas { generator = OpenApiModule.createGenerator() }
                examples { exampleEncoder = OpenApiModule.createExampleEncoder() }
            }
            routing { route("api.json") { openApi() } }
        }
        installIssuer2WithConfigFiles()
        val specification = Json.parseToJsonElement(apiClient().get("/api.json").bodyAsText()).jsonObject
        val operation = specification.getValue("paths").jsonObject
            .getValue("/.well-known/oauth-authorization-server/openid4vci").jsonObject.getValue("get").jsonObject
        val responses = operation.getValue("responses").jsonObject
        assertTrue("500" in responses, "OAuth discovery must document metadata signing failures")
        val content = responses.getValue("200").jsonObject.getValue("content").jsonObject
        assertEquals(setOf("application/json"), content.keys)
        val schemaRef = content.getValue("application/json").jsonObject.getValue("schema").jsonObject
        val schema = schemaRef["\$ref"]?.jsonPrimitive?.content?.substringAfterLast('/')?.let {
            specification.getValue("components").jsonObject.getValue("schemas").jsonObject.getValue(it).jsonObject
        } ?: schemaRef
        assertTrue("signed_metadata" in schema.getValue("properties").jsonObject)
        assertFalse(schema["required"]?.jsonArray.orEmpty().any { it.jsonPrimitive.content == "signed_metadata" })
    }

    @Test
    fun `published credential-offer examples are the kotlinx request bodies and the API accepts them`() = testApplication {
        application {
            install(OpenApi) {
                schemas { generator = OpenApiModule.createGenerator() }
                examples { exampleEncoder = OpenApiModule.createExampleEncoder() }
            }
            routing { route("api.json") { openApi() } }
        }
        installStatusExampleIssuer()
        val client = apiClient()
        val specification = Json.parseToJsonElement(client.get("/api.json").bodyAsText()).jsonObject
        val examples = specification.getValue("paths").jsonObject
            .getValue("/issuer2/credential-offers").jsonObject
            .getValue("post").jsonObject
            .getValue("requestBody").jsonObject
            .getValue("content").jsonObject
            .getValue("application/json").jsonObject
            .getValue("examples").jsonObject
        val expectedExamples = Issuer2RequestExamples.credentialOfferRequestExamples()
        assertEquals(expectedExamples.map { it.first }.toSet(), examples.keys)

        expectedExamples.forEach { (name, request) ->
            val published = examples.getValue(name).jsonObject.getValue("value")
            assertEquals(expectedExampleJson(request), published, name)
            val response = client.post("/issuer2/credential-offers") {
                contentType(ContentType.Application.Json)
                setBody(published.toString())
            }
            assertEquals(HttpStatusCode.Created, response.status, "$name\n${response.bodyAsText()}")
        }
    }
}

/** Exercise every published body with an injected durable-store stand-in, including Redis-only examples. */
private fun ApplicationTestBuilder.installStatusExampleIssuer() {
    loadIssuer2ConfigFiles()
    val module = Issuer2Module(
        ConfigManager.getConfig(), ConfigManager.getConfig(), ConfigManager.getConfig(),
        credentialStatusConsumptionRepository = ConfiguredCredentialStatusConsumptionRepository(
            InMemoryPersistence<CredentialStatusConsumption>("openapi-status-examples", Duration.INFINITE),
            durable = true,
        ),
    )
    application {
        install(ContentNegotiation) { json(shippedIssuer2Json) }
        installIssuer2AuthenticationForTests()
        configurePlugins()
        routing {
            module.managementController.register(this)
            module.openId4VciController.register(this)
        }
    }
}

private fun expectedExampleJson(request: CredentialOfferRequestBody): JsonElement = when (request) {
    is CredentialOfferCreateRequest -> OpenApiModule.openApiExampleJson.encodeToJsonElement(
        CredentialOfferCreateRequest.serializer(),
        request,
    )
    is MultiCredentialOfferCreateRequest -> OpenApiModule.openApiExampleJson.encodeToJsonElement(
        MultiCredentialOfferCreateRequest.serializer(),
        request,
    )
}
