package id.walt.wallet2.mobile

import id.walt.certificate.x509.X509CertificateUtil
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.algorithms.DigestAlgorithm
import id.walt.crypto2.algorithms.EcdsaSignatureEncoding
import id.walt.crypto2.algorithms.SignatureAlgorithm
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.crypto2.keys.EcCurve
import id.walt.crypto2.keys.Key
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeySpec
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.keys.toPublicJwk
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.openid4vci.proofs.ProofType
import id.walt.wallet2.handlers.KeyAttestationProvider
import id.walt.wallet2.mobile.issuance.KeyAttestationDecision
import id.walt.wallet2.handlers.KeyAttestationRequest
import id.walt.wallet2.mobile.issuance.WalletProviderConfig
import id.walt.wallet2.stores.inmemory.InMemoryCredentialStore
import id.walt.wallet2.stores.inmemory.InMemoryDidStore
import id.walt.wallet2.stores.inmemory.InMemoryIssuanceSessionStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.http.parseQueryString
import io.ktor.serialization.kotlinx.json.json
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Controlled issuer and Enterprise provider shared by the mobile and native Swift tests. */
internal class KeyAttestationIssuer(
    private val anonymous: Boolean = true,
    private val keyAttestation: Boolean = true,
) {
    private val runtime = CryptoRuntime(defaultSoftwareKeyProviders())
    private val records = InMemoryIssuanceSessionStore()
    private val credentials = InMemoryCredentialStore()
    private var savedHolder: Key? = null
    var mintRejection: HttpStatusCode? = null
    val providerBodies = mutableListOf<String>()
    var rejectProviderSession = false
    val proofs = mutableListOf<String>()
    var tokenCalls = 0
    var tokenAttestation: String? = null
    var tokenClientId: String? = null
    val unitClientIds: List<String> get() = providerBodies.mapNotNull {
        Json.parseToJsonElement(it).jsonObject["client_id"]?.jsonPrimitive?.content
    }
    val proofIssuer: String? get() = Json.parseToJsonElement(
        CompactJws.decodeUnverified(proofs.single()).payload.decodeToString()
    ).jsonObject["iss"]?.jsonPrimitive?.content

    suspend fun open(
        resolver: (suspend (String) -> KeyAttestationDecision)? = null,
        config: () -> WalletProviderConfig? = ::providerConfiguration,
    ): Wallet {
        val holder = savedHolder ?: key("holder").also { savedHolder = it }
        val keys = InMemoryPolicyAwareWalletKeyStore().apply { addCrypto2Key(holder) }
        val attester = key("attester")
        val certificate = X509CertificateUtil.createSelfSignedCertificate(
            attester,
            SignatureAlgorithm.Ecdsa(DigestAlgorithm.SHA_256, EcdsaSignatureEncoding.DER),
        ) { subjectDn = "CN=Key only provider" }
        val x5c = Base64.encode(certificate.encodedDer.toByteArray())
        val attesterJwk = Json.parseToJsonElement(
            attester.capabilities.publicKeyExporter!!.exportPublicKey().toPublicJwk(attester.spec).data.toByteArray().decodeToString()
        )
        return Wallet(
            walletId = "key-only",
            keyStore = keys,
            didStore = InMemoryDidStore(),
            credentialStore = credentials,
            issuanceSessionStore = records,
            keyAttestation = resolver,
            walletProvider = config,
            issuanceHttpClient = client(attester, attesterJwk, x5c, holder),
        )
    }

    fun providerConfiguration() = WalletProviderConfig(
        baseUrl = PROVIDER,
        servicePath = "org.demo.wallet-provider",
        bearerToken = { "provider-token" },
        composition = WalletProviderConfig.Composition.Key,
    )

    private var codeRequired = false

    private fun client(
        attester: Key,
        attesterJwk: JsonElement,
        x5c: String,
        holder: Key,
    ) = HttpClient(MockEngine) {
        engine { addHandler { request ->
            val url = request.url.toString()
            val body = request.bodyText()
            val (status, payload) = when {
                url == "$ISSUER/offer" -> HttpStatusCode.OK to OFFER
                url == "$ISSUER/retry" -> {
                    codeRequired = true
                    HttpStatusCode.OK to OFFER.replace("\"pre-authorized_code\":\"pre-code\"", "\"pre-authorized_code\":\"pre-code\",\"tx_code\":{}")
                }
                url == "$ISSUER/.well-known/openid-credential-issuer" -> HttpStatusCode.OK to issuerMetadata(keyAttestation)
                url == "$ISSUER/.well-known/oauth-authorization-server" ||
                    url == "$ISSUER/.well-known/openid-configuration" -> HttpStatusCode.OK to authorizationServer(anonymous)
                url == "$ISSUER/token" -> {
                    tokenCalls += 1
                    val form = parseQueryString(body)
                    check(form["pre-authorized_code"] == "pre-code")
                    tokenClientId = form["client_id"]
                    tokenAttestation = request.headers["OAuth-Client-Attestation"]
                    if (codeRequired && form["tx_code"] != "0007") {
                        HttpStatusCode.BadRequest to """{"error":"invalid_grant"}"""
                    } else if (!anonymous && tokenAttestation == null) {
                        HttpStatusCode.Unauthorized to """{"error":"invalid_client"}"""
                    } else {
                        HttpStatusCode.OK to """{"access_token":"access","token_type":"Bearer"}"""
                    }
                }
                url == "$ISSUER/nonce" -> HttpStatusCode.OK to """{"c_nonce":"issuer-nonce"}"""
                url == "$ISSUER/credential" -> {
                    val proof = Json.parseToJsonElement(body).jsonObject.getValue("proofs")
                        .jsonObject.getValue(ProofType.JWT.value).jsonArray.single().jsonPrimitive.content
                    proofs += proof
                    HttpStatusCode.OK to """{"credentials":[{"credential":${Json.encodeToString(credential(holder))}}]}"""
                }
                url.startsWith("$PROVIDER/v2/org.demo.wallet-provider/wallet-provider-api/") -> {
                    providerBodies += body
                    val rejection = if (rejectProviderSession) HttpStatusCode.Unauthorized
                        else mintRejection?.takeIf { url.endsWith("/wua") }
                    if (rejection != null) rejection to "private provider detail"
                    else HttpStatusCode.OK to providerResponse(url, body, attester, attesterJwk, x5c)
                }
                else -> error("Unexpected request $url")
            }
            respond(payload, status, headersOf(HttpHeaders.ContentType, "application/json"))
        } }
        install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
    }

    suspend fun trustedProvider(): KeyAttestationProvider {
        val signer = key("trusted-attester")
        val verificationJwk = Json.parseToJsonElement(signer.capabilities.publicKeyExporter!!.exportPublicKey()
            .toPublicJwk(signer.spec).data.toByteArray().decodeToString())
        return object : KeyAttestationProvider {
            override val verificationKey = signer

            override suspend fun attest(request: KeyAttestationRequest): String {
                val proof = Json.parseToJsonElement(request.proofKey.data.toByteArray().decodeToString())
                return signedAttestation(signer, verificationJwk, proof, request.nonce)
            }
        }
    }

    private suspend fun providerResponse(
        url: String,
        body: String,
        attester: Key,
        attesterJwk: JsonElement,
        x5c: String,
    ): String {
        if (url.endsWith("/units")) return """{"unit_id":"wu-1","state":"operational"}"""
        val request = Json.parseToJsonElement(body).jsonObject
        val attested = request["attested_keys"]!!.jsonArray.single()
        val jwt = signedAttestation(attester, attesterJwk, attested, request["nonce"]?.jsonPrimitive?.content, x5c)
        return """{"unit_id":"wu-1","state":"operational","ka":${Json.encodeToString(jwt)}}"""
    }

    private suspend fun signedAttestation(
        attester: Key,
        attesterJwk: JsonElement,
        attested: JsonElement,
        nonce: String?,
        x5c: String? = null,
    ): String {
        val now = Clock.System.now().epochSeconds
        return CompactJws.sign(
            payload = buildJsonObject {
                put("iat", now)
                put("exp", now + 300)
                nonce?.let { put("nonce", it) }
                put("attested_keys", buildJsonArray { add(attested) })
            }.toString().encodeToByteArray(),
            key = attester,
            algorithm = JwsAlgorithm.ES256,
            protectedHeader = buildJsonObject {
                put("typ", "key-attestation+jwt")
                put("jwk", attesterJwk)
                if (x5c != null) put("x5c", buildJsonArray { add(JsonPrimitive(x5c)) })
            },
        )
    }

    private suspend fun credential(holder: Key): String {
        val holderJwk = holder.capabilities.publicKeyExporter!!.exportPublicKey().toPublicJwk(holder.spec)
            .data.toByteArray().decodeToString()
        return CompactJws.sign(
            payload = """{"iss":"$ISSUER","sub":"holder","vc":{"@context":["https://www.w3.org/2018/credentials/v1"],"type":["VerifiableCredential","TestCredential"],"credentialSubject":{"id":"holder"},"cnf":{"jwk":$holderJwk}}}"""
                .encodeToByteArray(),
            key = holder,
            algorithm = JwsAlgorithm.ES256,
        )
    }

    private suspend fun key(id: String) = runtime.generateSoftwareKey(
        GenerateSoftwareKeyRequest(KeyId(id), KeySpec.Ec(EcCurve.P256), setOf(KeyUsage.SIGN, KeyUsage.VERIFY))
    )

    private fun issuerMetadata(keyAttestation: Boolean): String {
        val proof = if (!keyAttestation) "" else """,
          "cryptographic_binding_methods_supported":["jwk"],
          "proof_types_supported":{"jwt":{"proof_signing_alg_values_supported":["ES256"],"key_attestations_required":{}}}"""
        return """
            {"credential_issuer":"$ISSUER","credential_endpoint":"$ISSUER/credential","nonce_endpoint":"$ISSUER/nonce",
             "credential_configurations_supported":{"test-credential":{"format":"jwt_vc_json",
               "credential_definition":{"type":["VerifiableCredential","TestCredential"]}$proof},
               "plain":{"format":"jwt_vc_json","credential_definition":{"type":["VerifiableCredential","TestCredential"]},
               "cryptographic_binding_methods_supported":["jwk"],"proof_types_supported":{"jwt":{"proof_signing_alg_values_supported":["ES256"]}}}}}
        """.trimIndent()
    }

    private fun authorizationServer(anonymous: Boolean) = """
        {"issuer":"$ISSUER","token_endpoint":"$ISSUER/token","response_types_supported":["code"],
         "authorization_details_types_supported":["openid_credential"],
         "grant_types_supported":["urn:ietf:params:oauth:grant-type:pre-authorized_code"],
         "token_endpoint_auth_methods_supported":["attest_jwt_client_auth"],
         "client_attestation_signing_alg_values_supported":["ES256"],
         "client_attestation_pop_signing_alg_values_supported":["ES256"]
         ${if (anonymous) ""","pre-authorized_grant_anonymous_access_supported":true""" else ""}}
    """.trimIndent()

    companion object {
        const val ISSUER = "https://issuer.example"
        const val PROVIDER = "https://provider.example"
        const val OFFER = """{"credential_issuer":"$ISSUER","credential_configuration_ids":["test-credential"],"grants":{"urn:ietf:params:oauth:grant-type:pre-authorized_code":{"pre-authorized_code":"pre-code"}}}"""
    }
}

private fun HttpRequestData.bodyText(): String = when (val content = body) {
    is TextContent -> content.text
    is OutgoingContent.ByteArrayContent -> content.bytes().decodeToString()
    else -> ""
}
