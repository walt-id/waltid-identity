package id.walt.walletdemo.compose.logic

import id.walt.wallet2.mobile.presentation.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class PresentationMappingTest {
    private val handle = PresentationPreviewHandle("preview")
    private val destination = "https://verifier.example/response"
    private val metadata = VerifierMetadata(
        display = MetadataDisplay(name = "Example Verifier"),
        clientUri = null,
        policyUri = null,
        termsOfServiceUri = null,
    )

    private fun signed(method: ClientIdentificationMethod) =
        PresentationRequestAuthentication.Authenticated("signed.request.object", "ES256", null, method)

    private fun signedReview(metadata: VerifierMetadata): WalletDemoSharingRequest {
        val request = PresentationRequest(
            clientId = "x509_san_dns:verifier.example",
            requestAuthentication = signed(ClientIdentificationMethod.X509_SAN_DNS),
            nonce = "nonce",
            responseEncryption = PresentationResponseEncryption.NotRequired,
            verifierMetadata = metadata,
            responseUri = destination,
        )
        val result = PresentationPreviewResult.Ready(PresentationPreview(handle, request, emptyList()))
        val ready = assertIs<WalletDemoPresentationPreviewResult.Ready>(result.toDemoPreviewResult())
        return ready.preview.toSharingReview().request
    }

    @Test
    fun verifiedSignatureDoesNotImplyRegisteredDetails() {
        assertEquals(WalletDemoRequestEvidence(true, false), signedReview(metadata).requestEvidence)
    }

    @Test
    fun signedRequestWithBlankDetailsOnlyReportsTheSignature() {
        val blank = VerifierMetadata(MetadataDisplay(name = " "), "", " ", null)
        val review = signedReview(blank)
        assertEquals(null, review.requester)
        assertEquals(true, review.requestEvidence?.signatureVerified)
    }

    @Test
    fun reportableErrorsKeepTheEvidenceAvailableBeforeReplying() {
        fun review(request: PartialPresentationRequest): WalletDemoSharingRequest {
            val result = PresentationPreviewResult.Invalid(handle, request, PresentationErrorCode.invalidRequest, "Missing nonce")
            return assertIs<WalletDemoPresentationPreviewResult.Invalid>(result.toDemoPreviewResult()).error.toSharingRequest()
        }

        val unsigned = PartialPresentationRequest(
            clientId = "redirect_uri:$destination",
            requestAuthentication = PresentationRequestAuthentication.Unauthenticated,
            responseEncryption = PresentationResponseEncryption.NotRequired,
            responseUri = destination,
        )
        assertEquals(false, review(unsigned).requestEvidence?.signatureVerified)

        val registered = unsigned.copy(
            clientId = "verifier",
            requestAuthentication = signed(ClientIdentificationMethod.PRE_REGISTERED),
            verifierMetadata = metadata.copy(display = null, policyUri = "https://verifier.example/privacy", fromRegistration = true),
        )
        assertEquals(WalletDemoRequestEvidence(true, true), review(registered).requestEvidence)
    }
}
