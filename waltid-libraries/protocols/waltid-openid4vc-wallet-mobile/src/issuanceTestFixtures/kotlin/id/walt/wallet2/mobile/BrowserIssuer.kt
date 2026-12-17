package id.walt.wallet2.mobile

import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.keys.EcCurve
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeySpec
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.wallet2.stores.inmemory.InMemoryCredentialStore
import id.walt.wallet2.stores.inmemory.InMemoryDidStore
import id.walt.wallet2.stores.inmemory.InMemoryIssuanceSessionStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive

/** Controlled browser issuer. A new wallet reopens the same session and key stores. */
public class BrowserIssuer {
    private val records = InMemoryIssuanceSessionStore()
    private val keys = InMemoryPolicyAwareWalletKeyStore()
    private val calls = mutableListOf<String>()
    public val insecureCalls: Int get() = calls.count { !it.startsWith("https://") }
    public val exchanges: Int get() = calls.count { it.endsWith("/token") }
    public val deliveries: Int get() = calls.count { it.endsWith("/credential") }
    public var issuer: String = "https://issuer.example"
    public var server: String = "https://server.example"
    public var unsafeField: String? = null
    internal var credential: String? = null

    public var authorizationQuery: String = "lang=en"
    public var advertisesIssuer: Boolean = false
    public var requiresDid: Boolean = false

    public suspend fun openWallet(): Wallet = openWallet(emptySet())

    internal suspend fun openWallet(origins: Set<String>): Wallet {
        if (keys.getCrypto2Key("holder") == null) {
            val key = CryptoRuntime(defaultSoftwareKeyProviders()).generateSoftwareKey(
                GenerateSoftwareKeyRequest(KeyId("holder"), KeySpec.Ec(EcCurve.P256), setOf(KeyUsage.SIGN, KeyUsage.VERIFY))
            )
            keys.addCrypto2Key(key)
        }
        return Wallet("browser", keyStore = keys, credentialStore = InMemoryCredentialStore(),
            didStore = InMemoryDidStore(), issuanceSessionStore = records, issuanceHttpClient = client(),
            developmentHttpOrigins = origins)
    }

    private fun endpoint(field: String, url: String): String =
        if (unsafeField == field) url.replace("https://", "http://") else url

    private fun client() = HttpClient(MockEngine) {
        engine { addHandler { request ->
            calls += request.url.toString()
            val body = when (request.url.encodedPath) {
                "/redirect" -> return@addHandler respond("", HttpStatusCode.Found,
                    headersOf(HttpHeaders.Location, "http://offers.example/offer"))
                "/offer" -> """{"credential_issuer":"$issuer","credential_configuration_ids":["identity"]}"""
                "/.well-known/openid-credential-issuer" -> """
                    {"credential_issuer":"$issuer","authorization_servers":["$server"],
                     "credential_endpoint":"${endpoint("credential", "$issuer/credential")}",
                     "deferred_credential_endpoint":"${endpoint("deferred", "$issuer/deferred")}",
                     "nonce_endpoint":"${endpoint("nonce", "$issuer/nonce")}",
                     "notification_endpoint":"${endpoint("notification", "$issuer/notification")}",
                     "credential_configurations_supported":{"identity":{"format":"dc+sd-jwt","vct":"identity"
                     ${if (requiresDid) ""","cryptographic_binding_methods_supported":["did:key"],"proof_types_supported":{"jwt":{"proof_signing_alg_values_supported":["ES256"]}}""" else ""}}}}
                """
                "/.well-known/oauth-authorization-server" -> """
                    {"issuer":"$server","response_types_supported":["code"],
                     "authorization_response_iss_parameter_supported":$advertisesIssuer,
                     "authorization_details_types_supported":["openid_credential"],
                     "authorization_endpoint":"${endpoint("authorization", "$server/authorize?$authorizationQuery")}",
                     "token_endpoint":"${endpoint("token", "$server/token")}",
                     "challenge_endpoint":"${endpoint("challenge", "$server/challenge")}"
                     ${if (unsafeField == "par") ""","pushed_authorization_request_endpoint":"http://server.example/par"""" else ""}}
                """
                "/token" -> """{"access_token":"access","token_type":"Bearer"}"""
                "/nonce" -> """{"c_nonce":"nonce"}"""
                "/credential" -> credential?.let { """{"credentials":[{"credential":${JsonPrimitive(it)}}]}""" }
                    ?: return@addHandler respond("""{"transaction_id":"delivery","interval":5}""",
                        HttpStatusCode.Accepted, headersOf(HttpHeaders.ContentType, "application/json"))
                else -> error("Unexpected browser issuer request")
            }
            respond(body.trimIndent(), headers = headersOf(HttpHeaders.ContentType, "application/json"))
        } }
        install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
    }
}
