@file:Suppress("unused", "UNUSED_VARIABLE")

package examples

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.credentials.DigitalCredential
import androidx.credentials.ExperimentalDigitalCredentialApi
import androidx.credentials.registry.provider.ClearCreationOptionsRequest
import androidx.credentials.registry.provider.RegistryManager
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.digitalcredentials.*
import id.walt.wallet2.mobile.issuance.CredentialOfferInput
import id.walt.wallet2.mobile.issuance.IssuanceRequest
import id.walt.wallet2.mobile.presentation.PresentationCredentialSelection
import id.walt.wallet2.mobile.presentation.PresentationSelection
import id.walt.wallet2.mobile.proximity.ProximityReaderTrustEvaluator

private fun presence() {
    // doc-snippet:start kotlin-dc-presence
    val settings = DigitalCredentialsConfiguration(registry = CredentialRegistrationTarget.Platform)
    // doc-snippet:end kotlin-dc-presence
}

private fun values(context: Context) {
    // doc-snippet:start kotlin-dc-values
    val settings = DigitalCredentialsConfiguration(
        registry = AndroidDigitalCredentialRegistry(
            context,
            includeClaimValues = true,
            fetchRemoteArtwork = false,
        ),
    )
    // doc-snippet:end kotlin-dc-values
}

private suspend fun refresh(wallet: Wallet) {
    // doc-snippet:start kotlin-dc-refresh
    wallet.refreshDigitalCredentialRegistration()
    val issuanceAvailable = wallet.digitalCredentialCapabilities().capabilities.any {
        it.protocol == "openid4vci-v1" && it.supported
    }
    // doc-snippet:end kotlin-dc-refresh
}

private fun policy(evaluator: ProximityReaderTrustEvaluator) {
    // doc-snippet:start kotlin-dc-policy
    val settings = DigitalCredentialsConfiguration(
        registry = CredentialRegistrationTarget.Platform,
        annexCReaderPolicy = AnnexCReaderPolicy.RequireTrusted(evaluator),
    )
    // doc-snippet:end kotlin-dc-policy
}

// doc-snippet:start kotlin-dc-clear-create
@OptIn(ExperimentalDigitalCredentialApi::class)
suspend fun stopAdvertisingIssuance(context: android.content.Context) {
    RegistryManager.create(context).clearCreationOptions(
        ClearCreationOptionsRequest(
            ClearCreationOptionsRequest.PerTypeConfig(
                isDeleteAll = false,
                type = DigitalCredential.TYPE_DIGITAL_CREDENTIAL,
                registryIds = listOf("openid4vci"),
            ),
        ),
    )
}
// doc-snippet:end kotlin-dc-clear-create

private fun get(
    activity: Activity, brokerPackage: String, releaseCertificateSha256: String, privilegedAppsJson: String,
) {
    // doc-snippet:start kotlin-dc-get
    val brokers = mapOf(brokerPackage to setOf(releaseCertificateSha256))
    val input = AndroidDigitalCredentialProvider.extract(activity, brokers, privilegedAppsJson)
    // doc-snippet:end kotlin-dc-get
}

private suspend fun present(
    wallet: Wallet, activity: Activity, input: AndroidDigitalCredentialProviderInput,
    choose: suspend (DigitalCredentialPreview) -> PresentationSelection,
    approve: suspend (DigitalCredentialReview) -> Boolean,
) {
    // doc-snippet:start kotlin-dc-openid
    val preview = input.previewOpenId4Vp(wallet)
    val selection = choose(preview)
    val review = wallet.reviewDigitalCredentialPresentation(preview.requestId, selection)
    if (approve(review)) {
        val response = wallet.submitDigitalCredentialPresentation(review)
        activity.setResult(Activity.RESULT_OK, input.response(response))
    } else {
        input.discard()
        val refusal = Intent().also(AndroidDigitalCredentialProvider::setCancellation)
        activity.setResult(Activity.RESULT_OK, refusal)
    }
    activity.finish()
    // doc-snippet:end kotlin-dc-openid
}

private suspend fun create(
    wallet: Wallet, activity: Activity, brokers: Map<String, Set<String>>, privilegedAppsJson: String,
    reviewAndAccept: suspend (String, id.walt.wallet2.mobile.issuance.IssuanceSession) -> Boolean,
) {
    // doc-snippet:start kotlin-dc-create
    val offer = AndroidDigitalCredentialCreateProvider.extract(activity, brokers, privilegedAppsJson)
    val session = wallet.startIssuance(
        IssuanceRequest(offer = CredentialOfferInput.InlineJson(offer.offerJson)),
    )
    if (reviewAndAccept(offer.verifiedOrigin, session)) {
        activity.setResult(Activity.RESULT_OK, offer.acknowledgment())
        activity.finish()
    }
    // doc-snippet:end kotlin-dc-create
}

private suspend fun annex(
    wallet: Wallet, activity: Activity, input: AndroidDigitalCredentialProviderInput,
    reviewAndChoose: suspend (AnnexCPreview) -> List<PresentationCredentialSelection>,
) {
    // doc-snippet:start kotlin-dc-annex
    val preview = input.previewAnnexC(wallet)
    val approved = reviewAndChoose(preview)
    val submission = input.annexCSubmission(approved)
    val response = wallet.submitAnnexCPresentation(submission)
    activity.setResult(Activity.RESULT_OK, input.response(response))
    activity.finish()
    // doc-snippet:end kotlin-dc-annex
}
