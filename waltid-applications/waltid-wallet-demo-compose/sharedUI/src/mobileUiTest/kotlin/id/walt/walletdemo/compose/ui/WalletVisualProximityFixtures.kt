package id.walt.walletdemo.compose.ui

import id.walt.wallet2.mobile.proximity.ProximityCredentialOption
import id.walt.wallet2.mobile.proximity.ProximityDeviceAuthenticationMethod
import id.walt.wallet2.mobile.proximity.ProximityDocumentReview
import id.walt.wallet2.mobile.proximity.ProximityDocumentSubmission
import id.walt.wallet2.mobile.proximity.ProximityElementReference
import id.walt.wallet2.mobile.proximity.ProximityError
import id.walt.wallet2.mobile.proximity.ProximityErrorCategory
import id.walt.wallet2.mobile.proximity.ProximityReaderAuthentication
import id.walt.wallet2.mobile.proximity.ProximityReaderAuthenticationOutcome
import id.walt.wallet2.mobile.proximity.ProximityReaderAuthenticationScope
import id.walt.wallet2.mobile.proximity.ProximityReaderCertificatePathState
import id.walt.wallet2.mobile.proximity.ProximityReaderTrustDecision
import id.walt.wallet2.mobile.proximity.ProximityReaderTrustState
import id.walt.wallet2.mobile.proximity.ProximityRecovery
import id.walt.wallet2.mobile.proximity.ProximityRequestedElement
import id.walt.wallet2.mobile.proximity.ProximityReview
import id.walt.wallet2.mobile.proximity.ProximityReviewId
import id.walt.wallet2.mobile.proximity.ProximityState
import id.walt.wallet2.mobile.proximity.ProximitySubmission
import id.walt.walletdemo.compose.logic.*
import kotlin.time.Instant
import kotlinx.serialization.json.*

/** Both native and Compose renderers read these synthetic nearby facts. */
internal object WalletVisualProximityFixtures {
    private fun text(key: String) = WalletVisualFixtures.nearbyReviewData.getValue(key).jsonPrimitive.content
    val completedAt get() = Instant.parse(text("completedAt"))
    private val element get() = ProximityElementReference(text("namespace"), text("element"))
    val credential get() = CredentialSummary(id = text("credentialId"), format = "mso_mdoc", issuer = text("issuer"), label = text("title"),
        credentialDataJson = buildJsonObject { putJsonObject(text("namespace")) { put(text("element"), text("value")) } }.toString(),
        metadataJson = buildJsonObject {
            putJsonArray("credentialDisplay") { add(buildJsonObject { put("name", text("title")); put("background_color", text("backgroundColor")) }) }
            putJsonArray("credentialClaims") { add(buildJsonObject {
                putJsonArray("path") { add(text("namespace")); add(text("element")) }
                putJsonArray("display") { add(buildJsonObject { put("name", text("label")); put("locale", "en") }) }
            }) }
        }.toString())
    val details get() = mapOf(credential.id to credential.toCredentialDetails())
    val review get() = ProximityReview(
        reviewId = ProximityReviewId(text("id")), exchange = 1,
        documents = listOf(ProximityDocumentReview(requestIndex = 0, docType = text("docType"), credentialOptions = listOf(
            ProximityCredentialOption(credentialId = text("credentialId"), label = text("title"), issuer = text("issuer"),
                validUntil = Instant.parse("2030-01-01T00:00:00Z"), deviceAuthentication = ProximityDeviceAuthenticationMethod.Signature,
                requestedElements = listOf(ProximityRequestedElement(text("namespace"), text("element"), intentToRetain = true)))
        ))),
        readerAuthentication = listOf(ProximityReaderAuthentication(scope = ProximityReaderAuthenticationScope.WholeRequest,
            outcome = ProximityReaderAuthenticationOutcome.Valid(ProximityReaderTrustDecision(
                state = ProximityReaderTrustState.Trusted, certificatePath = ProximityReaderCertificatePathState.Valid,
                displayName = text("reader"))))),
        useCases = emptyList(), applicationAuthorizations = emptyList())
    val selections get() = listOf(WalletDemoProximityDocumentSelection(0, text("credentialId"), setOf(element)))
    val submission get() = ProximitySubmission(listOf(ProximityDocumentSubmission(0, text("credentialId"), setOf(element))))
    private fun readerReview(kind: String): ProximityReview {
        fun statement(index: Int, name: String, trusted: Boolean) = ProximityReaderAuthentication(
            scope = ProximityReaderAuthenticationScope.WholeRequest, authenticationIndex = index, readerIndex = index,
            outcome = ProximityReaderAuthenticationOutcome.Valid(ProximityReaderTrustDecision(
                state = if (trusted) ProximityReaderTrustState.Trusted else ProximityReaderTrustState.ValidButUntrusted,
                certificatePath = if (trusted) ProximityReaderCertificatePathState.Valid else ProximityReaderCertificatePathState.UnknownAuthority,
                authorityName = if (trusted) "City reader CA" else null, displayName = name,
                reason = if (trusted) null else "This wallet does not recognize the reader’s certificate authority.")))
        return review.copy(readerAuthentication = when (kind) {
            "reader.unsigned" -> emptyList()
            "reader.untrusted" -> listOf(statement(0, text("reader"), false))
            "reader.mixed" -> listOf(statement(0, text("reader"), true), statement(1, "Visitor desk", false))
            else -> error("Unknown reader fixture: $kind")
        })
    }

    fun state(kind: String) = WalletDemoProximityUiState(active = true, selections = selections,
        sentResponses = if (kind == "delivery.previous" || kind == "delivery.both") 1 else 0,
        deliveryUncertain = kind == "delivery.uncertain" || kind == "delivery.both", sessionState = when (kind) {
        "permission" -> ProximityState.CheckingPrerequisites(permissionBlockedCapabilities)
        "review" -> ProximityState.ReviewRequired(review)
        "reader.mixed", "reader.untrusted", "reader.unsigned" -> ProximityState.ReviewRequired(readerReview(kind))
        "expired" -> ProximityState.Failed(ProximityError(category = ProximityErrorCategory.Policy, code = "prepared_sharing_expired",
            message = text("expiredMessage"), recovery = ProximityRecovery.StartNewSession))
        "receipt" -> ProximityState.Completed(exchanges = 1, declined = false)
        "delivery.previous" -> ProximityState.Completed(exchanges = 2, declined = true)
        "delivery.both", "delivery.uncertain" -> ProximityState.Failed(ProximityError(category = ProximityErrorCategory.Transport,
            code = "ble_send_failed", message = "The connection closed during the send.", recovery = ProximityRecovery.StartNewSession))
        else -> error("Unknown nearby visual state: $kind")
    })
}
