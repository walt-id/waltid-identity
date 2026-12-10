package id.walt.walletdemo.compose.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import id.walt.walletdemo.compose.logic.retentionUnspecified
import id.walt.walletdemo.compose.logic.WalletDemoPresentationCredentialOption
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
    options: List<WalletDemoPresentationCredentialOption> = emptyList(),
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        VerifierMetadataCard(request, reviewed, reportingError)
        request.readerTrust?.let { ReaderTrustDetails(it) }

        val transactions = reviewed?.review?.transactions
        if (transactions != null) transactions.forEach { group ->
            group.authorizer?.let { selected ->
                val label = options.firstOrNull { it.selection == selected }?.label
                ReviewMetadataSection(stringResource(Res.string.transaction_authorizer)) {
                    label?.let { Text(it) }
                    Text(stringResource(Res.string.transaction_authorizer_ids, selected.queryId, selected.credentialId))
                }
            }
            if (group.isPaymentTransaction) {
                val state = if (group.transactionType == "urn:eudi:sca:payment:1") paymentReview else WalletDemoPaymentReview.NotRequired
                if (state is WalletDemoPaymentReview.Ready) Text(stringResource(Res.string.payment_sd_jwt_notice))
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
    ReviewMetadataSection("Additional sign-in identity") {
        Text(
            "The wallet will also send a signed ID token. Verifiers can use this identity to link requests to you.",
            style = MaterialTheme.typography.bodyMedium,
        )
        MetadataDetailList(when (identity) {
            is WalletDemoSignInIdentity.Did -> listOf(
                MetadataDetailItem("Identifier (DID)", identity.subject),
                MetadataDetailItem("Signing key ID", identity.keyId),
            )
            is WalletDemoSignInIdentity.JwkThumbprint -> listOf(
                MetadataDetailItem("Public key thumbprint", identity.subject),
                MetadataDetailItem("Public key (JWK)", identity.publicKeyJwk),
            )
        })
    }
}

@Composable
private fun VerifierMetadataCard(request: WalletDemoSharingRequest, reviewed: WalletDemoClaimReview.Ready?, reportingError: Boolean) {
    val requester = request.requester
    val displayName = requester?.display?.name?.trim()?.takeIf { it.isNotEmpty() }
    val fallbackName = requester?.fallbackName?.trim()?.takeIf { it.isNotEmpty() }
    val identityName = displayName ?: fallbackName
    val verifiedOrigin = requester?.verifiedOrigin?.trim()?.takeIf { it.isNotEmpty() }
    val reply = request.reply
    val different = reply?.differsFrom(verifiedOrigin) == true
    val recipient = reply?.let {
        if (it.usesHttps && !different && it.origin != null) it.origin else it.address
    }?.takeIf { it.isNotBlank() }
    val name = identityName ?: verifiedOrigin ?: recipient ?: "Verifier"
    val originIsIdentity = verifiedOrigin != null && verifiedOrigin == name
    val originLabel = if (verifiedOrigin?.startsWith("https://", ignoreCase = true) == true)
        "Verified website" else "Verified origin"
    val requesterDetails = requester?.details.orEmpty().filter { !it.value.isNullOrBlank() }
    val retentionUnspecified = reviewed?.groups?.retentionUnspecified == true
    val namespace = reviewed?.groups?.namespaceInDetails?.unnamedNamespace
    val technicalDetails = request.technicalDetails.filter { !it.value.isNullOrBlank() } +
        listOfNotNull(namespace?.let { WalletDemoSharingDetail(stringResource(Res.string.share_namespace), it) })
    val hasDetails = reply != null || retentionUnspecified || requesterDetails.isNotEmpty() ||
        request.readerTrust != null ||
        request.responseProtection != WalletDemoSharingResponseProtection.None ||
        technicalDetails.isNotEmpty()
    if (identityName == null && verifiedOrigin == null && !hasDetails) return

    var expanded by rememberSaveable { mutableStateOf(false) }

    ExpandableMetadataCard(
        title = "Verifier",
        expanded = expanded,
        onToggle = { expanded = !expanded },
        modifier = Modifier.testTag(WalletUiTestTags.PresentationVerifierSection),
        toggleTestTag = WalletUiTestTags.PresentationRequesterDetailsToggle,
        summary = {
            MetadataIdentityRow(
                display = requester?.display,
                fallbackName = name,
                supportingText = originLabel.takeIf { originIsIdentity },
            )
            if (verifiedOrigin != null && !originIsIdentity) {
                MetadataDetailList(listOf(MetadataDetailItem(originLabel, verifiedOrigin)))
            }
            if (reply != null) {
                if (different) ReplyWarning(stringResource(Res.string.share_reply_different))
                if (recipient == null) {
                    ReplyWarning(stringResource(Res.string.share_reply_unknown))
                } else {
                    val label = if (recipient == name || recipient == verifiedOrigin) stringResource(Res.string.share_reply_here)
                        else stringResource(Res.string.share_reply_to, recipient)
                    Text(label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                    if (!reply.usesHttps) ReplyWarning(stringResource(Res.string.share_reply_http))
                    else if (reply.origin == null) ReplyWarning(stringResource(Res.string.share_reply_check))
                }
                if (request.requestEvidence?.signatureVerified == false) {
                    ReplyWarning(stringResource(Res.string.share_unsigned))
                }
                when (request.responseProtection) {
                    WalletDemoSharingResponseProtection.None -> ReplyWarning(stringResource(Res.string.share_encryption_none))
                    WalletDemoSharingResponseProtection.Unreported -> ReplyWarning(stringResource(Res.string.share_encryption_unknown))
                    is WalletDemoSharingResponseProtection.Encrypted -> Unit
                }
            }
        },
        details = {
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.testTag(WalletUiTestTags.PresentationRequesterDetails),
            ) {
                if (retentionUnspecified) Text(stringResource(Res.string.share_retention_unknown))
                if (request.requestEvidence?.signatureVerified == true) {
                    Text(stringResource(Res.string.share_signature_verified), style = MaterialTheme.typography.bodySmall)
                }
                val identityItems = buildList {
                    reply?.address?.takeUnless { it == recipient }?.let {
                        add(MetadataDetailItem(stringResource(Res.string.share_reply_address), it))
                    }
                    if (reply != null && request.requestEvidence == null) {
                        add(MetadataDetailItem(stringResource(Res.string.share_authentication), stringResource(Res.string.share_unknown)))
                    }
                    if (requester != null) request.requestEvidence?.let {
                        val source = if (it.detailsFromRegistration) Res.string.share_registered else Res.string.share_supplied
                        add(MetadataDetailItem(stringResource(Res.string.share_details_source), stringResource(source)))
                    }
                    addAll(requesterDetails.map { MetadataDetailItem(it.label, it.value, it.linkUri) })
                }
                if (identityItems.isNotEmpty()) {
                    MetadataDetailList(identityItems)
                    MetadataRowDivider()
                }
                if (reply != null && !reportingError) Text(stringResource(Res.string.share_refusal_notice),
                    style = MaterialTheme.typography.bodySmall)
                ResponseProtectionDetails(request.responseProtection)
                if (technicalDetails.isNotEmpty()) {
                    MetadataRowDivider()
                    Text(
                        "Technical request details",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.testTag(WalletUiTestTags.PresentationTechnicalDetailsSection),
                    )
                    MetadataDetailList(
                        technicalDetails.map { MetadataDetailItem(it.label, it.value, it.linkUri) },
                        modifier = Modifier.testTag(WalletUiTestTags.VerifierTechnicalDetails),
                    )
                }
            }
        },
    )
}

@Composable
private fun ReplyWarning(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
}

@Composable
private fun ReaderTrustDetails(readerTrust: WalletDemoReaderTrust) {
    val headline: String
    val explanation: String
    val identity: WalletDemoSharingDetail?
    when (readerTrust) {
        WalletDemoReaderTrust.NotAuthenticated -> {
            headline = "Reader not authenticated"
            explanation = "The request carried no reader signature, so this wallet cannot tell you who is asking."
            identity = null
        }
        WalletDemoReaderTrust.PendingVerification -> {
            headline = stringResource(Res.string.annex_pending)
            explanation = stringResource(Res.string.annex_allow_untrusted)
            identity = null
        }
        is WalletDemoReaderTrust.Untrusted -> {
            headline = "Reader identity not trusted by this wallet"
            explanation = readerTrust.reason
            identity = null
        }
        is WalletDemoReaderTrust.Trusted -> {
            headline = "Trusted reader"
            explanation = "The reader signature was verified and this wallet recognises the reader."
            identity = WalletDemoSharingDetail("Reader identity", readerTrust.readerIdentity)
        }
    }

    Column(
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.testTag(WalletUiTestTags.PresentationReaderTrustSection),
    ) {
        Text(headline, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
        Text(
            explanation,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        identity?.let {
            MetadataDetailList(listOf(MetadataDetailItem(it.label, it.value)))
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
                            WalletDemoSharingResponseProtection.Unreported -> "Unknown"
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
