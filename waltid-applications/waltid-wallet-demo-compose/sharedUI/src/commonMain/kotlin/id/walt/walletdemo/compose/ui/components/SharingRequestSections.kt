package id.walt.walletdemo.compose.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import id.walt.walletdemo.compose.logic.WalletDemoClaimReview
import id.walt.walletdemo.compose.logic.namespaceInDetails
import id.walt.walletdemo.compose.logic.WalletDemoReaderTrust
import id.walt.walletdemo.compose.logic.WalletDemoSharingDetail
import id.walt.walletdemo.compose.logic.WalletDemoSharingEncryptionMechanism
import id.walt.walletdemo.compose.logic.WalletDemoSharingRequest
import id.walt.walletdemo.compose.logic.WalletDemoSharingResponseProtection
import id.walt.walletdemo.compose.logic.WalletDemoSignInIdentity
import id.walt.walletdemo.compose.logic.isPaymentTransaction
import id.walt.walletdemo.compose.logic.WalletDemoPaymentReview
import id.walt.walletdemo.compose.ui.WalletUiTestTags
import id.walt.walletdemo.compose.ui.resources.*
import org.jetbrains.compose.resources.stringResource

/**
 * Renders requester identity plus the technical request facts revealed by tapping that box.
 *
 * Only the concepts [request] actually carries are rendered. A transport that has no reader
 * authentication or no requester metadata gets no such section rather than a section saying the
 * request is anonymous or unauthenticated.
 */
@Composable
internal fun SharingRequestSections(
    request: WalletDemoSharingRequest,
    modifier: Modifier = Modifier,
    paymentReview: WalletDemoPaymentReview = WalletDemoPaymentReview.NotRequired,
    reviewed: WalletDemoClaimReview.Ready? = null,
    reportingError: Boolean = false,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        VerifierMetadataCard(request, reviewed, reportingError)

        val transactions = reviewed?.review?.transactions
        if (transactions != null) transactions.forEach { group ->
            val state = if (group.transactionType == "urn:eudi:sca:payment:1") paymentReview else WalletDemoPaymentReview.NotRequired
            if (group.isPaymentTransaction) {
                PaymentConsentSection(state, listOf(group))
            } else ClaimGroupSection(group, collapsible = false)
        } else {
            request.transactionData.filterNot { it.isPaymentTransaction }.forEach { group ->
                ClaimGroupSection(group, collapsible = false)
            }
            PaymentConsentSection(paymentReview, request.transactionData.filter { it.isPaymentTransaction })
        }
    }
}

@Composable
internal fun SignInIdentitySection(identity: WalletDemoSignInIdentity) {
    Column(Modifier.fillMaxWidth().padding(16.dp)) {
        MetadataDisclosure("Sign-in identifier", initiallyExpanded = false,
            summaryContent = {
                Text(identity.subject, style = MaterialTheme.typography.bodyMedium)
                Text("The verifier can use this identifier to recognize you again.", style = MaterialTheme.typography.bodySmall)
            }) {
            MetadataDetailList(listOf(when (identity) {
                is WalletDemoSignInIdentity.Did -> MetadataDetailItem("Signing key ID", identity.keyId)
                is WalletDemoSignInIdentity.JwkThumbprint -> MetadataDetailItem("Public key (JWK)", identity.publicKeyJwk)
            }))
        }
    }
}

@Composable
private fun VerifierMetadataCard(request: WalletDemoSharingRequest, reviewed: WalletDemoClaimReview.Ready?, reportingError: Boolean) {
    val requester = request.requester
    val identity = requester?.display?.name?.takeIf(String::isNotBlank) ?: requester?.fallbackName?.takeIf(String::isNotBlank)
    val origin = requester?.verifiedOrigin?.takeIf(String::isNotBlank)
    val originLabel = if (origin?.startsWith("https://", ignoreCase = true) == true) "Verified website" else "Verified origin"
    val reply = request.reply
    val address = reply?.address?.takeIf(String::isNotBlank)
    val name = identity ?: origin ?: reply?.origin ?: address ?: "Verifier"
    val destinationWarning = when {
        reply == null -> null
        address == null -> stringResource(Res.string.share_reply_unknown)
        reply.differsFrom(origin) -> stringResource(Res.string.share_reply_different)
        reply.origin == null -> stringResource(Res.string.share_reply_check)
        else -> null
    }
    val insecureTransport = reply != null && !reply.address.isNullOrBlank() && !reply.usesHttps
    val originIsIdentity = origin != null && origin == name
    val caption = when {
        originIsIdentity -> originLabel
        identity == null && origin == null && address != null -> "Reply address"
        else -> null
    }
    val technicalDetails = request.technicalDetails + listOfNotNull(
        reviewed?.groups?.namespaceInDetails?.unnamedNamespace?.let { WalletDemoSharingDetail(stringResource(Res.string.share_namespace), it) })
    if (identity == null && origin == null && reply == null && request.readerTrust == null &&
        technicalDetails.none { !it.value.isNullOrBlank() } && request.responseProtection == WalletDemoSharingResponseProtection.None) return
    var expanded by rememberSaveable(request) { mutableStateOf(false) }
    ExpandableMetadataCard(
        title = "Verifier",
        expanded = expanded,
        onToggle = { expanded = !expanded },
        modifier = Modifier.testTag(WalletUiTestTags.PresentationVerifierSection),
        toggleTestTag = WalletUiTestTags.PresentationRequesterDetailsToggle,
        summaryDescription = listOfNotNull(name, caption).joinToString(", "),
        warning = destinationWarning != null || insecureTransport || request.requestEvidence?.signatureVerified == false ||
            (reply != null && request.responseProtection == WalletDemoSharingResponseProtection.None) ||
            request.readerTrust == WalletDemoReaderTrust.NotAuthenticated ||
            request.readerTrust is WalletDemoReaderTrust.Untrusted,
        summary = {
            MetadataIdentityRow(requester?.display, name, caption)
        },
        details = {
            Column(Modifier.testTag(WalletUiTestTags.PresentationRequesterDetails),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (origin != null && !originIsIdentity) MetadataDetailList(listOf(MetadataDetailItem(originLabel, origin)))
                if (reply != null) {
                    MetadataDetailList(listOf(MetadataDetailItem(stringResource(Res.string.share_reply_address), address ?: stringResource(Res.string.share_unknown))))
                    destinationWarning?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                    if (insecureTransport) Text(stringResource(Res.string.share_reply_http), color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall)
                    MetadataDetailList(listOf(MetadataDetailItem(stringResource(Res.string.share_authentication), when (request.requestEvidence?.signatureVerified) {
                        true -> stringResource(Res.string.share_signature_verified)
                        false -> stringResource(Res.string.share_unsigned)
                        null -> stringResource(Res.string.share_unknown)
                    })))
                }
                request.readerTrust?.let { ReaderTrustDetails(it) }
                if (requester != null) request.requestEvidence?.let {
                    MetadataDetailList(listOf(MetadataDetailItem(stringResource(Res.string.share_details_source),
                        stringResource(if (it.detailsFromRegistration) Res.string.share_registered else Res.string.share_supplied))))
                }
                ResponseProtectionDetails(request.responseProtection)
                if (reply != null) Text(if (reportingError) stringResource(Res.string.share_error_link)
                    else stringResource(Res.string.share_refusal_notice),
                    style = MaterialTheme.typography.bodySmall)
                MetadataDetailList(requester?.details.orEmpty().map { MetadataDetailItem(it.label, it.value, it.linkUri) })
                if (technicalDetails.any { !it.value.isNullOrBlank() }) {
                    MetadataRowDivider()
                    Text("Technical request details", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.testTag(WalletUiTestTags.PresentationTechnicalDetailsSection))
                    MetadataDetailList(technicalDetails.map { MetadataDetailItem(it.label, it.value, it.linkUri) },
                        modifier = Modifier.testTag(WalletUiTestTags.VerifierTechnicalDetails))
                }
            }
        },
    )
}

@Composable
private fun ReaderTrustDetails(readerTrust: WalletDemoReaderTrust) {
    Column(
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.testTag(WalletUiTestTags.PresentationReaderTrustSection),
    ) {
        when (readerTrust) {
            WalletDemoReaderTrust.NotAuthenticated -> {
                Text(stringResource(Res.string.annex_unauthenticated))
                Text("The request carried no reader signature.", style = MaterialTheme.typography.bodySmall)
            }
            WalletDemoReaderTrust.PendingVerification -> {
                Text(stringResource(Res.string.annex_pending))
                Text("The wallet checks the reader signature before sharing.", style = MaterialTheme.typography.bodySmall)
            }
            is WalletDemoReaderTrust.Untrusted -> {
                Text(stringResource(Res.string.annex_untrusted))
                Text(readerTrust.reason, style = MaterialTheme.typography.bodySmall)
            }
            is WalletDemoReaderTrust.Trusted -> {
                Text(stringResource(Res.string.annex_trusted))
                readerTrust.readerIdentity?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            }
        }
    }
}

@Composable
private fun ResponseProtectionDetails(protection: WalletDemoSharingResponseProtection) {
    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.testTag(WalletUiTestTags.PresentationResponseProtectionSection),
    ) {
        Text(
            "Response protection",
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
        )
        MetadataDetailList(
            buildList {
                add(
                    MetadataDetailItem(
                        "Message-level encryption",
                        when (protection) {
                            WalletDemoSharingResponseProtection.Unreported -> stringResource(Res.string.share_unknown)
                            WalletDemoSharingResponseProtection.None -> "None"
                            is WalletDemoSharingResponseProtection.Encrypted -> "Encrypted"
                        },
                    )
                )
                if (protection is WalletDemoSharingResponseProtection.Encrypted) {
                    add(MetadataDetailItem("Encryption mechanism", protection.mechanism.displayName))
                    add(MetadataDetailItem("Key management algorithm", protection.keyManagementAlgorithm))
                    add(MetadataDetailItem("Content encryption algorithm", protection.contentEncryptionAlgorithm))
                    add(MetadataDetailItem("Verifier key ID", protection.verifierKeyId))
                    add(MetadataDetailItem("Verifier key thumbprint", protection.verifierKeyThumbprint))
                }
            }
        )
    }
}

private val WalletDemoSharingEncryptionMechanism.displayName: String
    get() = when (this) {
        WalletDemoSharingEncryptionMechanism.Jwe -> "JWE encrypted response"
        WalletDemoSharingEncryptionMechanism.DcApiJwt -> "OpenID4VP dc_api.jwt"
        WalletDemoSharingEncryptionMechanism.AnnexCHpke -> "ISO 18013-7 Annex C HPKE"
    }
