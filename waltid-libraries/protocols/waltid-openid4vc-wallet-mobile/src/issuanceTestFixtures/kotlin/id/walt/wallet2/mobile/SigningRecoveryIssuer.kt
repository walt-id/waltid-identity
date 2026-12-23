package id.walt.wallet2.mobile

import id.walt.crypto2.keys.toPublicJwk
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.keys.*
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.did.dids.Crypto2DidService
import id.walt.wallet2.data.WalletKeyStore
import id.walt.wallet2.mobile.digitalcredentials.UnavailableCredentialRegistry
import id.walt.wallet2.mobile.identity.WalletDidSupport
import id.walt.wallet2.persistence.keys.PolicyAwareWalletKeyStore
import id.walt.wallet2.stores.inmemory.InMemoryCredentialStore
import id.walt.wallet2.stores.inmemory.InMemoryDidStore
import id.walt.wallet2.stores.inmemory.InMemoryIssuanceSessionStore
import id.walt.wallet2.stores.inmemory.InMemoryKeyStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.statement.HttpResponsePipeline
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Shared Android and native Swift test peer. Reopening uses the same wallet stores. */
public class SigningRecoveryIssuer(private val issueW3c: Boolean) {
    public constructor() : this(false)

    public var holderDid: String? = null
        private set
    public var exchanges: Int = 0
        private set
    public var prompts: Int = 0
        private set
    public var signatures: Int = 0
        private set
    public var deliveries: Int = 0
        private set
    public val offer: String = "openid-credential-offer://?credential_offer_uri=https%3A%2F%2Fissuer.example%2Foffer"
    private val issuer = "https://issuer.example"
    private val records = InMemoryIssuanceSessionStore()
    private val keys = InMemoryKeyStore()
    private val credentials = InMemoryCredentialStore()
    private lateinit var holderJwk: String
    private val configuration = if (issueW3c) {
        """"format":"jwt_vc_json","credential_definition":{"type":["VerifiableCredential","TestCredential"]},"cryptographic_binding_methods_supported":["did:key"]"""
    } else {
        """"format":"dc+sd-jwt","vct":"identity","cryptographic_binding_methods_supported":["jwk"]"""
    }

    private val paused = CompletableDeferred<Unit>()

    public var pauseAfterStorage: Boolean = false

    public suspend fun awaitPause(): Boolean = withTimeoutOrNull(10_000) { paused.await() } != null
    public suspend fun hasRetainedSessions(): Boolean = records.list().isNotEmpty()

    private suspend fun pauseOperation(): Nothing {
        paused.complete(Unit)
        withTimeoutOrNull(15_000) { awaitCancellation() }
        error("Operation did not observe cancellation")
    }

    private fun client() = HttpClient(MockEngine) {
        engine { addHandler { request ->
            val body = when (request.url.encodedPath) {
                "/offer-private-fetch" -> error("private-transport")
                "/offer-private-reject" -> return@addHandler respond("private-rejection", HttpStatusCode.Forbidden)
                "/offer-private-malformed" -> """{"pre-authorized_code":"private-body","credential_issuer":"""
                "/offer-pause-fetch" -> pauseOperation()
                "/offer", "/offer-pause-decode" -> """{"credential_issuer":"$issuer","credential_configuration_ids":["identity"],"grants":{"urn:ietf:params:oauth:grant-type:pre-authorized_code":{"pre-authorized_code":"once"}}}"""
                "/.well-known/openid-credential-issuer/private-metadata" -> """{"private-metadata-body":"""
                "/.well-known/openid-credential-issuer" -> """{"credential_issuer":"$issuer","credential_endpoint":"$issuer/credential","credential_configurations_supported":{"identity":{$configuration,"proof_types_supported":{"jwt":{"proof_signing_alg_values_supported":["ES256"]}}}}}"""
                "/.well-known/oauth-authorization-server" -> """{"issuer":"$issuer","token_endpoint":"$issuer/token","grant_types_supported":["urn:ietf:params:oauth:grant-type:pre-authorized_code"],"pre-authorized_grant_anonymous_access_supported":true}"""
                "/token" -> {
                    check(++exchanges == 1)
                    """{"access_token":"exchanged","token_type":"Bearer","expires_in":300}"""
                }
                "/credential" -> {
                    check(++deliveries == 1)
                    val issuerKey = generateKey("issuer")
                    val credential = if (issueW3c) {
                        val did = checkNotNull(holderDid)
                        val payload = """{"iss":"$issuer","sub":"$did","vc":{"@context":["https://www.w3.org/2018/credentials/v1"],"type":["VerifiableCredential","TestCredential"],"credentialSubject":{"id":"$did"}}}"""
                        CompactJws.sign(payload.encodeToByteArray(), issuerKey, JwsAlgorithm.ES256)
                    } else {
                        val payload = """{"iss":"$issuer","vct":"identity","cnf":{"jwk":$holderJwk}}"""
                        CompactJws.sign(payload.encodeToByteArray(), issuerKey, JwsAlgorithm.ES256,
                            protectedHeader = buildJsonObject { put("typ", "dc+sd-jwt") }) + "~"
                    }
                    """{"credentials":[{"credential":"$credential"}]}"""
                }
                else -> error("Unexpected issuer request")
            }
            respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
        } }
        install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
        install(createClientPlugin("PauseOfferDecode") {
            client.responsePipeline.intercept(HttpResponsePipeline.Transform) {
                if (context.request.url.encodedPath == "/offer-pause-decode" && !paused.isCompleted) pauseOperation()
            }
        })
    }

    private suspend fun generateKey(id: String): Key =
        CryptoRuntime(defaultSoftwareKeyProviders()).generateSoftwareKey(
            GenerateSoftwareKeyRequest(KeyId(id), KeySpec.Ec(EcCurve.P256), setOf(KeyUsage.SIGN, KeyUsage.VERIFY))
        )

    public suspend fun openWallet(): Wallet {
        if (!::holderJwk.isInitialized) {
            val holder = generateKey("holder")
            if (issueW3c) {
                WalletDidSupport.ensureInitialized()
                holderDid = Crypto2DidService.registerByKey("key", holder).did
            }
            holderJwk = requireNotNull(holder.capabilities.publicKeyExporter).exportPublicKey()
                .toPublicJwk(holder.spec).data.toByteArray().decodeToString()
            keys.addCrypto2Key(object : Key by holder {
                override val capabilities = holder.capabilities.copy(signer = Signer { data, algorithm ->
                    if (++prompts == 1) throw KeyUseAuthorizationException(
                        KeyUseAuthorizationFailure.AuthorizationNotCompleted, "Holder dismissed signing")
                    requireNotNull(holder.capabilities.signer).sign(data, algorithm).also { signatures++ }
                })
            })
        }
        val protectedKeys = object : PolicyAwareWalletKeyStore, WalletKeyStore by keys {
            override suspend fun keyUseAuthorizationPolicy(keyId: String): KeyUseAuthorizationPolicy =
                KeyUseAuthorizationPolicy.BiometricCurrentSet
        }
        return Wallet("signing-recovery", keyStore = protectedKeys, credentialStore = credentials,
            didStore = InMemoryDidStore(), issuanceSessionStore = records, issuanceHttpClient = client(),
            credentialRegistry = UnavailableCredentialRegistry,
            onDigitalCredentialRegistryChanged = { if (pauseAfterStorage) pauseOperation() })
    }
}
