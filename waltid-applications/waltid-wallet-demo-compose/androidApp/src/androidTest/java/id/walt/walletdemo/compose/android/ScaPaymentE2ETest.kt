@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package id.walt.walletdemo.compose.android

import android.util.Base64
import androidx.credentials.DigitalCredential
import androidx.credentials.ExperimentalDigitalCredentialApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import id.walt.mobile.test.backend.DemoPayment
import id.walt.mobile.test.backend.DemoTestBackend
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.identity.SigningIdentityState
import id.walt.crypto2.keys.KeyUseAuthorizationPolicy
import id.walt.crypto2.keys.KeyProtectionLevel
import id.walt.walletdemo.compose.logic.openAndroidDemoWallet
import id.walt.walletdemo.compose.android.WalletComposeE2EHelper.clickByTag
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest

import id.walt.mobile.test.PhysicalDeviceTest

/** Real app setup and issuance, then native SCA authorization through Credential Manager. */
@PhysicalDeviceTest
@RunWith(AndroidJUnit4::class)
@OptIn(ExperimentalDigitalCredentialApi::class)
internal class ScaPaymentE2ETest : DigitalCredentialSharingE2E() {
    override val wallet: Wallet get() = provisionedWallet
    override val issuedCredentialIds: Set<String> get() = provisionedCredentialIds
    /** Select this physical class explicitly with -e wallet.sca approve. */
    @Test
    fun sharesScaSdJwtWithNativeAuthorization() = runBlocking {
        for (payment in DemoPayment.entries) sharePayment(payment)
    }

    /** Exercise the positive two-mdoc path on the same isolated, biometric-only wallet. */
    @Test
    fun sharesMdocPaymentWithNativeAuthorizationAndSecondCredential() = runBlocking {
        val fixture = fixture()
        val payment = DemoTestBackend.presentationScenarios.first { it.id == "sca-payment-card" }
        val age = DemoTestBackend.presentationScenarios.first { it.id == "eu-age-verification" }
        val added = mutableSetOf<String>()
        try {
            for (scenario in listOf(payment, age)) {
                val offer = DemoTestBackend.createOffer(scenario)
                WalletComposeE2EHelper.receiveThroughApp(fixture.device, offer.offerUrl)
                withTimeout(OPERATOR_TIMEOUT) {
                    while (true) {
                        val newIDs = wallet.credentials().map { it.id }.toSet() - issuedCredentialIds - added
                        if (newIDs.isNotEmpty()) {
                            added += newIDs.single()
                            break
                        }
                        delay(250)
                    }
                }
            }
            check(wallet.refreshDigitalCredentialRegistration().available)
            fixture.device.pressHome()
            val session = DemoTestBackend.createDcApiVerifierSession(
                credentialQueries = listOf(payment.verifierCredentialQuery, age.verifierCredentialQuery),
                expectedOrigins = listOf(nativeAppOrigin(fixture.context)),
                transactionData = listOf(DemoTestBackend.scaPaymentTransactionData("sca_payment_card")),
            )
            val request = fixture.startCredentialRequest(session.requestJson)
            fixture.enterProviderReview(request, "eu.europa.ec.eudi.sca.payment_card.1")
            WalletComposeE2EHelper.assertTextContainingVisibleAfterScrolling(
                fixture.device, "does not report the biometric check", "Missing mdoc payment explanation",
            )
            clickByTag(fixture.device, WALLET_SHARE_BUTTON_TAG)
            println("SCA_OPERATOR: approve the native prompts for the payment and age credentials")
            clickByTag(fixture.device, "payment-unsigned-confirm")
            val result = withTimeout(OPERATOR_TIMEOUT) { request.await() }
            val credential = result.getOrThrow().credential as DigitalCredential
            val info = assertVerifierAccepted(
                session.sessionId, credential.credentialJson, "sca_payment_card",
                listOf("mso_mdoc/device-auth", "mso_mdoc/issuer_auth", "mso_mdoc/transaction-data-hash-check"),
            )
            val presented = info.getValue("presented_credentials").jsonObject
            check("proof_of_age" in presented)
        } finally {
            added.forEach { check(wallet.deleteCredential(it)) }
            check(wallet.refreshDigitalCredentialRegistration().available)
        }
    }

    private suspend fun sharePayment(payment: DemoPayment) {
        val fixture = fixture()
        val scenario = DemoTestBackend.scaPaymentSdJwtScenario
        val session = DemoTestBackend.createDcApiVerifierSession(
            credentialQueries = listOf(scenario.verifierCredentialQuery),
            expectedOrigins = listOf(nativeAppOrigin(fixture.context)),
            signedRequest = true,
            transactionData = listOf(DemoTestBackend.scaPaymentTransactionData("sca_payment", payment)),
        )
        val wire = Json.parseToJsonElement(session.requestJson).jsonObject.getValue("requests").jsonArray.single().jsonObject
        assertEquals("openid4vp-v1-signed", wire.getValue("protocol").jsonPrimitive.content)
        val requestObject = wire.getValue("data").jsonObject.getValue("request").jsonPrimitive.content
        val requestClaims = Json.parseToJsonElement(Base64.decode(requestObject.split('.')[1], Base64.URL_SAFE).decodeToString()).jsonObject
        val encodedEntry = requestClaims.getValue("transaction_data").jsonArray.single().jsonPrimitive.content
        WalletGalleryEvidence.request("presentation", session.requestJson)
        val request = fixture.startCredentialRequest(session.requestJson)
        fixture.enterProviderReview(request, scenario.credentialConfigurationId)
        WalletPaymentReviewE2E.review(fixture.device, payment, "physical-payment-${payment.name.lowercase()}")
        println("SCA_OPERATOR: approve the next biometric prompt after payment review")
        clickByTag(fixture.device, WALLET_SHARE_BUTTON_TAG)
        val result = withTimeout(OPERATOR_TIMEOUT) { request.await() }
        val credential = result.getOrThrow().credential as DigitalCredential
        val response = Json.parseToJsonElement(credential.credentialJson).jsonObject
        val presentation = response.getValue("data").jsonObject.getValue("vp_token").jsonObject
            .getValue("sca_payment").jsonArray.single().jsonPrimitive.content
        val claims = keyBindingJwtClaims(presentation)
        val expectedHash = Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(encodedEntry.encodeToByteArray()),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        assertEquals(listOf(expectedHash), claims.getValue("transaction_data_hashes").jsonArray.map { it.jsonPrimitive.content })
        assertEquals("sha-256", claims["transaction_data_hashes_alg"]?.jsonPrimitive?.content)
        assertEquals("origin:${nativeAppOrigin(fixture.context)}", claims["aud"]?.jsonPrimitive?.content)
        assertEquals(requestClaims["nonce"], claims["nonce"])
        assertEquals("dc_api", claims["response_mode"]?.jsonPrimitive?.content)
        assertEquals(4, java.util.UUID.fromString(claims.getValue("jti").jsonPrimitive.content).version())
        assertEquals(Json.parseToJsonElement("""[{"possession":"other"},{"inherence":"other"}]"""), claims["amr"])
        assertVerifierAccepted(session.sessionId, credential.credentialJson, "sca_payment",
            SD_JWT_REQUIRED_POLICIES + "dc+sd-jwt/transaction-data-hash-check")
        println("SCA_DEVICE_E2E shape=${payment.name.lowercase()} nativeApproved=true walletReview=true exactEncodedHash=true verifier=SUCCESSFUL")
    }

    companion object {
        private lateinit var provisionedWallet: Wallet
        private lateinit var provisionedCredentialIds: Set<String>
        private const val OPERATOR_TIMEOUT = 180_000L

        @JvmStatic
        @BeforeClass
        fun provisionThroughApp(): Unit = runBlocking {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val context = instrumentation.targetContext
            check(context.packageName == "id.walt.wallet.compose.test") { "Use a fresh isolated preview installation" }
            check(InstrumentationRegistry.getArguments().getString("wallet.sca") == "approve") {
                "Select the physical payment test with -e wallet.sca approve"
            }
            val offer = DemoTestBackend.createOffer(DemoTestBackend.scaPaymentSdJwtScenario)
            WalletGalleryEvidence.request("issuance", offer.offerUrl)
            val created = openAndroidDemoWallet(context, demoWalletConfig())
            provisionedWallet = created.wallet
            check(provisionedWallet.credentials().isEmpty() && provisionedWallet.signingIdentity.state() == SigningIdentityState.Absent) {
                "Preview app already contains wallet material; use a fresh installation"
            }
            val device = UiDevice.getInstance(instrumentation)
            WalletComposeE2EHelper.launchAndCreateScaIdentity(context, device)
            WalletComposeE2EHelper.receiveThroughApp(device, offer.offerUrl)
            provisionedWallet = openAndroidDemoWallet(context, demoWalletConfig()).wallet
            val active = provisionedWallet.signingIdentity.state() as? SigningIdentityState.Active
                ?: error("The app did not create a signing identity")
            assertEquals(KeyProtectionLevel.HARDWARE, active.identity.keyFacts.protection)
            assertEquals(KeyUseAuthorizationPolicy.BiometricCurrentSet, active.identity.authorization)
            val credential = provisionedWallet.credentials().single()
            provisionedCredentialIds = setOf(credential.id)
            val claims = Json.parseToJsonElement(credential.credentialDataJson).jsonObject
            val boundJwk = claims.getValue("cnf").jsonObject.getValue("jwk").jsonObject
            val identityJwk = Json.parseToJsonElement(active.identity.publicJwk).jsonObject
            listOf("kty", "crv", "x", "y").forEach { assertEquals(identityJwk[it], boundJwk[it]) }
            // Reopen through the factory used by independently launched Credential Manager activities.
            provisionedWallet = openAndroidDemoWallet(context, demoWalletConfig()).wallet
            assertEquals(active, provisionedWallet.signingIdentity.state())
            assertEquals(provisionedCredentialIds, provisionedWallet.credentials().map { it.id }.toSet())
            val registration = provisionedWallet.refreshDigitalCredentialRegistration()
            check(registration.available && registration.entryCount == 1) { "Credential registration failed: $registration" }
            device.pressHome()
        }
    }
}
