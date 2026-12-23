package id.walt.walletdemo.compose.logic

import id.walt.wallet2.handlers.WalletIssuanceCredentialPreview
import id.walt.wallet2.handlers.WalletIssuanceGrant
import id.walt.wallet2.handlers.WalletIssuanceIssuerPreview
import id.walt.wallet2.handlers.WalletIssuanceMetadataProvenance
import id.walt.wallet2.handlers.WalletIssuanceOfferPreview
import id.walt.wallet2.handlers.WalletIssuanceBatchSession
import id.walt.wallet2.handlers.WalletIssuanceOutcome
import id.walt.wallet2.handlers.WalletIssuanceError
import id.walt.wallet2.handlers.WalletIssuanceErrorCode
import id.walt.wallet2.handlers.WalletIssuanceContinuation
import id.walt.wallet2.handlers.CredentialIssuanceFailure
import id.walt.wallet2.handlers.CredentialIssuanceStage
import id.waltid.openid4vci.wallet.credential.CredentialIssuanceTarget
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class IssuanceMappingTest {
    @Test
    fun acceptedCopiesReachTheMobileSdkWithTheirOwnKeysAndDids() {
        val result = listOf(WalletDemoCredentialSelection("pid", WalletDemoCredentialHolders.Existing(listOf(
            WalletDemoHolderBinding("first", "did:key:first"), WalletDemoHolderBinding("second", "did:key:second"),
        )))).toIssuanceSelections().single()
        assertEquals("pid", result.credentialConfigurationId)
        assertEquals(listOf("first", "second"), (result.holders as id.walt.wallet2.mobile.issuance.IssuanceHolders.Existing).bindings.map { it.keyId })
        assertEquals(listOf("did:key:first", "did:key:second"), (result.holders as id.walt.wallet2.mobile.issuance.IssuanceHolders.Existing).bindings.map { it.did })
        val generated = listOf(WalletDemoCredentialSelection("pid", WalletDemoCredentialHolders.NewKeys(2)))
            .toIssuanceSelections().single()
        assertEquals(id.walt.wallet2.mobile.issuance.IssuanceHolders.NewKeys(2), generated.holders)
    }

    @Test
    fun failedTargetPreservesStoredAndDeferredProgressIncludingDatasetIdentity() {
        val result = WalletIssuanceOutcome.Failed(
            sessionId = "issuance",
            error = WalletIssuanceError(WalletIssuanceErrorCode.NETWORK, "Later target failed"),
            storedCredentialIds = listOf("stored"),
            deferredCredentials = listOf(WalletIssuanceContinuation(
                id = "pending", credentialConfigurationId = "pid", credentialIdentifier = "dataset-2", intervalSeconds = 7,
            )),
            failure = CredentialIssuanceFailure(CredentialIssuanceTarget("pid", "dataset-3"), CredentialIssuanceStage.REQUEST,
                notAttempted = listOf(CredentialIssuanceTarget("pid", "dataset-4"), CredentialIssuanceTarget("mdl"))),
        ).toDemoIssuanceOutcome()
        val failed = assertIs<WalletDemoIssuanceOutcome.Failed>(result)
        assertEquals(listOf("stored"), failed.storedCredentialIds)
        assertEquals(
            WalletDemoDeferredCredential("pending", "pid", 7, "dataset-2", sessionId = "issuance"),
            failed.deferredCredentials.single(),
        )
        assertTrue(failed.offerConsumed)
        assertEquals(1, failed.failedTargetCount)
        assertEquals(2, failed.notAttemptedTargetCount)
    }

    @Test
    fun issuerTrustFailuresExplainTheDecisionAndRetainConfirmedIds() {
        for ((code, message) in listOf(
            WalletIssuanceErrorCode.ISSUER_NOT_TRUSTED to "The credential issuer is not trusted.",
            WalletIssuanceErrorCode.ISSUER_TRUST_UNAVAILABLE to "The configured trust source could not verify the issuer.",
        )) {
            val result = WalletIssuanceOutcome.Failed("session", WalletIssuanceError(code, "diagnostic"), storedCredentialIds = listOf("earlier"))
            val failure = assertIs<WalletDemoIssuanceOutcome.Failed>(result.toDemoIssuanceOutcome())
            assertEquals(message, failure.message)
            assertEquals(WalletDemoIssuanceFailureKind.IssuerTrust, failure.kind)
            assertEquals(listOf("earlier"), failure.storedCredentialIds)
        }
    }

    @Test
    fun issuerRejectionPreservesTheOfferRetryDecision() {
        val retryable = WalletIssuanceOutcome.Failed(
            sessionId = "issuance-retryable",
            error = WalletIssuanceError(WalletIssuanceErrorCode.ISSUER_RESPONSE, "Incorrect transaction code", canRetryOffer = true),
        ).toDemoIssuanceOutcome() as WalletDemoIssuanceOutcome.Failed
        val terminal = WalletIssuanceOutcome.Failed(
            sessionId = "issuance-terminal",
            error = WalletIssuanceError(WalletIssuanceErrorCode.ISSUER_RESPONSE, "Issuer rejected the offer", canRetryOffer = false),
        ).toDemoIssuanceOutcome() as WalletDemoIssuanceOutcome.Failed
        val signing = WalletIssuanceOutcome.Failed(
            sessionId = "issuance-signing",
            error = WalletIssuanceError(WalletIssuanceErrorCode.STORAGE, "Could not read the issuance session"),
            signingApprovalRequired = true,
        ).toDemoIssuanceOutcome() as WalletDemoIssuanceOutcome.Failed

        assertFalse(retryable.offerConsumed)
        assertEquals(WalletDemoIssuanceRetry.Offer("issuance-retryable"), retryable.retry)
        assertTrue(terminal.offerConsumed)
        assertFalse(signing.offerConsumed)
        assertEquals(WalletDemoIssuanceRetry.Signing("issuance-signing"), signing.retry)
    }

    @Test
    fun credentialLogoAccessibilityTextReachesTheOfferReviewModel() {
        val session = WalletIssuanceBatchSession(
            id = "issuance-1",
            offer = WalletIssuanceOfferPreview(
                grant = WalletIssuanceGrant.PRE_AUTHORIZED_CODE,
                issuer = WalletIssuanceIssuerPreview(
                    identifier = "https://issuer.example",
                    name = "Example issuer",
                    locale = "en",
                    logoUri = null,
                    logoAltText = null,
                    metadataProvenance = WalletIssuanceMetadataProvenance.Unsigned,
                ),
                credentials = listOf(
                    WalletIssuanceCredentialPreview(
                        configurationId = "mdl",
                        format = "mso_mdoc",
                        name = "Mobile Driving Licence",
                        descriptionText = null,
                        logoUri = "https://issuer.example/mdl.png",
                        logoAltText = "Driving licence logo",
                        backgroundColor = "#12107c",
                        backgroundImageUri = "https://issuer.example/mdl-bg.png",
                        textColor = "#FFFFFF",
                        doctype = "org.iso.18013.5.1.mDL",
                    ),
                ),
                transactionCode = null,
            ),
            batchSize = 4,
        )

        val preview = session.offer.toDemoIssuanceSession(session.id, session.batchSize, session.credentialDisplayMetadata).preview
        val offered = preview.offeredCredentials.single()
        assertEquals(4, preview.batchSize)
        assertEquals("Driving licence logo", offered.display?.logoAltText)
        assertEquals("#12107c", offered.display?.backgroundColor)
        assertEquals("https://issuer.example/mdl-bg.png", offered.display?.backgroundImageUri)
        assertEquals("#FFFFFF", offered.display?.textColor)
        assertEquals("org.iso.18013.5.1.mDL", offered.doctype)
        assertEquals("Mobile Driving Licence", offered.resolvedCardTitle())
    }

    @Test
    fun namelessMdocOfferUsesSharedFriendlyTitleNotConfigurationId() {
        val offered = WalletDemoOfferedCredentialMetadata(
            configurationId = "org.iso.18013.5.1.mDL",
            format = "mso_mdoc",
            vct = null,
            doctype = "org.iso.18013.5.1.mDL",
            display = null,
            claims = emptyList(),
        )
        assertEquals("Mobile Driving Licence", offered.resolvedCardTitle())
    }

    @Test
    fun presentationOptionUsesResolvedCardTitleNotRawFormat() {
        val option = WalletDemoPresentationCredentialOption(
            queryId = "mdl",
            credentialId = "cred-1",
            label = "mso_mdoc",
            issuer = null,
            format = "mso_mdoc",
            credentialDataJson = """{"docType":"org.iso.18013.5.1.mDL"}""",
            disclosures = emptyList(),
        )
        assertEquals("Mobile Driving Licence", option.resolvedCardTitle())
    }

    @Test
    fun presentationOptionUsesStoredLabelWhenMetadataAndPayloadHaveNoTitle() {
        val option = WalletDemoPresentationCredentialOption(
            queryId = "pid",
            credentialId = "cred-1",
            label = "Personal ID",
            issuer = null,
            format = "mso_mdoc",
            credentialDataJson = """{"given_name":"Ada"}""",
            disclosures = emptyList(),
        )
        assertEquals("Personal ID", option.resolvedCardTitle())
    }
}
