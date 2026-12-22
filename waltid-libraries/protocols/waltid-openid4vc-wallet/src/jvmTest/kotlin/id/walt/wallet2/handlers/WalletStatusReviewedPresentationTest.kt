package id.walt.wallet2.handlers

import id.walt.wallet2.consent.PaymentConsentPolicy
import id.walt.wallet2.consent.PaymentConsentResolver
import kotlin.test.assertFailsWith
import com.sun.net.httpserver.HttpServer
import id.walt.credentials.CredentialParser
import id.walt.credentials.status.CredentialStatusKind
import id.walt.credentials.status.StatusTestIssuer
import id.walt.crypto2.keys.Key
import id.walt.crypto2.keys.Signer
import id.walt.crypto2.keys.toPublicJwk
import id.walt.dcql.models.CredentialFormat
import id.walt.dcql.models.CredentialQuery
import id.walt.dcql.models.DcqlQuery
import id.walt.dcql.models.meta.SdJwtVcMeta
import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier.openid.models.openid.OpenID4VPResponseMode
import id.walt.verifier.openid.models.openid.OpenID4VPResponseType
import id.walt.verifier.openid.transactiondata.TransactionDataTypeRegistry
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.WalletSessionEvent
import id.walt.wallet2.status.CredentialStatusRefreshMode
import id.walt.wallet2.status.CredentialStatusReviewChangedException
import id.walt.wallet2.status.WalletCredentialStatusService
import id.waltid.openid4vp.wallet.request.ResolvedAuthorizationRequest
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.Url
import io.ktor.http.headersOf
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Timeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class WalletStatusReviewedPresentationTest {
    @Test
    @Timeout(30)
    fun callerCannotAdoptANewStatusWhileTheHolderSignatureIsPending() = runBlocking { exercisePendingSignature(false) }

    @Test
    @Timeout(30)
    fun retainedReviewRejectsForeignAndSupersededDecisionsAndRechecksAfterSigning() = runBlocking { exercisePendingSignature(true) }

    @Test
    @Timeout(30)
    fun aTransientReplacementCannotSupplyTheProofBetweenTwoSuccessfulStoreChecks() = runBlocking<Unit> {
        val fixture = batchTestFixture(true)
        val wallet = fixture.wallet.isolatePresentationPreviews()
        val holder = fixture.keys.first().requireCrypto2Key()
        val publicKey = Json.parseToJsonElement(requireNotNull(holder.capabilities.publicKeyExporter)
            .exportPublicKey().toPublicJwk(holder.spec).data.toByteArray().decodeToString())
        val issuer = StatusTestIssuer.create()
        val vct = "urn:test:replacement"
        suspend fun card(name: String): StoredCredential {
            val signed = issuer.sign(buildJsonObject {
                put("iss", issuer.did)
                put("vct", vct)
                put("given_name", name)
                putJsonObject("cnf") { put("jwk", publicKey) }
            }, "dc+sd-jwt")
            return StoredCredential("resident", CredentialParser.detectAndParse("$signed~").second)
        }
        val original = card("Ada")
        val replacement = card("Grace")
        fixture.store.addCredential(original)
        val request = AuthorizationRequest(
            clientId = "redirect_uri:https://verifier.example/callback",
            redirectUri = "https://verifier.example/callback",
            nonce = "replacement", responseType = OpenID4VPResponseType.VP_TOKEN,
            responseMode = OpenID4VPResponseMode.FRAGMENT,
            dcqlQuery = DcqlQuery(listOf(CredentialQuery("identity", CredentialFormat.DC_SD_JWT, meta = SdJwtVcMeta(listOf(vct))))),
        )
        val registry = TransactionDataTypeRegistry()
        try {
            val preview = assertIs<PreviewPresentationResult.Ready>(WalletPresentationHandler.previewPresentation(
                wallet, PreviewPresentationRequest(Url("https://verifier.example/request")),
                executionKey = { fixture.keys.first() }, onEvent = {}, transactionDataTypeRegistry = registry,
                resolveAuthorizationRequest = { ResolvedAuthorizationRequest.Plain(request) },
            ))
            val selection = SubmitPresentationRequest(preview.handle, listOf(PresentationCredentialSelection("identity", "resident")))
            val policy = PaymentConsentPolicy(PaymentConsentResolver(emptyList()), emptyList())
            val review = WalletPresentationHandler.retainPresentationReview(wallet, selection, policy)
            assertEquals("Ada", review.claims.credentials.single().claims["given_name"]?.jsonPrimitive?.content)
            val stale = assertFailsWith<PresentationReviewChangedException> {
                WalletPresentationHandler.submitReviewedPresentation(wallet, review, registry, null) { event ->
                    // Only the input captured for execution changes. Later reads see the original again.
                    if (event == WalletSessionEvent.presentation_request_parsed) fixture.store.addCredential(replacement)
                    if (event == WalletSessionEvent.presentation_credentials_selected) fixture.store.addCredential(original)
                }
            }
            assertEquals(409, stale.status)
        } finally {
            WalletPresentationHandler.clearPreviews(wallet)
            wallet.closeCredentialStatusService()
        }
    }

    private suspend fun exercisePendingSignature(retain: Boolean) = kotlinx.coroutines.coroutineScope {
        val fixture = batchTestFixture(true)
        val holder = fixture.keys.first().requireCrypto2Key()
        val signing = CompletableDeferred<Unit>()
        val resumeSigning = CompletableDeferred<Unit>()
        var signatures = 0
        fixture.wallet.keyStores.single().addCrypto2Key(object : Key by holder {
            override val capabilities = holder.capabilities.copy(signer = Signer { data, algorithm ->
                val signature = requireNotNull(holder.capabilities.signer).sign(data, algorithm)
                signatures++
                signing.complete(Unit)
                resumeSigning.await()
                signature
            })
        })
        val issuer = StatusTestIssuer.create()
        val vct = "urn:test:status-reviewed"
        val publicJwk = Json.parseToJsonElement(requireNotNull(holder.capabilities.publicKeyExporter)
            .exportPublicKey().toPublicJwk(holder.spec).data.toByteArray().decodeToString()).jsonObject
        val credential = issuer.sign(buildJsonObject {
            put("iss", issuer.did); put("vct", vct)
            putJsonObject("cnf") { put("jwk", publicJwk) }
            putJsonObject("status") { putJsonObject("status_list") { put("idx", 0); put("uri", issuer.uri) } }
        }, "dc+sd-jwt") + "~"
        fixture.store.addCredential(StoredCredential("resident", CredentialParser.detectAndParse(credential).second))
        var at = Instant.fromEpochSeconds(1_800_000_000)
        // The retained review must catch a changed application code even with an identical headline.
        var value = if (retain) 3u else 0u
        val client = HttpClient(MockEngine {
            respond(issuer.list(value, bits = if (retain) 4 else 1), headers = headersOf(HttpHeaders.ContentType, "application/statuslist+jwt"))
        })
        val service = WalletCredentialStatusService(fixture.wallet, client, now = { at }, parentScope = this)
        fixture.wallet.isolatePresentationPreviews().attachCredentialStatusService(service)
        val delivered = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/response") { exchange ->
            delivered.incrementAndGet()
            exchange.sendResponseHeaders(200, 2)
            exchange.responseBody.use { it.write("{}".toByteArray()) }
        }
        server.start()
        try {
            service.refresh(mode = CredentialStatusRefreshMode.FORCE)
            val initial = service.snapshot().credentials.single().presentation
            assertEquals(if (retain) CredentialStatusKind.NEEDS_REVIEW else CredentialStatusKind.CHECKED, initial.kind,
                "Initial status issue: ${initial.issue}, discovery: ${initial.discoveryProblem}, failure: ${initial.failure}")
            val reviewed = mutableMapOf("resident" to initial.advisoryRevision)
            val request = AuthorizationRequest(
                clientId = "redirect_uri:https://verifier.example/callback",
                responseUri = "http://127.0.0.1:${server.address.port}/response",
                nonce = "status-reviewed-nonce", responseType = OpenID4VPResponseType.VP_TOKEN,
                responseMode = OpenID4VPResponseMode.DIRECT_POST,
                dcqlQuery = DcqlQuery(listOf(CredentialQuery("identity", CredentialFormat.DC_SD_JWT, meta = SdJwtVcMeta(listOf(vct))))),
            )
            val registry = TransactionDataTypeRegistry()
            val preview = assertIs<PreviewPresentationResult.Ready>(WalletPresentationHandler.previewPresentation(
                fixture.wallet, PreviewPresentationRequest(Url("https://verifier.example/request")),
                executionKey = { fixture.keys.first() }, onEvent = {}, transactionDataTypeRegistry = registry,
                resolveAuthorizationRequest = { ResolvedAuthorizationRequest.Plain(request) },
            ))
            val selection = SubmitPresentationRequest(preview.handle, listOf(PresentationCredentialSelection("identity", "resident")))
            val policy = PaymentConsentPolicy(PaymentConsentResolver(emptyList()), emptyList())
            val receipt = if (retain) {
                val first = WalletPresentationHandler.retainPresentationReview(fixture.wallet, selection, policy)
                val latest = WalletPresentationHandler.retainPresentationReview(fixture.wallet, selection, policy)
                assertEquals("resident", latest.claims.credentials.single().credentialId)
                assertEquals(initial.advisoryRevision, latest.status.credentials.single().presentation.advisoryRevision)
                assertFailsWith<PresentationReviewChangedException> {
                    WalletPresentationHandler.submitReviewedPresentation(fixture.wallet, first, registry, null)
                }
                assertFailsWith<IllegalArgumentException> {
                    WalletPresentationHandler.submitReviewedPresentation(fixture.wallet.copy(), latest, registry, null)
                }
                val other = fixture.wallet.copy()
                assertFailsWith<PreviewSessionException> { WalletPresentationHandler.discardPreview(other, preview.handle) }
                assertFailsWith<PreviewSessionException> { WalletPresentationHandler.rejectPresentation(other, RejectPresentationRequest(preview.handle)) }
                WalletPresentationHandler.clearPreviews(other)
                latest
            } else null
            val result = async {
                runCatching {
                    if (receipt == null) WalletPresentationHandler.submitStatusReviewedPresentation(fixture.wallet, selection, reviewed, registry)
                    else WalletPresentationHandler.submitReviewedPresentation(fixture.wallet, receipt, registry, null)
                }
            }
            select<Unit> {
                signing.onAwait { }
                result.onAwait {
                    it.getOrThrow()
                    fail("Presentation completed before reaching holder signing")
                }
            }
            at += 1.seconds
            value = if (retain) 12u else 1u
            service.refresh(mode = CredentialStatusRefreshMode.FORCE)
            val changed = service.snapshot().credentials.single().presentation
            assertEquals(if (retain) initial.kind else CredentialStatusKind.INVALID, changed.kind)
            assertNotEquals(initial.advisoryRevision, changed.advisoryRevision)
            reviewed["resident"] = changed.advisoryRevision
            resumeSigning.complete(Unit)
            assertIs<CredentialStatusReviewChangedException>(result.await().exceptionOrNull())
            assertEquals(1, signatures, "The test must reach and complete real holder signing")
            assertEquals(0, delivered.get(), "A status change during signing must prevent delivery")
        } finally { resumeSigning.complete(Unit); service.close(); client.close(); server.stop(0) }
    }
}
