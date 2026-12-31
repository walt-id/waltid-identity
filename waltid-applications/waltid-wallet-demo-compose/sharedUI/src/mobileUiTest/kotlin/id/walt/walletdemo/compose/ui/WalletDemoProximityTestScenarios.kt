package id.walt.walletdemo.compose.ui

import id.walt.wallet2.mobile.proximity.ProximityUnsatisfiedDocument
import id.walt.wallet2.mobile.proximity.ProximityUnsatisfiedRequest
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ComposeUiTest
import id.walt.walletdemo.compose.logic.WalletDemoCredentialStatuses
import id.walt.walletdemo.compose.ui.components.CredentialStatusUiContext
import id.walt.walletdemo.compose.ui.components.LocalCredentialStatusUi

import id.walt.wallet2.mobile.proximity.ProximityReaderTrustDecision
import id.walt.wallet2.mobile.proximity.ProximityReaderAuthenticationOutcome
import id.walt.wallet2.mobile.proximity.ProximityReviewId
import id.walt.wallet2.mobile.proximity.ProximityRecovery
import id.walt.wallet2.mobile.proximity.ProximityRuntimeObservation
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import id.walt.wallet2.mobile.proximity.ProximityEngagementMethod
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runComposeUiTest
import id.walt.wallet2.mobile.proximity.ProximityCredentialOption
import id.walt.wallet2.mobile.proximity.ProximityCapabilities
import id.walt.wallet2.mobile.proximity.ProximityDeviceAuthenticationMethod
import id.walt.wallet2.mobile.proximity.ProximityDocumentReview
import id.walt.wallet2.mobile.proximity.ProximityElementReference
import id.walt.wallet2.mobile.proximity.ProximityEngagement
import id.walt.wallet2.mobile.proximity.ProximityError
import id.walt.wallet2.mobile.proximity.ProximityErrorCategory
import id.walt.wallet2.mobile.proximity.ProximityHostActionResult
import id.walt.wallet2.mobile.proximity.ProximityReaderAuthentication
import id.walt.wallet2.mobile.proximity.ProximityReaderAuthenticationScope
import id.walt.wallet2.mobile.proximity.ProximityReaderCertificatePathState
import id.walt.wallet2.mobile.proximity.ProximityReaderRevocationState
import id.walt.wallet2.mobile.proximity.ProximityReaderTrustState
import id.walt.wallet2.mobile.proximity.ProximityRequestedElement
import id.walt.wallet2.mobile.proximity.ProximityProfile
import id.walt.wallet2.mobile.proximity.ProximityRemediationAction
import id.walt.wallet2.mobile.proximity.ProximityApplicationAuthorization
import id.walt.wallet2.mobile.proximity.ProximityApplicationAuthorizationDetail
import id.walt.wallet2.mobile.proximity.ProximityDeviceSignedElement
import id.walt.wallet2.mobile.proximity.ProximityReview
import id.walt.wallet2.mobile.proximity.ProximityRicalState
import id.walt.wallet2.mobile.proximity.ProximitySessionConfiguration
import id.walt.wallet2.mobile.proximity.ProximityState
import id.walt.wallet2.mobile.proximity.ProximityTransportCapability
import id.walt.walletdemo.compose.logic.ClaimGroup
import id.walt.walletdemo.compose.logic.ClaimItem
import id.walt.walletdemo.compose.logic.ClaimItemPath
import id.walt.walletdemo.compose.logic.CredentialContent
import id.walt.walletdemo.compose.logic.CredentialDetails
import id.walt.walletdemo.compose.logic.CredentialSummary
import id.walt.walletdemo.compose.logic.DisplayValue
import id.walt.walletdemo.compose.logic.WalletDemoProximityDocumentSelection
import id.walt.walletdemo.compose.logic.WalletDemoProximityHostActionExecutor
import id.walt.walletdemo.compose.logic.WalletDemoProximityUiState
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.uuid.Uuid

@OptIn(ExperimentalTestApi::class)
class WalletDemoProximityTestScenarios {
    fun unmatchedRequestShowsContextAndPagesLargeRequestsWithoutConsent(
        runUiTest: (suspend ComposeUiTest.() -> Unit) -> Unit = { block -> runComposeUiTest(block = block) },
        capture: ComposeUiTest.(String) -> Unit = {},
    ) = runUiTest {
        val summary = ProximityUnsatisfiedRequest(listOf(
            ProximityUnsatisfiedDocument(0, "org.example.photoid", listOf(
                ProximityRequestedElement("org.example.identity", "portrait", true),
            )),
        ))
        val terminal = mutableStateOf(ProximityState.NoData(2, summary))
        setProximityContent {
            WalletDemoProximityScreen(
                state = WalletDemoProximityUiState(active = true, sessionState = terminal.value),
                credentialDetailsById = emptyMap(), hostActions = hostActions,
                onSelectCredential = { _, _ -> }, onToggleElement = { _, _ -> }, onContinueAfterResponseChange = {},
                onApprove = { _, _ -> error("No-match cannot offer approval") }, onDecline = {}, onRetry = {},
                onRemediate = { _, _ -> }, onCancel = {}, onDismiss = {}, onRestart = {},
            )
        }
        onNodeWithText("Request could not be satisfied").assertIsDisplayed()
        onNodeWithText("Portrait").performScrollTo().assertIsDisplayed()
        onNodeWithText("org.example.identity").assertIsDisplayed()
        onNodeWithText("Reader intends to retain this data").performScrollTo().assertIsDisplayed()
        onAllNodesWithTag(WalletUiTestTags.ProximityReview).assertCountEquals(0)
        onNodeWithText("No credential data was shared for this request.").assertIsDisplayed()
        capture("nearby-unmatched-request")
        val evidenceCases = listOf(
            "N1" to listOf(ProximityUnsatisfiedDocument(0, "unknown.document", listOf(
                ProximityRequestedElement("org.iso.18013.5.1", "given_name", false)))),
            "N2" to listOf(ProximityUnsatisfiedDocument(0, "org.iso.18013.5.1.mDL", listOf(
                ProximityRequestedElement("unknown.namespace", "given_name", false)))),
            "N3" to listOf(
                ProximityUnsatisfiedDocument(0, "org.iso.18013.5.1.mDL", listOf(
                    ProximityRequestedElement("org.iso.18013.5.1", "given_name", false),
                    ProximityRequestedElement("org.iso.18013.5.1", "family_name", false))),
                ProximityUnsatisfiedDocument(1, "missing.document", listOf(
                    ProximityRequestedElement("namespace", "name", false)))),
            "N4" to listOf(
                ProximityUnsatisfiedDocument(0, "missing.document", listOf(
                    ProximityRequestedElement("first.namespace", "名", true),
                    ProximityRequestedElement("first.namespace", "age", true))),
                ProximityUnsatisfiedDocument(1, "missing.document", listOf(
                    ProximityRequestedElement("second.namespace", "portrait", false),
                    ProximityRequestedElement("third.namespace", "address", false)))),
        )
        for ((caseId, documents) in evidenceCases) {
            runOnIdle { terminal.value = ProximityState.NoData(2,
                ProximityUnsatisfiedRequest(documents)) }
            onNodeWithText("Request could not be satisfied").performScrollTo().assertIsDisplayed()
            onAllNodesWithText(documents.first().docType).assertCountEquals(documents.size.takeIf { caseId == "N4" } ?: 1)
            onAllNodesWithTag(WalletUiTestTags.ProximityReview).assertCountEquals(0)
            capture(caseId)
        }
        runOnIdle {
            terminal.value = ProximityState.NoData(3, ProximityUnsatisfiedRequest((0..5).map { index ->
                ProximityUnsatisfiedDocument(index, "document-$index", (0..20).map { field ->
                    ProximityRequestedElement("namespace", "field_$field", false)
                })
            }))
        }
        onAllNodesWithText("Field 20").assertCountEquals(0)
        onAllNodesWithText("document-5").assertCountEquals(0)
        capture("nearby-unmatched-large-initial")
        onNodeWithText("Show more requested documents").performScrollToContent(this).performClick()
        onNodeWithText("document-5").performScrollToContent(this).assertIsDisplayed()
        onAllNodesWithText("Show more requested fields")[0].performScrollToContent(this).performClick()
        onAllNodesWithText("Field 20").assertCountEquals(1)
        onAllNodesWithText("Field 20")[0].performScrollToContent(this).assertIsDisplayed()
        capture("nearby-unmatched-large-expanded")
    }

    fun userFixedPermissionShowsSettingsWithoutChangingTheSdkAction() = runComposeUiTest {
        var remediated: ProximityRemediationAction? = null
        setProximityContent {
            WalletDemoProximityScreen(
                state = WalletDemoProximityUiState(
                    active = true,
                    sessionState = ProximityState.CheckingPrerequisites(permissionBlockedCapabilities),
                ),
                credentialDetailsById = emptyMap(),
                hostActions = hostActions,
                hostActionForDisplay = { action ->
                    if (action == ProximityRemediationAction.RequestBluetoothPermission) {
                        ProximityRemediationAction.OpenApplicationSettings
                    } else {
                        action
                    }
                },
                onSelectCredential = { _, _ -> },
                onToggleElement = { _, _ -> },
                onContinueAfterResponseChange = {},
                onApprove = { _, _ -> },
                onDecline = {},
                onRetry = {},
                onRemediate = { action, _ -> remediated = action },
                onCancel = {},
                onDismiss = {},
                onRestart = {},
            )
        }

        onNode(hasText("Open app settings") and hasClickAction()).assertIsDisplayed().performClick()
        assertEquals(ProximityRemediationAction.RequestBluetoothPermission, remediated)
    }

    fun connectingHidesEngagementChoicesAndQrCode() = runComposeUiTest {
        setProximityContent {
            WalletDemoProximityScreen(
                state = WalletDemoProximityUiState(
                    active = true,
                    sessionState = ProximityState.Connecting(
                        listOf(
                            ProximityEngagement.Qr("mdoc:" + "A7v9kQ2_x-".repeat(120)),
                            ProximityEngagement.Nfc,
                        )
                    ),
                ),
                credentialDetailsById = emptyMap(),
                hostActions = hostActions,
                onSelectCredential = { _, _ -> },
                onToggleElement = { _, _ -> },
                onContinueAfterResponseChange = {},
                onApprove = { _, _ -> },
                onDecline = {},
                onRetry = {},
                onRemediate = { _, _ -> },
                onCancel = {},
                onDismiss = {},
                onRestart = {},
            )
        }

        onNodeWithTag(WalletUiTestTags.ProximityScreen).assertIsDisplayed()
        onAllNodesWithTag(WalletUiTestTags.ProximityQr).assertCountEquals(0)
        onAllNodesWithText("Connection settings").assertCountEquals(0)
        onNodeWithText("Reader detected").assertIsDisplayed()
    }

    fun nfcOnlyEngagementShowsHoldGuidanceWithoutInventingAQrCode(requiresUserAction: Boolean = false) = runComposeUiTest {
        val state = mutableStateOf(WalletDemoProximityUiState(
            active = true,
            sessionState = ProximityState.EngagementReady(listOf(ProximityEngagement.Nfc)),
            nfcRequiresUserAction = requiresUserAction,
        ))
        setProximityContent {
            WalletDemoProximityScreen(
                state = state.value,
                credentialDetailsById = emptyMap(),
                hostActions = hostActions,
                onSelectCredential = { _, _ -> },
                onToggleElement = { _, _ -> },
                onContinueAfterResponseChange = {},
                onApprove = { _, _ -> },
                onDecline = {},
                onRetry = {},
                onRemediate = { _, _ -> },
                onCancel = {},
                onDismiss = {},
                onRestart = {},
                onShowEngagement = { state.value = state.value.copy(preferredEngagement = it) },
            )
        }

        if (requiresUserAction) {
            onNodeWithTag("proximity-show-Nfc").assertIsDisplayed().performClick()
            assertEquals(ProximityEngagementMethod.Nfc, state.value.preferredEngagement)
        }
        onNodeWithText("Hold near the reader").assertIsDisplayed()
        onNodeWithText("Keep your phone near the reader while it connects.").assertIsDisplayed()
        onAllNodesWithTag(WalletUiTestTags.ProximityQr).assertCountEquals(0)
    }

    fun guidedChoicesRemainUsableWithLargeTextAndDoNotShowRadios() = runComposeUiTest {
        val state = mutableStateOf(WalletDemoProximityUiState(active = true,
            sessionState = ProximityState.EngagementReady(listOf(
                ProximityEngagement.Nfc,
                ProximityEngagement.Qr("mdoc:" + "A7v9kQ2_x-".repeat(120)),
            ))))
        setProximityContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 2f)) {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    WalletDemoProximityScreen(state.value, emptyMap(), hostActions,
                        onSelectCredential = { _, _ -> }, onToggleElement = { _, _ -> },
                        onContinueAfterResponseChange = {}, onApprove = { _, _ -> }, onDecline = {}, onRetry = {},
                        onRemediate = { _, _ -> }, onCancel = {}, onDismiss = {}, onRestart = {},
                        onShowEngagement = { state.value = state.value.copy(preferredEngagement = it) })
                }
            }
        }
        onNodeWithText("Show QR code").performScrollTo().assertIsDisplayed()
        onAllNodesWithTag(WalletUiTestTags.ProximityQr).assertCountEquals(0)
        onAllNodesWithText("Bluetooth").assertCountEquals(0)
        onAllNodesWithText("Wi-Fi Aware").assertCountEquals(0)
        onNodeWithTag("proximity-show-Qr").performScrollTo().assertIsDisplayed().performClick()
        onNodeWithTag(WalletUiTestTags.ProximityQr).performScrollTo().assertIsDisplayed()
        onNodeWithText("Hold near the reader instead").performScrollTo().performClick()
        onNodeWithText("Hold near the reader").performScrollTo().assertIsDisplayed()
        onAllNodesWithTag(WalletUiTestTags.ProximityQr).assertCountEquals(0)
        assertEquals(ProximityEngagementMethod.Nfc, state.value.displayedEngagement)
    }

    fun completedPresentationShowsDoneAndNoConnectionControls() = runComposeUiTest {
        val sessionState = mutableStateOf<ProximityState>(ProximityState.Completed(1, false))
        setProximityContent {
            MaterialTheme {
                WalletDemoProximityScreen(WalletDemoProximityUiState(active = true,
                    sessionState = sessionState.value), emptyMap(), hostActions,
                    onSelectCredential = { _, _ -> }, onToggleElement = { _, _ -> },
                    onContinueAfterResponseChange = {}, onApprove = { _, _ -> }, onDecline = {}, onRetry = {},
                    onRemediate = { _, _ -> }, onCancel = {}, onDismiss = {}, onRestart = {})
            }
        }
        onNodeWithText("Presentation complete").assertIsDisplayed()
        onNodeWithTag(WalletUiTestTags.ProximityDone).assertIsDisplayed()
        onAllNodesWithText("Connection settings").assertCountEquals(0)
        onAllNodesWithTag("proximity-show-Qr").assertCountEquals(0)
        onAllNodesWithTag(WalletUiTestTags.ProximityQr).assertCountEquals(0)
        runOnIdle { sessionState.value = ProximityState.NoData(2, ProximityUnsatisfiedRequest(listOf(
            ProximityUnsatisfiedDocument(0, "org.example.photoid", listOf(
                ProximityRequestedElement("org.example.identity", "portrait", true),
            )),
        ))) }
        onNodeWithText("Request could not be satisfied").assertIsDisplayed()
        onNodeWithText("No credential data was shared for this request.").assertIsDisplayed()
        onAllNodesWithText("Presentation complete").assertCountEquals(0)
        onNodeWithTag(WalletUiTestTags.ProximityDone).assertIsDisplayed()
    }

    fun reviewSeparatesReaderTrustAndSendsOnlyExplicitHolderActions() = runComposeUiTest {
        var toggled: ProximityElementReference? = null
        var approved = false
        var declined = false
        var cancelled = false
        var continued = false
        val authorization = ProximityApplicationAuthorization(
            profileId = "example", displayTitle = "Membership",
            details = listOf(ProximityApplicationAuthorizationDetail("level", "Level", "Gold")),
            compatibleCredentialIds = setOf("credential-1"),
            resultBindingDigestBase64Url = "A".repeat(43),
            deviceSignedElements = listOf(ProximityDeviceSignedElement("credential-1", "membership", "level", "ZEdvbGQ")),
        )
        val review = proximityReview().copy(applicationAuthorizations = listOf(authorization))
        val element = ProximityElementReference(namespace, "portrait")
        setProximityContent {
            WalletDemoProximityScreen(
                state = WalletDemoProximityUiState(
                    active = true,
                    sessionState = ProximityState.ReviewRequired(review),
                    selections = listOf(
                        WalletDemoProximityDocumentSelection(
                            requestIndex = 0,
                            credentialId = "credential-1",
                            disclosedElements = setOf(element),
                        ),
                        WalletDemoProximityDocumentSelection(
                            requestIndex = 1,
                            credentialId = "proof-credential",
                            disclosedElements = setOf(
                                ProximityElementReference(proofNamespace, "eligible")
                            ),
                        ),
                    ),
                ),
                credentialDetailsById = proximityCredentialDetails,
                credentialSummaries = proximityCredentialSummaries,
                hostActions = hostActions,
                onSelectCredential = { _, _ -> },
                onToggleElement = { _, selected -> toggled = selected },
                onContinueAfterResponseChange = { continued = it },
                onApprove = { _, _ -> approved = true },
                onDecline = { declined = true },
                onRetry = {},
                onRemediate = { _, _ -> },
                onCancel = { cancelled = true },
                onDismiss = {},
                onRestart = {},
            )
        }

        onNodeWithTag(WalletUiTestTags.ProximityReview).assertIsDisplayed()
        onAllNodesWithTag(WalletUiTestTags.ProximityReaderDetails).assertCountEquals(0)
        onNodeWithText("Multiple reader identities").assertIsDisplayed()
        onAllNodesWithText("Authentication missing for part of the request").assertCountEquals(0)
        onNodeWithText("Valid but untrusted").assertIsDisplayed()
        onNodeWithTag(WalletUiTestTags.ProximityReaderDetailsToggle).performClick()
        onNodeWithTag(WalletUiTestTags.ProximityReaderDetails).assertIsDisplayed()
        onAllNodesWithText("Valid")[0].performScrollTo().assertIsDisplayed()
        onAllNodesWithText("Valid but untrusted").assertCountEquals(2)
        onNodeWithText("Whole request").performScrollTo().assertIsDisplayed()
        onNodeWithText("Example reader").performScrollTo().assertIsDisplayed()
        onNodeWithText("Document reader").performScrollTo().assertIsDisplayed()
        onNodeWithText("Reader authority: Shared authority").performScrollTo().assertIsDisplayed()
        onNodeWithText("Signing certificate 2 in this request").performScrollTo().assertIsDisplayed()
        onNodeWithText("Document: Mobile Driving Licence").performScrollTo().assertIsDisplayed()
        onAllNodesWithText("Matched authority")[0].performScrollTo().assertIsDisplayed()
        onAllNodesWithText("Good")[0].performScrollTo().assertIsDisplayed()
        onNodeWithText("A valid signature does not by itself make this reader trusted.")
            .performScrollTo()
            .assertIsDisplayed()
        onNodeWithText("The reader’s retention intent varies by field.").performScrollTo().assertIsDisplayed()
        onNodeWithTag(WalletUiTestTags.proximityCredential(0, "credential-1")).performScrollTo().assertIsDisplayed()
        onNodeWithText("Portrait").performScrollTo().assertIsDisplayed()
        onNodeWithText("Portrait available").performScrollTo().assertIsDisplayed()
        onNodeWithTag(WalletUiTestTags.proximityCredential(1, "proof-credential")).performScrollTo().assertIsDisplayed()
        onNodeWithText("Gold").performScrollTo().assertIsDisplayed()
        onNodeWithText("membership / level").performScrollTo().assertIsDisplayed()
        onAllNodesWithText("ZEdvbGQ").assertCountEquals(0)
        onNodeWithText("Encoded value (CBOR, Base64URL)").performScrollToContent(this).assertIsDisplayed().performClick()
        onNodeWithText("ZEdvbGQ").performScrollToContent(this).assertIsDisplayed()
        onNodeWithText("Share").assertIsDisplayed()
        onNodeWithText("Cancel").assertIsDisplayed()
        onNodeWithText("Decline").assertIsDisplayed()

        onNodeWithTag(WalletUiTestTags.proximityElement(0, namespace, "portrait"))
            .performScrollToContent(this)
            .performClick()
        assertEquals(element, toggled)

        onNodeWithTag(WalletUiTestTags.ProximityContinueAfterResponse)
            .performScrollToContent(this)
            .performClick()
        onNodeWithTag(WalletUiTestTags.ProximityApprove)
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()
        onNodeWithTag(WalletUiTestTags.ProximityDecline).assertIsDisplayed().performClick()
        onNodeWithTag(WalletUiTestTags.ProximityCancel).assertIsDisplayed().performClick()
        assertTrue(approved)
        assertTrue(declined)
        assertTrue(cancelled)
        assertTrue(continued)
    }

    fun replacementReviewAndCancellationRemoveStaleConsentFromTheScreen() = runComposeUiTest {
        val first = proximityReview()
        val state = mutableStateOf(WalletDemoProximityUiState(active = true,
            sessionState = ProximityState.ReviewRequired(first)))
        var cancelled = false
        setProximityContent {
            WalletDemoProximityScreen(state.value, proximityCredentialDetails, hostActions,
                credentialSummaries = proximityCredentialSummaries,
                onSelectCredential = { _, _ -> }, onToggleElement = { _, _ -> },
                onContinueAfterResponseChange = {}, onApprove = { _, _ -> }, onDecline = {}, onRetry = {},
                onRemediate = { _, _ -> }, onCancel = { cancelled = true }, onDismiss = {}, onRestart = {})
        }
        onNodeWithTag(WalletUiTestTags.ProximityReview).assertIsDisplayed()
        onNodeWithText("Mobile Driving Licence").performScrollTo().assertIsDisplayed()
        val replacement = first.copy(reviewId = ProximityReviewId(Uuid.random().toString()), exchange = 2,
            documents = listOf(first.documents[1]), readerAuthentication = emptyList())
        runOnIdle { state.value = state.value.copy(sessionState = ProximityState.ReviewRequired(replacement)) }
        onAllNodesWithText("Mobile Driving Licence").assertCountEquals(0)
        onAllNodesWithText("Portrait").assertCountEquals(0)
        onNodeWithText("Proof of eligibility").performScrollTo().assertIsDisplayed()
        onNodeWithTag(WalletUiTestTags.ProximityCancel).assertIsDisplayed().performClick()
        assertTrue(cancelled)
        runOnIdle { state.value = state.value.copy(sessionState = ProximityState.Cancelled) }
        onNodeWithText("Presentation cancelled").assertIsDisplayed()
        onAllNodesWithTag(WalletUiTestTags.ProximityReview).assertCountEquals(0)
        onAllNodesWithText("Proof of eligibility").assertCountEquals(0)
        onAllNodesWithTag(WalletUiTestTags.ProximityApprove).assertCountEquals(0)
        onNodeWithTag(WalletUiTestTags.ProximityDone).assertIsDisplayed()

        runOnIdle { state.value = state.value.copy(sentResponses = 1) }
        onNodeWithText("Stopped waiting").assertIsDisplayed()
        onNodeWithText("The reader may already have received your data.").assertIsDisplayed()
        onNodeWithText("Your wallet sent 1 earlier response in this session.").assertIsDisplayed()
        onAllNodesWithText("Presentation cancelled").assertCountEquals(0)

        runOnIdle { state.value = state.value.copy(deliveryUncertain = true) }
        onNodeWithText("Delivery uncertain").assertIsDisplayed()
        onAllNodesWithText("Stopped waiting").assertCountEquals(0)
    }

    fun reviewDoesNotInventAnIdentityForAnUnsignedReader() = runComposeUiTest {
        val review = proximityReview().copy(
            readerAuthentication = listOf(
                ProximityReaderAuthentication(
            scope = ProximityReaderAuthenticationScope.Document(0),
            outcome = ProximityReaderAuthenticationOutcome.Absent,
        )
            )
        )
        setProximityContent {
            WalletDemoProximityScreen(
                state = WalletDemoProximityUiState(
                    active = true,
                    sessionState = ProximityState.ReviewRequired(review),
                    selections = emptyList(),
                ),
                credentialDetailsById = emptyMap(),
                hostActions = hostActions,
                onSelectCredential = { _, _ -> },
                onToggleElement = { _, _ -> },
                onContinueAfterResponseChange = {},
                onApprove = { _, _ -> },
                onDecline = {},
                onRetry = {},
                onRemediate = { _, _ -> },
                onCancel = {},
                onDismiss = {},
                onRestart = {},
            )
        }

        onNodeWithTag(WalletUiTestTags.ProximityReaderSection).assertIsDisplayed()
        onNodeWithText("Reader identity unavailable").assertIsDisplayed()
        onNodeWithText("This request was not signed by the reader.").assertDoesNotExist()
        onNodeWithTag(WalletUiTestTags.ProximityReaderDetailsToggle).performClick()
        onNodeWithText("This request was not signed by the reader.").performScrollTo().assertIsDisplayed()
        onNodeWithText("Driving licence").performScrollTo().assertIsDisplayed()
    }
}

private val hostActions = WalletDemoProximityHostActionExecutor {
    ProximityHostActionResult.Completed

}

internal val permissionBlockedCapabilities = ProximityCapabilities(
    session = ProximitySessionConfiguration.Qr(),
    profile = ProximityProfile.Iso180135Edition2Dis2026,
    qrEngagement = ProximityTransportCapability(
        implemented = true,
        profilePermitted = true,
        selected = true,
        runtime = ProximityRuntimeObservation.Available,
    ),
    nfcEngagement = availableUnselectedCapability(),
    bluetoothLowEnergy = ProximityTransportCapability(
        implemented = true,
        profilePermitted = true,
        selected = true,
        runtime = ProximityRuntimeObservation.Unavailable(ProximityError(
            category = ProximityErrorCategory.Capability,
            code = "bluetooth_permission_required",
            message = "Bluetooth permission is required",
            recovery = ProximityRecovery.RetryPrerequisites,
        ), listOf(ProximityRemediationAction.RequestBluetoothPermission)),
    ),
    nfcRetrieval = availableUnselectedCapability(),
    nfcV2Retrieval = availableUnselectedCapability(),
    wifiAwareRetrieval = availableUnselectedCapability(),
)

private fun availableUnselectedCapability() = ProximityTransportCapability(
        implemented = true,
        profilePermitted = true,
        selected = false,
        runtime = ProximityRuntimeObservation.Available,
    )

private const val namespace = "org.iso.18013.5.1"
private const val proofNamespace = "org.waltid.example.proof"

private val proximityCredentialDetails = listOf(
    CredentialDetails(
        summary = CredentialSummary(
            id = "credential-1",
            format = "mso_mdoc",
            issuer = "Example issuer",
            label = "Mobile Driving Licence",
        ),
        groups = listOf(
            ClaimGroup(
                id = "transaction:0",
                title = "Personal details",
                items = listOf(
                    ClaimItem(
                        path = ClaimItemPath.topLevel("$namespace.portrait"),
                        pathComponents = listOf(namespace, "portrait"),
                        label = "Portrait",
                        value = DisplayValue.DecodedText("Portrait available"),
                    )
                ),
            )
        ),
    ),
    CredentialDetails(
        summary = CredentialSummary(
            id = "proof-credential",
            format = "mso_mdoc",
            issuer = "Example issuer",
            label = "Proof of eligibility",
        ),
        groups = listOf(
            ClaimGroup(
                id = "transaction:0",
                title = "Credential data",
                items = listOf(
                    ClaimItem(
                        path = ClaimItemPath.topLevel("$proofNamespace.eligible"),
                        pathComponents = listOf(proofNamespace, "eligible"),
                        label = "Eligible",
                        value = DisplayValue.BooleanValue(true),
                    )
                ),
            )
        ),
    ),
).associateBy { details -> details.summary.id }

private val proximityCredentialSummaries = proximityCredentialDetails.values.map { details ->
    details.summary.copy(content = CredentialContent.Inventory("{}"))
}

private fun proximityReview(): ProximityReview = ProximityReview(
    reviewId = ProximityReviewId(Uuid.random().toString()),
    exchange = 1,
    documents = listOf(
        ProximityDocumentReview(
            requestIndex = 0,
            docType = "org.iso.18013.5.1.mDL",
            credentialOptions = listOf(
                ProximityCredentialOption(
                    credentialId = "credential-1",
                    label = "Driving licence",
                    issuer = "Example issuer",
                    validUntil = Instant.DISTANT_FUTURE,
                    deviceAuthentication = ProximityDeviceAuthenticationMethod.Signature,
                    requestedElements = listOf(
                        ProximityRequestedElement(
                            namespace = namespace,
                            elementIdentifier = "portrait",
                            intentToRetain = true,
                        )
                    ),
                )
            ),
        ),
        ProximityDocumentReview(
            requestIndex = 1,
            docType = proofNamespace,
            credentialOptions = listOf(
                ProximityCredentialOption(
                    credentialId = "proof-credential",
                    label = "Proof of eligibility",
                    issuer = "Example issuer",
                    validUntil = Instant.DISTANT_FUTURE,
                    deviceAuthentication = ProximityDeviceAuthenticationMethod.Signature,
                    requestedElements = listOf(
                        ProximityRequestedElement(
                            namespace = proofNamespace,
                            elementIdentifier = "eligible",
                            intentToRetain = false,
                        )
                    ),
                )
            ),
        ),
    ),
    readerAuthentication = listOf(
        ProximityReaderAuthentication(
            scope = ProximityReaderAuthenticationScope.Document(1),
            outcome = ProximityReaderAuthenticationOutcome.Absent,
        ),
        ProximityReaderAuthentication(
            scope = ProximityReaderAuthenticationScope.WholeRequest,
            readerIndex = 0,
            outcome = ProximityReaderAuthenticationOutcome.Valid(ProximityReaderTrustDecision(
                state = ProximityReaderTrustState.ValidButUntrusted,
                certificatePath = ProximityReaderCertificatePathState.Valid,
                revocation = ProximityReaderRevocationState.Good,
                rical = ProximityRicalState.Matched,
                displayName = "Example reader",
                reason = "No reader trust policy is configured",
            )),
        ),
        ProximityReaderAuthentication(
            scope = ProximityReaderAuthenticationScope.Document(0),
            readerIndex = 1,
            outcome = ProximityReaderAuthenticationOutcome.Valid(ProximityReaderTrustDecision(
                state = ProximityReaderTrustState.Trusted,
                certificatePath = ProximityReaderCertificatePathState.Valid,
                revocation = ProximityReaderRevocationState.Good,
                rical = ProximityRicalState.Matched,
                displayName = "Document reader",
                authorityName = "Shared authority",
            )),
        ),
    ),
    useCases = emptyList(),
    applicationAuthorizations = emptyList(),
)

@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.setProximityContent(content: @Composable () -> Unit) {
    setContent {
        val statuses = WalletDemoCredentialStatuses(proximityCredentialDetails.keys.associateWith {
            WalletVisualFixtures.credentialStatus("not_provided")
        })
        WalletDemoTheme {
            Surface(modifier = Modifier.fillMaxSize()) {
                CompositionLocalProvider(LocalCredentialStatusUi provides CredentialStatusUiContext(statuses)) { content() }
            }
        }
    }
}
