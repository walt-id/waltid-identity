package id.walt.wallet2.mobile.test

import id.walt.wallet2.mobile.issuance.IssuanceSession
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import id.walt.crypto2.keys.KeyUseAuthorizationPolicy
import id.walt.mobile.test.EnterpriseMobileTest
import id.walt.mobile.test.PhysicalDeviceTest
import id.walt.mobile.test.backend.EnterpriseMobileAttestationConfig
import id.walt.mobile.test.backend.EnterpriseMobileFixtureClient
import id.walt.mobile.test.backend.EnterpriseMobilePlatform
import id.walt.mobile.test.backend.EnterpriseMobileScenario
import id.walt.wallet2.handlers.WalletIssuanceErrorCode
import id.walt.wallet2.handlers.WalletIssuanceOutcome
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.WalletConfiguration
import id.walt.wallet2.mobile.open
import id.walt.wallet2.mobile.ScaAuthorizationTestActivity
import id.walt.wallet2.mobile.identity.WalletKeyAuthorization
import id.walt.wallet2.mobile.identity.SigningIdentity
import id.walt.wallet2.mobile.identity.SigningIdentityAuthorization
import id.walt.wallet2.mobile.identity.SigningIdentityConfiguration
import id.walt.wallet2.mobile.identity.SigningIdentityOperationResult
import id.walt.wallet2.mobile.issuance.IssuanceClientRegistration
import id.walt.wallet2.mobile.issuance.IssuanceHolders
import id.walt.wallet2.mobile.issuance.CredentialOfferInput
import id.walt.wallet2.mobile.issuance.IssuanceCredentialSelection
import id.walt.wallet2.mobile.issuance.IssuanceConfiguration
import id.walt.wallet2.mobile.issuance.IssuanceRequest
import id.walt.wallet2.mobile.issuance.WalletAttestationConfig
import id.walt.wallet2.mobile.presentation.PresentationPreviewResult
import id.walt.wallet2.mobile.presentation.PresentationResult
import id.walt.wallet2.mobile.presentation.PresentationSelection
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.http.*
import java.util.UUID
import java.util.regex.Pattern
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test

@EnterpriseMobileTest
class EnterpriseMobileWalletIntegrationTest {

    init {
        // The fixture is reached through adb reverse on 127.0.0.1. Android device tests do not get the
        // JVM walt.ssrf.allowLoopback property that Gradle sets for host tests.
        System.setProperty("walt.ssrf.allowLoopback", "true")
    }

    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    // The coordinated runner allocates an independent adb reverse port for each listener.
    private val fixtureOrigins: Set<String>
        get() = (InstrumentationRegistry.getArguments().getString("enterprise_issuance_ports") ?: "33334:33336:33337")
            .split(':').mapTo(mutableSetOf()) { "http://127.0.0.1:${it.toInt()}" }

    private val fixtureBaseUrl: String?
        get() = InstrumentationRegistry.getArguments().getString("enterprise_fixture_base_url")

    @Test
    fun clientAttestationChallengesSupportBothGrantsAcrossWalletRecreation() = runBlocking {
        val fixture = requireFixture()
        for (mode in listOf("endpoint", "response")) for (authorized in listOf(false, true)) {
            val scenarioId = "enterprise-mdl-challenge-$mode" + if (authorized) "-authorized" else ""
            val scenario = enterpriseScenario(fixture, scenarioId)
            val walletId = "android-challenge-${UUID.randomUUID()}"
            val expectedIds = mutableSetOf<String>()
            repeat(2) {
                val offer = fixture.createOffer(scenario, EnterpriseMobilePlatform.ANDROID)
                val wallet = createWallet(walletId, offer.attestation)
                wallet.signingIdentity.initialize().activeIdentity()
                val redirect = "walbatchtest://callback"
                val session = wallet.startIssuance(IssuanceRequest(
                    offer = CredentialOfferInput.Uri(offer.offerUrl),
                ))
                val outcome = if (authorized) {
                    val authorization = (session as IssuanceSession.AuthorizationCode).beginAuthorization(IssuanceClientRegistration("wallet-client", redirect))
                    assertNotNull(Url(authorization.request.url).parameters["request_uri"])
                    val reopened = createWallet(walletId, offer.attestation)
                    reopened.signingIdentity.initialize().activeIdentity()
                    var callback = authorization.request.url
                    HttpClient { followRedirects = false }.use { browser ->
                        repeat(8) {
                            if (!callback.startsWith("$redirect?")) {
                                val response = browser.get(callback)
                                assertTrue(response.status in listOf(HttpStatusCode.Found, HttpStatusCode.SeeOther))
                                callback = assertNotNull(response.headers[HttpHeaders.Location])
                            }
                        }
                    }
                    assertTrue(callback.startsWith("$redirect?"))
                    reopened.completeAuthorization(authorization.id, callback)
                } else (session as IssuanceSession.PreAuthorized).accept(offer.txCode, clientId = "wallet-client")
                val stored = assertIs<WalletIssuanceOutcome.Stored>(outcome)
                assertEquals(1, stored.credentialIds.size)
                val reopened = createWallet(walletId, offer.attestation)
                expectedIds.addAll(stored.credentialIds)
                assertEquals(expectedIds, reopened.credentials().map { it.id }.toSet())
                val trace = fixture.challengeTrace(assertNotNull(offer.challengeTraceId))
                assertEquals(1, trace["verified"], "Real issuer challenge exchange did not match $scenarioId: $trace")
            }
        }
    }

    @Test
    fun receiveEnterpriseMdlFromEnterpriseIssuer2() = runBlocking {
        receiveCredentialFromEnterpriseIssuer2("enterprise-mdl")
    }

    @Test
    fun receiveEnterpriseMdlWithClientAttestationFromEnterpriseIssuer2() = runBlocking {
        receiveCredentialFromEnterpriseIssuer2("enterprise-mdl-client-attestation")
    }

    @Test
    fun receiveAndPresentEnterpriseMdlIssuer2Verifier2Flow() = runBlocking {
        receiveAndPresentEnterpriseCredential("enterprise-mdl")
    }

    @Test
    fun receiveAndPresentEnterpriseMdlWithClientAttestationIssuer2Verifier2Flow() = runBlocking {
        receiveAndPresentEnterpriseCredential("enterprise-mdl-client-attestation")
    }

    @Test
    fun enterpriseCredentialPersistsAcrossWalletRecreation() = runBlocking {
        val fixture = requireFixture()
        val scenario = enterpriseScenario(fixture, "enterprise-mdl")
        val walletId = "android-enterprise-persist-${scenario.id}-${UUID.randomUUID()}"
        val offer = fixture.createOffer(scenario, EnterpriseMobilePlatform.ANDROID)

        val wallet1 = createWallet(walletId, offer.attestation)
        val bootstrapResult = wallet1.signingIdentity.initialize().activeIdentity()
        val credentialIds = wallet1.receiveCredential(offer.offerUrl, offer.txCode)

        val wallet2 = createWallet(walletId, offer.attestation)
        val credentials = wallet2.credentials()
        assertTrue(credentials.isNotEmpty(), "Enterprise credential should persist across wallet recreation")

        val session = fixture.createVerifierSession(scenario, EnterpriseMobilePlatform.ANDROID)
        val preview = assertIs<PresentationPreviewResult.Ready>(wallet2.previewPresentation(session.authorizationRequestUri)).preview
        val selection = preview.credentialOptions.single { it.credential.id in credentialIds }.selection
        val presentResult = wallet2.submitPresentation(wallet2.reviewPresentation(
            preview.previewHandle,
            PresentationSelection(credentials = listOf(selection)),
            did = bootstrapResult.did,
        ))
        assertIs<PresentationResult.Acknowledged>(
            presentResult,
            "Should present persisted Enterprise credential for ${scenario.displayName}: credentials=$credentials, result=$presentResult",
        )
        fixture.waitForVerifierSuccess(session.sessionId)
        val issued = checkNotNull(wallet2.historyEntry(wallet2.historyPage("CredentialIssuance").entries.single().id))
        assertTrue(issued.links.credentialIds.containsAll(credentialIds))
        val shared = checkNotNull(wallet2.historyEntry(wallet2.historyPage("Presentation").entries.single().id))
        assertEquals(preview.previewHandle.historyEntryId, shared.id)
        assertEquals(id.walt.wallet2.history.HistoryOutcome.Completed, shared.facts?.outcome)
        assertTrue(shared.facts?.disclosed.orEmpty().isNotEmpty())
    }

    @Test
    fun batchHolderBindingsPresentEachCopyAfterWalletRecreation() = runBlocking {
        val fixture = requireFixture()
        val scenario = enterpriseScenario(fixture, "enterprise-mdl")
        val offer = fixture.createOffer(scenario, EnterpriseMobilePlatform.ANDROID)
        val walletId = "android-enterprise-batch-${UUID.randomUUID()}"
        // The selected identity can differ from the build's default. Copies must retain its policy.
        val wallet = Wallet.open(context, WalletConfiguration(
            walletId = walletId,
            issuance = IssuanceConfiguration(developmentHttpOrigins = fixtureOrigins),
            keyAuthorization = WalletKeyAuthorization(policy = KeyUseAuthorizationPolicy.BiometricTimedReuse(10)),
            signingIdentity = SigningIdentityConfiguration(
                authorization = SigningIdentityAuthorization.Explicit(KeyUseAuthorizationPolicy.None),
            ),
        ))
        wallet.signingIdentity.initialize().activeIdentity()
        val session = wallet.startIssuance(IssuanceRequest(
            offer = CredentialOfferInput.Uri(offer.offerUrl),
        ))
        val outcome = assertIs<WalletIssuanceOutcome.Stored>((session as IssuanceSession.PreAuthorized).accept(credentials = listOf(IssuanceCredentialSelection(session.offer.credentials.single().configurationId, IssuanceHolders.NewKeys(2))), clientId = "eudiw-abca"))
        assertEquals(2, outcome.credentialIds.toSet().size)

        assertCopiesPresentAfterRecreation(walletId, outcome.credentialIds, fixture, scenario)
    }

    private suspend fun assertCopiesPresentAfterRecreation(
        walletId: String,
        credentialIds: List<String>,
        fixture: EnterpriseMobileFixtureClient,
        scenario: EnterpriseMobileScenario,
    ) {
        val reopened = createWallet(walletId, null)
        reopened.signingIdentity.initialize().activeIdentity()
        assertEquals(credentialIds.toSet(), reopened.credentials().map { it.id }.toSet())
        for (credentialId in credentialIds) {
            val verification = fixture.createVerifierSession(scenario, EnterpriseMobilePlatform.ANDROID)
            val preview = assertIs<PresentationPreviewResult.Ready>(
                reopened.previewPresentation(verification.authorizationRequestUri),
            ).preview
            val option = preview.credentialOptions.first { it.credential.id == credentialId }
            // No key override: each copy must use its own persisted holder binding.
            assertIs<PresentationResult.Acknowledged>(reopened.submitPresentation(reopened.reviewPresentation(
                previewHandle = preview.previewHandle,
                selection = PresentationSelection(credentials = listOf(option.selection)),
            )))
            fixture.waitForVerifierSuccess(verification.sessionId)
        }
    }

    /** Opens the installed browser; the fixture simulates only external identity-provider login. */
    @Test
    fun browserAuthorizationRetainsBatchSelectionAcrossWalletRecreation() = runBlocking {
        assumeTrue("Requires a browser and permission to open the callback app",
            InstrumentationRegistry.getArguments().getString("wallet.batch.browser") == "true")
        val fixture = requireFixture()
        val scenario = enterpriseScenario(fixture, "enterprise-mdl-authorized")
        val offer = fixture.createOffer(scenario, EnterpriseMobilePlatform.ANDROID)
        val walletId = "android-enterprise-batch-browser-${UUID.randomUUID()}"
        val wallet = createWallet(walletId, null)
        wallet.signingIdentity.initialize().activeIdentity()
        val session = wallet.startIssuance(IssuanceRequest(
            offer = CredentialOfferInput.Uri(offer.offerUrl),
        ))
        val holders = wallet.createIssuanceHolderKeys(2)
        val authorization = (session as IssuanceSession.AuthorizationCode).beginAuthorization(IssuanceClientRegistration("wallet-client", "walbatchtest://callback"), listOf(IssuanceCredentialSelection(session.offer.credentials.single().configurationId, IssuanceHolders.Existing(holders))))
        // Recreate the SDK before the browser callback; accepted choices must come from persisted state.
        val reopened = createWallet(walletId, null)
        reopened.signingIdentity.initialize().activeIdentity()
        BatchAuthorizationTestActivity.callback = CompletableDeferred()
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(authorization.request.url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val callback = withTimeout(120_000) {
            val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
            while (!BatchAuthorizationTestActivity.callback.isCompleted) {
                // Approve browser onboarding and the external-app handoff, never a signing prompt.
                try {
                    // Chrome's sign-in dismissal label varies between bundled browser versions.
                    val browserAction = device.findObject(By.res("com.android.chrome", "signin_fre_dismiss_button"))
                        ?: device.findObject(By.pkg("com.android.chrome").text(Pattern.compile(
                            "(?i)Accept & continue|Use without an account|No thanks|Open|Continue",
                        )))
                    browserAction?.click()
                } catch (_: StaleObjectException) {
                    // Chrome changed pages after lookup; the next iteration queries the new page.
                }
                delay(250)
            }
            BatchAuthorizationTestActivity.callback.await()
        }
        val stored = assertIs<WalletIssuanceOutcome.Stored>(
            reopened.completeAuthorization(authorization.id, callback))
        assertEquals(2, stored.credentialIds.toSet().size)
        assertCopiesPresentAfterRecreation(walletId, stored.credentialIds, fixture, scenario)
    }

    /** Operator-gated physical-device check; cancel the second holder's signing prompt. */
    @Test
    @PhysicalDeviceTest
    fun batchSigningCancellationStoresNoCredential() = runBlocking {
        assumeTrue("Requires an operator cancelling the signing prompt",
            InstrumentationRegistry.getArguments().getString("wallet.batch.cancel") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = instrumentation.startActivitySync(
            Intent(context, ScaAuthorizationTestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as ScaAuthorizationTestActivity
        instrumentation.runOnMainSync {
            activity.setContentView(android.widget.TextView(activity).apply {
                text = "Batch issuance check: cancel the system signing prompt."
            })
        }
        try {
            val fixture = requireFixture()
            val scenario = enterpriseScenario(fixture, "enterprise-mdl")
            val offer = fixture.createOffer(scenario, EnterpriseMobilePlatform.ANDROID)
            val walletId = "android-enterprise-batch-cancel-${UUID.randomUUID()}"
            val wallet = Wallet.open(activity, interactionContextProvider = { activity },
                config = WalletConfiguration(
                    walletId = walletId,
                    issuance = IssuanceConfiguration(developmentHttpOrigins = fixtureOrigins),
                    keyAuthorization = WalletKeyAuthorization(policy = KeyUseAuthorizationPolicy.None),
                ),
            )
            wallet.signingIdentity.initialize().activeIdentity()
            val session = wallet.startIssuance(IssuanceRequest(
                offer = CredentialOfferInput.Uri(offer.offerUrl),
            ))
            val first = wallet.createIssuanceHolderKeys(1, keyUseAuthorizationPolicy = KeyUseAuthorizationPolicy.None)
            val second = wallet.createIssuanceHolderKeys(1, keyUseAuthorizationPolicy = KeyUseAuthorizationPolicy.BiometricCurrentSet)
            val failed = assertIs<WalletIssuanceOutcome.Failed>((session as IssuanceSession.PreAuthorized).accept(credentials = listOf(IssuanceCredentialSelection(session.offer.credentials.single().configurationId, IssuanceHolders.Existing(first + second))), clientId = "eudiw-abca"))
            assertEquals(WalletIssuanceErrorCode.CRYPTO, failed.error.code)
            assertTrue(failed.storedCredentialIds.isEmpty())
            assertTrue(failed.deferredCredentials.isEmpty())
            assertTrue(createWallet(walletId, null).credentials().isEmpty())
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    private suspend fun receiveCredentialFromEnterpriseIssuer2(scenarioId: String) {
        val fixture = requireFixture()
        val scenario = enterpriseScenario(fixture, scenarioId)
        val offer = fixture.createOffer(scenario, EnterpriseMobilePlatform.ANDROID)
        val wallet = createWallet(
            walletId = "android-enterprise-receive-${scenario.id}-${UUID.randomUUID()}",
            attestation = offer.attestation,
        )
        wallet.signingIdentity.initialize().activeIdentity()

        val credentialIds = wallet.receiveCredential(offer.offerUrl, offer.txCode)

        assertTrue(
            credentialIds.isNotEmpty(),
            "Should receive ${scenario.displayName} from Enterprise issuer2",
        )
    }

    private suspend fun receiveAndPresentEnterpriseCredential(scenarioId: String) {
        val fixture = requireFixture()
        val scenario = enterpriseScenario(fixture, scenarioId)
        assertTrue(scenario.supportsPresentation, "${scenario.displayName} should support presentation")

        val offer = fixture.createOffer(scenario, EnterpriseMobilePlatform.ANDROID)
        val wallet = createWallet(
            walletId = "android-enterprise-present-${scenario.id}-${UUID.randomUUID()}",
            attestation = offer.attestation,
        )
        val bootstrapResult = wallet.signingIdentity.initialize().activeIdentity()

        val credentialIds = wallet.receiveCredential(offer.offerUrl, offer.txCode)
        assertTrue(credentialIds.isNotEmpty(), "Should receive ${scenario.displayName}")

        val credentials = wallet.credentials()
        assertTrue(credentials.isNotEmpty(), "Should have stored ${scenario.displayName} credentials")

        val session = fixture.createVerifierSession(scenario, EnterpriseMobilePlatform.ANDROID)
        val preview = assertIs<PresentationPreviewResult.Ready>(wallet.previewPresentation(session.authorizationRequestUri)).preview
        val selection = preview.credentialOptions.single { it.credential.id in credentialIds }.selection
        val presentResult = wallet.submitPresentation(wallet.reviewPresentation(
            preview.previewHandle,
            PresentationSelection(credentials = listOf(selection)),
            did = bootstrapResult.did,
        ))
        assertIs<PresentationResult.Acknowledged>(
            presentResult,
            "Enterprise verifier2 presentation should succeed for ${scenario.displayName}: credentials=$credentials, result=$presentResult",
        )

        fixture.waitForVerifierSuccess(session.sessionId)
    }

    private fun requireFixture(): EnterpriseMobileFixtureClient {
        val baseUrl = fixtureBaseUrl
        require(!baseUrl.isNullOrBlank()) {
            "Set enterprise_fixture_base_url to run Enterprise mobile integration tests"
        }
        return EnterpriseMobileFixtureClient(baseUrl)
    }

    private suspend fun enterpriseScenario(
        fixture: EnterpriseMobileFixtureClient,
        scenarioId: String,
    ): EnterpriseMobileScenario =
        fixture.scenarios().first { it.id == scenarioId }

    private suspend fun createWallet(
        walletId: String,
        attestation: EnterpriseMobileAttestationConfig?,
    ) = Wallet.open(context,
        WalletConfiguration(
            walletId = walletId,
            keyAuthorization = WalletKeyAuthorization(policy = KeyUseAuthorizationPolicy.None),
            issuance = IssuanceConfiguration(attestation = attestation?.toWalletAttestationConfig(), developmentHttpOrigins = fixtureOrigins),
        )
    )

    private fun EnterpriseMobileAttestationConfig.toWalletAttestationConfig() =
        WalletAttestationConfig(
            baseUrl = baseUrl,
            attesterPath = attesterPath,
            bearerToken = bearerToken,
            hostHeader = hostHeader,
        )

    private suspend fun Wallet.receiveCredential(
        offerUrl: String,
        transactionCode: String?,
    ): List<String> =
        when (
            val outcome = (startIssuance(IssuanceRequest(
                        offer = CredentialOfferInput.Uri(offerUrl),
                    )) as IssuanceSession.PreAuthorized).accept(transactionCode, clientId = "eudiw-abca")
        ) {
            is WalletIssuanceOutcome.Stored -> outcome.credentialIds
            is WalletIssuanceOutcome.Deferred -> error("Expected stored credentials, got deferred outcome: $outcome")
            is WalletIssuanceOutcome.Cancelled -> error("Expected stored credentials, got cancelled outcome")
            is WalletIssuanceOutcome.Failed -> error("Expected stored credentials, got failed outcome: ${outcome.error.message}")
        }
}

private fun SigningIdentityOperationResult.activeIdentity(): SigningIdentity =
    kotlin.test.assertIs<SigningIdentityOperationResult.Active>(this).identity
