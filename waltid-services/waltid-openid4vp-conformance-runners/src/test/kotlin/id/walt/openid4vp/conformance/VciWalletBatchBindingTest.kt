@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package id.walt.openid4vp.conformance

import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.cose.Cose
import id.walt.cose.CoseCertificate
import id.walt.cose.coseCompliantCbor
import id.walt.cose.toCoseKey
import id.walt.credentials.CredentialParser
import id.walt.credentials.status.StatusTestIssuer
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto.utils.Base64Utils.encodeToBase64Url
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.algorithms.DigestAlgorithm
import id.walt.crypto2.algorithms.EcdsaSignatureEncoding
import id.walt.crypto2.algorithms.SignatureAlgorithm
import id.walt.crypto2.jose.Jwk
import id.walt.crypto2.keys.EcCurve
import id.walt.crypto2.keys.EncodedKey
import id.walt.crypto2.keys.Key
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeySpec
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.keys.Signer
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.crypto2.serialization.BinaryData
import id.walt.mdoc.issuance.MdocIssuer
import id.walt.mdoc.objects.document.IssuerSigned
import id.walt.openid4vp.conformance.adapter.INVOCATION_HEADER
import id.walt.openid4vp.conformance.adapter.VciBatchHolderVerifier
import id.walt.openid4vp.conformance.adapter.VciWalletConformanceAdapter
import id.walt.openid4vp.conformance.adapter.VciWalletReceipt
import id.walt.openid4vp.conformance.adapter.completeSessionIssuance
import id.walt.openid4vp.conformance.adapter.observedIssuanceOutcome
import id.walt.openid4vp.conformance.config.ConformanceExecutionMode.FULL_PLAN
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.data.WalletKeyStore
import id.walt.wallet2.data.WalletPublicKeyMaterial
import id.walt.wallet2.data.withVerifiedIssuanceHolderKeyBinding
import id.walt.wallet2.handlers.WalletDeferredCredential
import id.walt.wallet2.handlers.WalletIssuanceOutcome
import id.walt.wallet2.stores.inmemory.InMemoryCredentialStore
import id.walt.wallet2.stores.inmemory.InMemoryKeyStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs

class VciWalletBatchBindingTest {
    private val runtime = CryptoRuntime(defaultSoftwareKeyProviders())
    private val formats = listOf("sd_jwt_vc", "mdoc")
    private val keyIds = listOf("holder-a", "holder-b")
    private val reversedIds = listOf("CANARY-b", "CANARY-a")
    private val invocation = "12345678-0000-4000-8000-0123456789ab"

    @Test
    fun sdkImmediateAndDeferredBatchesRequireBothPersistedBindingsInEitherOrder() = runTest {
        for (format in formats) {
            val wallet = wallet(format)
            val adapter = adapter(wallet, format)
            val immediate = WalletIssuanceOutcome.Stored("session", reversedIds)
            val deferred = completeSessionIssuance(WalletIssuanceOutcome.Deferred("session",
                listOf(reversedIds.last()), listOf(WalletDeferredCredential("next", "pid", 0))), 1000) {
                WalletIssuanceOutcome.Stored("session", listOf(reversedIds.first()))
            }
            for (outcome in listOf(immediate, deferred)) {
                assertEquals(VciWalletReceipt.Stored(invocation, 2, batchVerified = true),
                    adapter.sessionReceipt(invocation, outcome, requestedCount = 2, batch = true), format)
            }
            swapReferences(wallet)
            for (outcome in listOf(immediate, deferred)) {
                assertIs<VciWalletReceipt.UnverifiedBatch>(
                    adapter.sessionReceipt(invocation, outcome, requestedCount = 2, batch = true))
            }
        }
    }

    @Test
    fun twoUsableKeysMustBeTheRequestedPairAndEachMustMatchItsCredential() = runTest {
        for (format in formats) {
            val wallet = wallet(format)
            val verifier = VciBatchHolderVerifier(format) { wallet }
            val (first, second) = reversedIds.map { requireNotNull(wallet.findCredential(it)) }
            // An unrelated credential with a genuine issuance binding is also in the store.
            assertFalse(verifier.verify(setOf(first.id, "other"), keyIds))
            assertFalse(verifier.verify(setOf(first.id, "missing"), keyIds))
            assertFalse(verifier.verify(reversedIds.toSet() + "other", keyIds))
            assertFalse(VciBatchHolderVerifier(formats.single { it != format }) { wallet }.verify(reversedIds.toSet(), keyIds))
            wallet.addCredential(second.copy(holderKeyBinding = null))
            assertFalse(verifier.verify(reversedIds.toSet(), keyIds))
            wallet.addCredential(second.copy(holderKeyBinding = first.holderKeyBinding))
            wallet.addCredential(first.copy(holderKeyBinding = second.holderKeyBinding))
            assertFalse(verifier.verify(reversedIds.toSet(), keyIds))
        }
    }

    @Test
    fun aCorrectPublicReferenceCannotHideAWrongSigningKey() = runTest {
        for (format in formats) {
            val wallet = wallet(format)
            val keys = wallet.keyStores.single()
            // Keep the correct key ID, public material and usage flags but produce genuine
            // signatures with the other key. Only verification of the proof can detect this.
            val wrong = requireNotNull(keys.getCrypto2Key(keyIds.last()))
            val holder = requireNotNull(keys.getCrypto2Key(keyIds.first()))
            var wrongSignatures = 0
            keys.addCrypto2Key(object : Key by holder {
                override val capabilities = holder.capabilities.copy(signer = Signer { data, algorithm ->
                    requireNotNull(wrong.capabilities.signer).sign(data, algorithm).also { wrongSignatures++ }
                })
            })
            assertFalse(VciBatchHolderVerifier(format) { wallet }.verify(reversedIds.toSet(), keyIds), format)
            assertEquals(1, wrongSignatures, format)
        }
    }

    @Test
    fun fullPlanRejectsCountOnlyReceiptsAndUnavailableVerification() = runTest {
        val body = Json.encodeToString<VciWalletReceipt>(VciWalletReceipt.Stored(invocation, 2))
        HttpClient(MockEngine { respond(body) }).use { client ->
            for (sdk in listOf(false, true)) {
                assertEquals("BATCH_BINDING_UNVERIFIED", observedIssuanceOutcome(
                    client.get("https://adapter.example"), invocation, true, sdk, FULL_PLAN))
            }
        }
        val outcome = WalletIssuanceOutcome.Stored("session", reversedIds)
        val missing = VciWalletConformanceAdapter(batchHolderKeyIds = keyIds, executionMode = FULL_PLAN)
        assertIs<VciWalletReceipt.UnverifiedBatch>(missing.sessionReceipt(invocation, outcome, 2, true))
        assertFailsWith<CancellationException> {
            VciBatchHolderVerifier("mdoc") { throw CancellationException() }.verify(reversedIds.toSet(), keyIds)
        }
    }

    @Test
    fun restImmediateAndDeferredReceiptsOnlyQualifyAfterProofAndExposeNoCredentials() = runBlocking {
        for (format in formats) {
            val wallet = wallet(format, legacyJwk = true)
            val adapter = adapter(wallet, format)
            var deferred = false
            val issuer = "https://issuer.example/test/"
            val receive = "/wallet/test/credentials/receive"
            val configuration = if (format == "mdoc") """{"format":"mso_mdoc","doctype":"eu.europa.ec.eudi.pid.1"}"""
                else """{"format":"dc+sd-jwt","vct":"urn:eudi:pid:1"}"""
            val engine = MockEngine { request ->
                val body = when (request.url.encodedPath) {
                    "$receive/resolve-offer" -> """{"credentialIssuer":"$issuer","credentialEndpoint":"${issuer}credential",
                        "tokenEndpoint":"${issuer}token"}"""
                    "/.well-known/openid-credential-issuer/test/" -> """{"credential_issuer":"$issuer",
                        "credential_endpoint":"${issuer}credential",
                        "credential_configurations_supported":{"pid":$configuration}}"""
                    "/.well-known/oauth-authorization-server/test" -> """{"issuer":"$issuer",
                        "authorization_endpoint":"${issuer}authorize","token_endpoint":"${issuer}token","response_types_supported":["code"]}"""
                    "$receive/authorization-url" -> """{"authorizationUrl":"${issuer}authorize","state":"saved",
                        "credentialIssuerBaseUrl":"$issuer","credentialConfigurationId":"pid"}"""
                    "/test/authorize" -> return@MockEngine respond("", HttpStatusCode.Found,
                        headersOf(HttpHeaders.Location, "${adapter.getRedirectUri()}?code=test&state=saved"))
                    "$receive/authorized/batch" -> if (!deferred) """{"credentialIds":["CANARY-b","CANARY-a"]}"""
                        else """{"credentialIds":["CANARY-b"],"deferredCredentials":[{"credentialConfigurationId":"pid",
                            "transactionId":"tx","holderBindings":[{}],"intervalSeconds":1,"deferredCredentialId":"own"}]}"""
                    "$receive/deferred/own" -> """{"type":"stored","sessionId":"own","credentialIds":["CANARY-a"]}"""
                    else -> error("Unexpected wallet operation")
                }
                respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
            }
            HttpClient(engine) { install(ContentNegotiation) { json() } }.use { backend ->
                try {
                    adapter.start(backend)
                    HttpClient().use { client ->
                        for (swapped in listOf(false, true)) {
                            if (swapped) swapReferences(wallet)
                            for (byReference in listOf(false, true)) {
                                deferred = byReference
                                val response = client.post(adapter.getCredentialOfferEndpoint()) {
                                    header(INVOCATION_HEADER, invocation)
                                    parameter("batch", true)
                                    parameter("grant_type", "authorization_code")
                                    if (byReference) parameter("credential_offer_uri", "${issuer}offer")
                                    else parameter("credential_offer", """{"credential_issuer":"$issuer",
                                        "credential_configuration_ids":["pid"],"grants":{"authorization_code":{}}}""")
                                }
                                assertFalse("CANARY" in response.bodyAsText())
                                assertEquals(if (swapped) "BATCH_BINDING_UNVERIFIED" else "STORED",
                                    observedIssuanceOutcome(response, invocation, true, false, FULL_PLAN), format)
                            }
                        }
                    }
                } finally {
                    adapter.stop()
                }
            }
        }
    }

    private fun adapter(wallet: Wallet, format: String) = VciWalletConformanceAdapter(
        walletApiUrl = "https://wallet.example", walletId = wallet.id, adapterPort = ServerSocket(0).use { it.localPort },
        useScope = true, batchHolderKeyIds = keyIds, executionMode = FULL_PLAN,
        batchVerifier = VciBatchHolderVerifier(format) { wallet },
    )

    private suspend fun swapReferences(wallet: Wallet) {
        val (first, second) = reversedIds.map { requireNotNull(wallet.findCredential(it)) }
        val a = requireNotNull(first.holderKeyBinding)
        val b = requireNotNull(second.holderKeyBinding)
        wallet.addCredential(first.copy(holderKeyBinding = a.copy(keyReference = b.keyReference)))
        wallet.addCredential(second.copy(holderKeyBinding = b.copy(keyReference = a.keyReference)))
    }

    private suspend fun signingKey(id: String) = runtime.generateSoftwareKey(GenerateSoftwareKeyRequest(
        id = KeyId(id), spec = KeySpec.Ec(EcCurve.P256), usages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY)))

    private suspend fun wallet(format: String, legacyJwk: Boolean = false): Wallet {
        val keys = InMemoryKeyStore()
        // The REST key-generation endpoint stores JWKKey. Supply the public lookup that the
        // issuance helper needs to discover references, then reload with the actual store.
        val provisioning = object : WalletKeyStore by keys {
            override suspend fun getPublicKeyMaterial(keyId: String): WalletPublicKeyMaterial? {
                val legacy = keys.getKey(keyId) ?: return keys.getPublicKeyMaterial(keyId)
                val jwk = legacy.getPublicKey().exportJWK().encodeToByteArray()
                return WalletPublicKeyMaterial(EncodedKey.Jwk(BinaryData(jwk), privateMaterial = false))
            }
        }
        val wallet = Wallet("test", keyStores = listOf(provisioning), credentialStores = listOf(InMemoryCredentialStore()))
        val issuer = StatusTestIssuer.create()
        val signer = signingKey("mdoc-issuer")
        val certificate = X509CertificateUtil.createSelfSignedCertificate(signer,
            SignatureAlgorithm.Ecdsa(DigestAlgorithm.SHA_256, EcdsaSignatureEncoding.DER)) { subjectDn = "CN=Batch issuer" }
        for ((keyId, id) in listOf("default" to "other", "holder-a" to "CANARY-a", "holder-b" to "CANARY-b")) {
            if (legacyJwk) keys.addKey(JWKKey(ECKeyGenerator(Curve.P_256).keyID(keyId).generate()))
            else keys.addCrypto2Key(signingKey(keyId))
            val holder = requireNotNull(provisioning.getPublicKeyMaterial(keyId)).publicJwk
            val raw = if (format == "mdoc") {
                val pid = "eu.europa.ec.eudi.pid.1"
                val issued = MdocIssuer.issueUniversal(
                    issuerKey = signer, signatureAlgorithm = Cose.Algorithm.ES256,
                    issuerCertificate = listOf(CoseCertificate(certificate.encodedDer.toByteArray())),
                    holderKey = holder.toCoseKey(), docType = pid,
                    data = MdocIssuer.MdocUniversalIssuanceData(mapOf(pid to buildJsonObject { put("given_name", "Example") })),
                )
                coseCompliantCbor.encodeToByteArray(IssuerSigned.serializer(), issued).encodeToBase64Url()
            } else {
                val publicKey = Jwk.parse(holder)
                issuer.sign(buildJsonObject {
                    put("iss", issuer.did)
                    put("vct", "urn:eudi:pid:1")
                    put("given_name", "Example")
                    putJsonObject("cnf") { put("jwk", publicKey) }
                }, "dc+sd-jwt") + "~"
            }
            val entry = StoredCredential(id, CredentialParser.detectAndParse(raw).second)
            wallet.addCredential(wallet.withVerifiedIssuanceHolderKeyBinding(entry, requireNotNull(keys.getKeyMaterial(keyId))))
        }
        return wallet.copy(keyStores = listOf(keys))
    }
}
