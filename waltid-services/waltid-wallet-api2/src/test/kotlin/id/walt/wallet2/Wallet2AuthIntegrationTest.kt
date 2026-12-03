package id.walt.wallet2

import id.walt.commons.featureflag.CommonsFeatureCatalog
import id.walt.commons.config.ConfigManager
import id.walt.commons.featureflag.FeatureConfig
import id.walt.commons.testing.E2ETest
import id.walt.commons.web.modules.AuthenticationServiceModule
import id.walt.crypto.keys.DirectSerializedKey
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto.utils.Base64Utils.decodeFromBase64Url
import id.walt.did.dids.DidService
import id.walt.ktorauthnz.sessions.AuthSessionInformation
import id.walt.ktorauthnz.accounts.identifiers.methods.EmailIdentifier
import id.walt.ktorauthnz.sessions.AuthSessionStatus
import id.walt.wallet2.auth.RegisterRequest
import id.walt.wallet2.auth.RegisterResponse
import id.walt.wallet2.auth.configureWallet2Auth
import id.walt.wallet2.server.handlers.WalletCreatedResponse
import id.walt.wallet2.server.handlers.CreateWalletRequest
import id.walt.ktorauthnz.auth.ktorAuthnz
import io.ktor.client.call.*
import io.ktor.client.request.*
import io.ktor.http.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Integration tests for the OSS Wallet2 optional auth feature.
 *
 * Verifies the full auth lifecycle:
 * 1. Register an account
 * 2. Login and obtain a JWT token (not an opaque token)
 * 3. JWT carries an `exp` claim matching [OSSWallet2AuthConfig.tokenExpiry]
 * 4. Create a wallet while authenticated → wallet is auto-linked to account
 * 5. List wallets for account → created wallet is present
 * 6. Access wallet with valid token → 200
 * 7. Access wallet without token → 401
 * 8. Second account cannot access first account's wallet → 403
 * 9. Logout returns 200 (JWT tokens are stateless; exp governs validity)
 */
class Wallet2AuthIntegrationTest {

    private val host = "127.0.0.1"
    private val port = freePort()

    @Test
    fun testAuthFlow() {
        // Generate a fresh secp256r1 key for this test run.
        // In production, operators generate once and embed in config so all replicas share the same key.
        val signingKey = runBlocking { JWKKey.generate(KeyType.secp256r1) }

        val authConfig = OSSWallet2AuthConfig(
            signingKey = DirectSerializedKey(signingKey),
            tokenExpiry = 1.hours  // shorter than default to make expiry observable in test
        )

        // Reset the in-memory wallet store between tests so port reuse is safe
        OSSWallet2Service.configureInMemory()

        E2ETest(host, port, failEarly = true).testBlock(
            features = listOf(OSSWallet2FeatureCatalog),
            featureAmendments = mapOf(
                // Set customAuthentication before AuthenticationServiceModule.enable() runs.
                CommonsFeatureCatalog.authenticationServiceFeature to suspend {
                    AuthenticationServiceModule.AuthenticationServiceConfig.customAuthentication = {
                        ktorAuthnz("ktor-authnz") { }
                    }
                }
            ),
            preload = {
                ConfigManager.preloadConfig("_features", FeatureConfig(enabledFeatures = listOf("auth")))
                ConfigManager.preloadConfig(
                    "wallet-service",
                    OSSWallet2ServiceConfig(publicBaseUrl = Url("http://$host:$port"))
                )
                // Load this through configureWallet2Auth(), as production startup does.
                ConfigManager.preloadConfig("auth", authConfig)
            },
            init = { DidService.minimalInit() },
            module = {
                val loadedAuthConfig = runBlocking { configureWallet2Auth() }
                wallet2Module(withPlugins = false, authConfig = loadedAuthConfig)
            },
        ) {
            val http = testHttpClient()

            val registrationExample = testAndReturn("OpenAPI documents registration request and responses") {
                val spec = http.get("/api.json").also { assertEquals(HttpStatusCode.OK, it.status) }
                    .body<JsonObject>()
                fun resolveSchema(schema: JsonObject): JsonObject {
                    val ref = schema["\$ref"]?.jsonPrimitive?.content ?: return schema
                    return spec["components"]!!.jsonObject["schemas"]!!.jsonObject[ref.substringAfterLast('/')]!!.jsonObject
                }
                val operation = spec["paths"]!!.jsonObject["/auth/register"]!!.jsonObject["post"]!!.jsonObject
                val request = operation["requestBody"]!!.jsonObject
                assertEquals(true, request["required"]!!.jsonPrimitive.boolean)
                val content = request["content"]!!.jsonObject["application/json"]!!.jsonObject
                val schema = resolveSchema(content["schema"]!!.jsonObject)
                val properties = schema["properties"]!!.jsonObject
                assertEquals(setOf("email", "password"), properties.keys)
                properties.values.forEach { assertEquals("string", it.jsonObject["type"]!!.jsonPrimitive.content) }
                assertTrue(schema["required"]!!.jsonArray.map { it.jsonPrimitive.content }.containsAll(properties.keys))
                val responses = operation["responses"]!!.jsonObject
                assertNotNull(responses["400"], "Registration must document validation errors")
                val createdSchema = responses["201"]!!.jsonObject["content"]!!.jsonObject["application/json"]!!
                    .jsonObject["schema"]!!.jsonObject
                assertEquals(setOf("accountId"), resolveSchema(createdSchema)["properties"]!!.jsonObject.keys)
                val conflictSchema = responses["409"]!!.jsonObject["content"]!!.jsonObject["text/plain"]!!
                    .jsonObject["schema"]!!.jsonObject
                assertEquals("string", resolveSchema(conflictSchema)["type"]!!.jsonPrimitive.content)
                val example = content["examples"]!!.jsonObject.values.first().jsonObject["value"]!!
                Json.decodeFromJsonElement<RegisterRequest>(example)
            }
            val email = registrationExample.email
            val password = registrationExample.password

            testAndReturn("Malformed emails return 400 without creating an account") {
                val invalidEmails = listOf(
                    "", " ", "alice", "alice.example.com", "@example.com", "alice@", "alice@localhost",
                    "alice@@example.com", "alice smith@example.com", " alice@example.com", "alice@example.com ",
                    "alice@example.com\n", ".alice@example.com", "alice.@example.com", "alice..smith@example.com",
                    "alice@-example.com", "alice@example-.com", "alice@example..com", "alice@exam_ple.com",
                    "a".repeat(65) + "@example.com", "alice@" + "a".repeat(64) + ".com",
                    "alice@" + List(4) { "a".repeat(63) }.joinToString("."),
                )
                for (invalidEmail in invalidEmails) {
                    val response = http.post("/auth/register") {
                        setBody(RegisterRequest(invalidEmail, password))
                    }
                    assertEquals(HttpStatusCode.BadRequest, response.status, "Accepted malformed email: $invalidEmail")
                    assertEquals("A valid email address is required", response.body<JsonObject>()["message"]!!.jsonPrimitive.content)
                    assertNull(OSSWallet2Service.accountStore.lookupAccountUuid(EmailIdentifier(invalidEmail)))
                }
            }
            testAndReturn("Short or blank passwords return 400 without reserving the email") {
                for (invalidPassword in listOf("", "a", "1234567", " ".repeat(8))) {
                    val response = http.post("/auth/register") {
                        setBody(RegisterRequest(email, invalidPassword))
                    }
                    assertEquals(HttpStatusCode.BadRequest, response.status)
                    assertEquals(
                        "Password must contain at least 8 characters and must not be blank",
                        response.body<JsonObject>()["message"]!!.jsonPrimitive.content,
                    )
                    assertNull(OSSWallet2Service.accountStore.lookupAccountUuid(EmailIdentifier(email)))
                }
            }

            // 1. Register
            testAndReturn("Register account") {
                http.post("/auth/register") {
                    setBody(registrationExample)
                }.also { assertEquals(HttpStatusCode.Created, it.status) }
                    .body<RegisterResponse>().also { assertTrue(it.accountId.isNotBlank()) }
            }
            testAndReturn("Duplicate registration returns 409") {
                http.post("/auth/register") {
                    setBody(registrationExample)
                }.also {
                    assertEquals(HttpStatusCode.Conflict, it.status)
                    assertEquals("Account '$email' already exists", it.body<String>())
                }
            }

            // 2. Login → obtain JWT token
            val token = testAndReturn("Login → JWT token issued") {
                http.post("/auth/emailpass") {
                    setBody(mapOf("email" to email, "password" to password))
                }.also { assertEquals(HttpStatusCode.OK, it.status) }
                    .body<AuthSessionInformation>()
                    .also {
                        assertEquals(AuthSessionStatus.SUCCESS, it.status)
                        assertNotNull(it.token, "Login succeeded but no token was returned")
                        // Verify it is a JWT (three dot-separated Base64url segments)
                        val parts = it.token!!.split(".")
                        assertEquals(3, parts.size, "Expected a 3-part JWT, got: ${it.token}")
                    }
                    .token!!
            }

            // 3. Verify JWT exp claim matches tokenExpiry (within 30 s execution tolerance)
            testAndReturn("JWT carries exp claim matching tokenExpiry") {
                val b64Payload = token.split(".")[1]
                val payloadJson = b64Payload.decodeFromBase64Url().decodeToString()
                val payload = Json.parseToJsonElement(payloadJson).jsonObject
                assertNotNull(payload["exp"], "JWT payload must contain 'exp' claim")
                val expEpoch = payload["exp"]!!.toString().toLong()
                val nowEpoch = System.currentTimeMillis() / 1000
                val delta = (expEpoch - nowEpoch).seconds
                val tolerance = 30.seconds
                assertTrue(
                    delta in (1.hours - tolerance)..(1.hours + tolerance),
                    "exp delta=$delta, expected ~1h (tokenExpiry=1h)"
                )
            }

            testAndReturn("Named stores are not exposed in authenticated mode") {
                http.get("/stores/keys") { bearerAuth(token) }
                    .also { assertEquals(HttpStatusCode.NotFound, it.status) }
            }

            testAndReturn("Authenticated wallet cannot attach a global named store") {
                http.post("/wallet") {
                    bearerAuth(token)
                    setBody(CreateWalletRequest(keyStoreIds = listOf("foreign-store")))
                }.also { assertEquals(HttpStatusCode.BadRequest, it.status) }
            }

            // 4. Create wallet while authenticated → auto-linked to account
            val walletId = testAndReturn("Create wallet (authenticated)") {
                http.post("/wallet") {
                    bearerAuth(token)
                    setBody(CreateWalletRequest())
                }.also { assertEquals(HttpStatusCode.Created, it.status) }
                    .body<WalletCreatedResponse>().walletId
            }

            // 5. Account info → wallet appears in owned wallet list
            testAndReturn("Wallet listed under account") {
                val walletIds = http.get("/auth/account/wallets") {
                    bearerAuth(token)
                }.also { assertEquals(HttpStatusCode.OK, it.status) }
                    .body<List<String>>()
                assertTrue(walletId in walletIds, "Expected $walletId in $walletIds")
            }

            // 6. Access wallet with valid token → 200
            testAndReturn("Access wallet with valid token") {
                http.get("/wallet/$walletId") {
                    bearerAuth(token)
                }.also { assertEquals(HttpStatusCode.OK, it.status) }
            }

            // 7. Access wallet without token → 401
            testAndReturn("Access wallet without token → 401") {
                http.get("/wallet/$walletId")
                    .also { assertEquals(HttpStatusCode.Unauthorized, it.status) }
            }

            // 8. Register a second account; verify it cannot access the first account's wallet
            val email2 = "bob+wallet@accounts.example.com"
            val password2 = "hunter2!" // The minimum accepted length is 8 characters.
            testAndReturn("Register second account") {
                http.post("/auth/register") {
                    setBody(RegisterRequest(email = email2, password = password2))
                }.also { assertEquals(HttpStatusCode.Created, it.status) }
            }
            val token2 = testAndReturn("Login as second account") {
                http.post("/auth/emailpass") {
                    setBody(mapOf("email" to email2, "password" to password2))
                }.body<AuthSessionInformation>().token!!
            }
            testAndReturn("Wallet listing is scoped to the authenticated account") {
                val ownedWallets = http.get("/wallet") { bearerAuth(token) }
                    .also {
                        assertEquals(HttpStatusCode.OK, it.status)
                        assertEquals("no-store", it.headers[HttpHeaders.CacheControl])
                    }
                    .body<List<String>>()
                assertEquals(listOf(walletId), ownedWallets)

                val emptyAccountWallets = http.get("/wallet") { bearerAuth(token2) }
                    .also {
                        assertEquals(HttpStatusCode.OK, it.status)
                        assertEquals("no-store", it.headers[HttpHeaders.CacheControl])
                    }
                    .body<List<String>>()
                assertEquals(emptyList(), emptyAccountWallets)
            }
            testAndReturn("Wallet listing without a token returns 401") {
                assertEquals(HttpStatusCode.Unauthorized, http.get("/wallet").status)
            }
            testAndReturn("Second account cannot access first account's wallet → 403") {
                http.get("/wallet/$walletId") {
                    bearerAuth(token2)
                }.also { assertEquals(HttpStatusCode.Forbidden, it.status) }
            }
            testAndReturn("Second account cannot link first account's wallet → 403") {
                http.post("/auth/account/wallets/$walletId") {
                    bearerAuth(token2)
                }.also { assertEquals(HttpStatusCode.Forbidden, it.status) }
            }
            testAndReturn("Second account cannot delete first account's wallet → 403") {
                http.delete("/wallet/$walletId") {
                    bearerAuth(token2)
                }.also { assertEquals(HttpStatusCode.Forbidden, it.status) }
                http.get("/wallet/$walletId") {
                    bearerAuth(token)
                }.also { assertEquals(HttpStatusCode.OK, it.status) }
            }

            // 9. Logout returns 200 (JWTs are stateless; the token remains valid until exp)
            testAndReturn("Logout returns 200") {
                http.post("/auth/logout") {
                    bearerAuth(token)
                }.also { assertEquals(HttpStatusCode.OK, it.status) }
            }
        }
    }
}
