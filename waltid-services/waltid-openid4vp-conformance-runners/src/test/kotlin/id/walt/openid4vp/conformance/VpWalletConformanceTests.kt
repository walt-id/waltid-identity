package id.walt.openid4vp.conformance

import id.walt.openid4vp.conformance.fixtures.IssuerTestPki
import id.walt.openid4vp.conformance.testplans.plans.vp.wallet.selectVpWalletPlans
import id.walt.openid4vp.conformance.config.ConformanceExecutionMode
import id.walt.commons.config.ConfigManager
import id.walt.commons.testing.E2ETest
import id.walt.did.dids.DidService
import id.walt.openid4vp.conformance.adapter.VpWalletConformanceAdapter
import id.walt.openid4vp.conformance.adapter.VpWalletHttpObserver
import id.walt.openid4vp.conformance.adapter.DcApiWalletConformanceDriver
import id.walt.openid4vp.conformance.adapter.HolderPrompt
import id.walt.openid4vp.conformance.adapter.WalletHolderInteraction
import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.truststore.InMemoryTrustStore
import id.walt.openid4vp.conformance.config.ConformanceConfig
import id.walt.openid4vp.conformance.report.ConformanceReportWriter
import id.walt.openid4vp.conformance.report.FullPlanEvidence
import id.walt.openid4vp.conformance.testplans.plans.TestPlanResult
import id.walt.openid4vp.conformance.testplans.conformanceHttpClient
import id.walt.openid4vp.conformance.testplans.conformanceStep
import id.walt.openid4vp.conformance.testplans.http.safeConformanceFailure
import id.walt.openid4vp.conformance.testplans.http.failedPlan
import id.walt.openid4vp.conformance.testplans.http.ConformanceInterface
import id.walt.openid4vp.conformance.testplans.keys.TestKeyMaterial
import id.walt.openid4vp.conformance.testplans.plans.vp.wallet.Oid4vpWalletVariantPlan
import id.walt.openid4vp.conformance.testplans.plans.vp.wallet.WalletCredentialFixture
import id.walt.openid4vp.conformance.testplans.runner.WalletTestPlanRunner
import id.walt.openid4vp.conformance.wallet.WalletCredentialIssuer
import id.walt.wallet2.ClientIdTrustConfig
import id.walt.wallet2.OSSWallet2FeatureCatalog
import id.walt.wallet2.OSSWallet2Service
import id.walt.wallet2.OSSWallet2ServiceConfig
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.handlers.ImportCredentialRequest
import id.walt.wallet2.server.handlers.CreateWalletRequest
import id.walt.wallet2.server.handlers.WalletCreatedResponse
import id.walt.wallet2.wallet2Module
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.engine.java.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.install
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.condition.EnabledIf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.minutes

/**
 * OpenID4VP 1.0 wallet conformance tests.
 *
 * Wallet2 runs **in-process** through [E2ETest], exactly as Verifier2 does for the verifier tests -
 * no separately launched service and no fixed external port to coordinate. [VpWalletConformanceAdapter]
 * bridges the conformance suite's authorization endpoint to that in-process wallet.
 *
 * The wallet is provisioned with a credential issued by [WalletCredentialIssuer], so the run owns the
 * whole trust chain and the suite's `dcql_query` is guaranteed to match something in the store.
 */
class VpWalletConformanceTests {
    private val mdocTestPki by lazy {
        IssuerTestPki(ConformanceConfig.WALLET_ADAPTER_URL.substringBefore("/openid4vp/authorize") +
            VpWalletConformanceAdapter.ISSUER_CRL_PATH)
    }


    companion object {
        private const val WALLET_HOST = "127.0.0.1"
        private const val WALLET_PORT = 7015

        val conformanceHost: String = ConformanceConfig.CONFORMANCE_HOST
        val conformancePort: Int = ConformanceConfig.CONFORMANCE_PORT

        val conformanceServerVersionResult = runBlocking {
            runCatching {
                ConformanceInterface(conformanceHost, conformancePort).getServerVersion()
            }.onFailure { println("Conformance suite unavailable: ${it::class.simpleName}") }
        }

        @JvmStatic
        val isConformanceAvailable = conformanceServerVersionResult.isSuccess

        @JvmStatic
        fun isDcApiCheckEnabled(): Boolean = isConformanceAvailable &&
            ConformanceExecutionMode.current == ConformanceExecutionMode.FULL_PLAN

        @JvmStatic
        @AfterAll
        fun checkRoleEvidence() {
            if (isConformanceAvailable) {
                FullPlanEvidence.requireCompleteRole(ConformanceReportWriter.Role.VP_WALLET)
                return
            }
            ConformanceReportWriter.writeUnavailableIfEmpty(
                role = ConformanceReportWriter.Role.VP_WALLET,
                reason = "Conformance suite not available at $conformanceHost:$conformancePort",
            )
        }

        /**
         * Optional comma-separated substrings selecting which matrix points to run, e.g.
         * `-Dconformance.wallet.variants=x509sandns,x509hash`.
         *
         * The full matrix is 22 plans and a few hundred modules, which is far too slow a loop when
         * investigating one variant. Unset - the default, and what CI uses - runs everything.
         */
        private val selectedVariants: List<String> =
            System.getProperty("conformance.wallet.variants")
                ?.split(",")
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                .orEmpty()


        fun createHttpClient(): HttpClient = HttpClient(Java) {
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true; isLenient = true })
            }
            install(HttpTimeout) {
                requestTimeoutMillis = ConformanceConfig.HTTP_REQUEST_TIMEOUT_MS
                connectTimeoutMillis = ConformanceConfig.HTTP_CONNECT_TIMEOUT_MS
            }
            followRedirects = false
            expectSuccess = false
        }
    }

    @Test
    @EnabledIf("isConformanceAvailable")
    fun runWallet2ConformanceTests() = runWalletPlans(dcApi = false)

    /** Protocol/SDK coverage only: the browser and OS transport are simulated. */
    @Test
    @EnabledIf("isDcApiCheckEnabled")
    fun runDcApiConformanceTests() = runWalletPlans(dcApi = true)

    internal fun runWalletPlans(dcApi: Boolean, simulation: SimulatedHolder? = null) {
        val httpWallet = VpWalletHttpObserver()
        E2ETest(WALLET_HOST, WALLET_PORT, failEarly = true, loglevelOption = "error").testBlock(
            // 22 matrix points, and any module the suite cannot complete costs a 60 s poll budget
            // before it is recorded. Full runs can exceed 30 min; a shorter timeout reports an
            // UncompletedCoroutinesError instead of the results that had already been collected.
            timeout = 90.minutes,

            features = listOf(OSSWallet2FeatureCatalog),
            preload = {
                ConfigManager.preloadConfig(
                    "wallet-service",
                    OSSWallet2ServiceConfig(
                        publicBaseUrl = Url("http://$WALLET_HOST:$WALLET_PORT"),
                        // The suite signs its request objects with the certificate in `client.jwks`.
                        // Authenticating an x509_san_dns / x509_hash client identifier means chaining
                        // that certificate to a trust anchor, so the wallet has to be told about the CA
                        // or every signed request is rejected as unverifiable.
                        clientIdTrust = ClientIdTrustConfig(
                            x509TrustAnchors = listOf(TestKeyMaterial.CREDENTIAL_ISSUER_CA_PEM),
                        ),
                    )
                )
            },
            init = { DidService.minimalInit() },
            module = {
                if (!dcApi) install(httpWallet.plugin)
                wallet2Module(withPlugins = false)
            },
        ) {
            val wallet = conformanceHttpClient()
            val walletId = provisionWallet(wallet)

            // The adapter is a separate server the suite calls; it forwards to the in-process wallet.
            val adapterHttp = createHttpClient()
            val adapter = VpWalletConformanceAdapter(
                walletApiUrl = "http://$WALLET_HOST:$WALLET_PORT",
                adapterPort = ConformanceConfig.WALLET_ADAPTER_PORT,
                walletId = walletId,
                issuerCrl = mdocTestPki.crl,
            )

            try {
                adapter.start(adapterHttp)
                val results = mutableListOf<TestPlanResult>()
                val prompt = simulation ?: HolderPrompt.fromEnvironment()
                val fixture = if (dcApi || prompt != null) {
                    requireNotNull(OSSWallet2Service.resolver.resolveWallet(walletId))
                } else null
                val trust by lazy {
                    ClientIdTrustConfiguration(x509TrustAnchors = InMemoryTrustStore(listOf(
                        X509CertificateUtil.parseCertificatePem(TestKeyMaterial.CREDENTIAL_ISSUER_CA_PEM),
                    )))
                }
                val holder = prompt?.let { WalletHolderInteraction(requireNotNull(fixture), trust, it) }
                val dcApiDriver = if (dcApi) DcApiWalletConformanceDriver(
                    requireNotNull(fixture), trust,
                    // This isolated wallet holds only provisioned fixtures. Exercise SDK request errors
                    // without returning holder-dependent decisions or simulating a browser rejection.
                    reportFixtureRequestErrors = true,
                ) else null
                val plans = if (dcApi) Oid4vpWalletVariantPlan.dcApiHaip(
                    ConformanceConfig.WALLET_ADAPTER_URL, conformanceHost, conformancePort,
                    mdocTestPki.trustAnchorPem, mdocTestPki.additionalVerifierJwks,
                ) else Oid4vpWalletVariantPlan.supportedByWallet2(
                    walletApiUrl = ConformanceConfig.WALLET_ADAPTER_URL,
                    conformanceHost = conformanceHost,
                    conformancePort = conformancePort,
                    credentialTrustAnchorPem = mdocTestPki.trustAnchorPem,
                ).let { selectVpWalletPlans(it, ConformanceExecutionMode.current, selectedVariants) }
                plans.forEach { plan ->
                    println("\n" + "=".repeat(80))
                    println("Running wallet plan: ${plan.name}")
                    println("=".repeat(80))
                    val planResults = runCatching {
                        val runner = WalletTestPlanRunner(plan, adapterHttp, conformanceHost, conformancePort,
                            dcApiPresent = dcApiDriver?.let { it::present }, httpWallet = httpWallet, holder = holder)
                        if (simulation == null) runner.test() else {
                            runner.runModules(simulation.modules(plan.axisValues.getValue("response_mode")))
                        }
                    }.getOrElse { error ->
                        if (error is CancellationException) throw error
                        println("Plan ${plan.name} failed: ${error.safeConformanceFailure()}")
                        listOf(error.failedPlan(plan.name))
                    }
                    results += planResults
                }
                simulation?.checkResults(results, dcApi)
                ConformanceReportWriter.failIfNeededFromTestPlanResults(
                    role = ConformanceReportWriter.Role.VP_WALLET,
                    results = results,
                )
            } finally {
                adapter.stop()
                adapterHttp.close()
            }
        }
    }

    /**
     * Create a wallet, give it the holder key the credential is bound to, and import the credential.
     *
     * Returns the wallet id the adapter should present from.
     */
    private suspend fun E2ETest.provisionWallet(wallet: HttpClient): String {
        val issuer = WalletCredentialIssuer()

        val walletId = conformanceStep("Create wallet") {
            wallet.post("/wallet") {
                contentType(ContentType.Application.Json)
                setBody(CreateWalletRequest())
            }.also { assertEquals(HttpStatusCode.Created, it.status) }
                .body<WalletCreatedResponse>().walletId
        }

        val provisionedWallet = assertNotNull(OSSWallet2Service.resolver.resolveWallet(walletId))
        conformanceStep("Add holder key to the wallet's Crypto2 key store") {
            val keyStore = provisionedWallet.keyStores.single()
            val holderKey = issuer.holderCrypto2Key()
            assertEquals(holderKey.id.value, keyStore.addCrypto2Key(holderKey))
        }

        conformanceStep("Import SD-JWT VC bound to the holder key") {
            val credential = issuer.issueSdJwtVc()
            val imported = wallet.post("/wallet/$walletId/credentials/import") {
                contentType(ContentType.Application.Json)
                setBody(ImportCredentialRequest(rawCredential = credential, label = "conformance"))
            }.also { assertEquals(HttpStatusCode.Created, it.status) }
                .body<StoredCredential>()
            WalletCredentialFixture.cacheSdJwtVcType(provisionedWallet, imported.id)
        }

        conformanceStep("Import mDL bound to the same holder key as device key") {
            val mdl = issuer.issueMdl(mdocTestPki.signerCertificate)
            val imported = wallet.post("/wallet/$walletId/credentials/import") {
                contentType(ContentType.Application.Json)
                setBody(ImportCredentialRequest(rawCredential = mdl, label = "conformance-mdl"))
            }.also { assertEquals(HttpStatusCode.Created, it.status) }
                .body<StoredCredential>()
            assertNotNull(imported.holderKeyBinding, "the imported mDL must retain its holder-key binding")
        }

        conformanceStep("Wallet holds both provisioned credentials") {
            val credentials = wallet.get("/wallet/$walletId/credentials").body<List<JsonObject>>()
            assertNotNull(credentials)
            assertEquals(2, credentials.size, "expected the SD-JWT VC and the mDL to be stored")
        }

        return walletId
    }
}
