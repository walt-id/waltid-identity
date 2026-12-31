package id.walt.proximity.physical

import android.content.ComponentName
import id.walt.mdoc.proximity.mobile.AndroidBleProximityTransportFactory
import id.walt.mdoc.proximity.mobile.AndroidNfcHostPlatformAdapter
import id.walt.mobile.test.PhysicalDeviceTest
import id.walt.wallet2.mobile.proximity.ProximityAction
import id.walt.wallet2.mobile.proximity.ProximityActionResult
import id.walt.wallet2.mobile.proximity.ProximityActionType
import id.walt.wallet2.mobile.proximity.ProximityBleBearerPolicy
import id.walt.wallet2.mobile.proximity.ProximityBleConfiguration
import id.walt.wallet2.mobile.proximity.ProximityBleRoles
import id.walt.wallet2.mobile.proximity.ProximityConfiguration
import id.walt.wallet2.mobile.proximity.ProximityCoordinator
import id.walt.wallet2.mobile.proximity.ProximityDocumentSubmission
import id.walt.wallet2.mobile.proximity.ProximityElementReference
import id.walt.wallet2.mobile.proximity.ProximityEngagement
import id.walt.wallet2.mobile.proximity.ProximityEngagementMethod
import id.walt.wallet2.mobile.proximity.ProximityNfcHandover
import id.walt.wallet2.mobile.proximity.ProximityNfcRetrievalConfiguration
import id.walt.wallet2.mobile.proximity.ProximityRetrievalOptions
import id.walt.wallet2.mobile.proximity.ProximitySessionConfiguration
import id.walt.wallet2.mobile.proximity.ProximityState
import id.walt.wallet2.mobile.proximity.ProximitySubmission
import id.walt.wallet2.mobile.proximity.ProximityTransport
import id.walt.wallet2.mobile.proximity.legalActions
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Test

@PhysicalDeviceTest
class AndroidHolderPhysicalTest {
    @Test(timeout = 240_000)
    fun successDisconnectDuringReviewAndFreshRecovery() = HolderExchange.runHolderExchange(mobileReader = false)
}

@PhysicalDeviceTest
class MobileReaderHolderPhysicalTest {
    @Test(timeout = 240_000)
    fun syntheticDisclosure() = HolderExchange.runHolderExchange(mobileReader = true)
}

private object HolderExchange {
    fun runHolderExchange(mobileReader: Boolean) = runBlocking {
        val rounds = if (mobileReader) 1 else 3
        PhysicalRun("holder", mobileReader).use { run ->
            run.launch()
            val fixture = PhysicalCredentialFixture.create()
            val coordinator = ProximityCoordinator(fixture.wallet, AndroidBleProximityTransportFactory(run.context),
                AndroidNfcHostPlatformAdapter(run.context, ComponentName(run.context, PhysicalMdocService::class.java)) { run.activity })
            try {
                withTimeout(210.seconds) {
                    for (round in 1..rounds) {
                        val session = coordinator.start(configuration(run.configuration))
                        try {
                            val ready = withTimeout(30.seconds) { session.state.first {
                                if (it is ProximityState.CheckingPrerequisites && !it.capabilities.mayStart) {
                                    val capabilities = it.capabilities
                                    val unavailable = listOf(capabilities.nfcEngagement, capabilities.bluetoothLowEnergy,
                                        capabilities.nfcRetrieval).filter { route -> route.selected }
                                        .mapNotNull { route -> route.unavailable?.code }
                                    if (unavailable.isNotEmpty()) fail("Holder prerequisites: $unavailable")
                                }
                                if (it is ProximityState.Failed) fail("Holder engagement: ${it.error.code}")
                                it is ProximityState.EngagementReady
                            } }
                            val engagements = assertIs<ProximityState.EngagementReady>(ready).engagements
                            run.event("holder-ready-$round",
                                "qr" to (engagements.filterIsInstance<ProximityEngagement.Qr>().singleOrNull()?.payload ?: ""),
                                "root" to fixture.root.toHexString(), "wrongRoot" to fixture.untrustedRoot.toHexString())
                            val review = assertIs<ProximityState.ReviewRequired>(withTimeout(60.seconds) {
                                session.state.first {
                                    if (it is ProximityState.Failed) fail("Holder exchange: ${it.error.code}")
                                    it is ProximityState.ReviewRequired
                                }
                            }).review
                            assertEquals(setOf("given_name", "family_name"), review.documents.single().credentialOptions.single()
                                .requestedElements.map { it.elementIdentifier }.toSet())
                            val submission = ProximitySubmission(listOf(ProximityDocumentSubmission(0, "peer-mdl",
                                setOf("given_name", "family_name").map {
                                    ProximityElementReference(PhysicalCredentialFixture.NAMESPACE, it)
                                }.toSet())))
                            val route = assertNotNull(session.connectedRoute)
                            assertEquals(if (run.configuration.startsWith("nfc")) ProximityEngagementMethod.Nfc else ProximityEngagementMethod.Qr,
                                route.engagement)
                            assertEquals(if (run.configuration == "nfc-direct-disconnect") ProximityTransport.Nfc else ProximityTransport.BluetoothLowEnergy,
                                route.transport)
                            run.event("holder-review-$round", "engagement" to route.engagement.name, "transport" to route.transport.name,
                                "readerAuthentication" to review.readerAuthenticationSummary.name)
                            if (round == 2) {
                                withTimeout(15.seconds) { session.state.first { it is ProximityState.Failed || it is ProximityState.Cancelled } }
                                assertTrue(ProximityActionType.Approve !in session.state.value.legalActions)
                                assertTrue(session.dispatch(ProximityAction.Approve(review.reviewId, submission)) is ProximityActionResult.Rejected)
                                run.event("holder-rejected-$round", "disclosed" to "false", "approvalRejected" to "true")
                            } else {
                                run.input("approve-$round")
                                assertEquals(ProximityActionResult.Accepted, session.dispatch(ProximityAction.Approve(review.reviewId, submission)))
                                val completed = assertIs<ProximityState.Completed>(withTimeout(30.seconds) {
                                    session.state.first { it is ProximityState.Completed || it is ProximityState.Failed }
                                })
                                assertEquals(submission, assertNotNull(completed.receipt).submission)
                                run.event("holder-completed-$round", "approvedFieldCount" to "2")
                            }
                        } finally { session.close() }
                    }
                    run.event("holder-passed", "rounds" to rounds.toString())
                }
            } finally { fixture.runtime.close() }
        }
    }

    private fun configuration(name: String): ProximityConfiguration {
        val ble = ProximityBleConfiguration(
            roles = if (name.endsWith("peripheral")) ProximityBleRoles.PeripheralServer else ProximityBleRoles.CentralClient,
            bearerPolicy = if (name.startsWith("ble-l2cap")) ProximityBleBearerPolicy.PreferL2cap else ProximityBleBearerPolicy.GattOnly)
        return ProximityConfiguration(session = if (name.startsWith("nfc")) {
            ProximitySessionConfiguration.ConventionalNfc(
                handover = if (name.startsWith("nfc-negotiated-")) ProximityNfcHandover.Negotiated else ProximityNfcHandover.Static,
                retrieval = if (name == "nfc-direct-disconnect") ProximityRetrievalOptions(bluetoothLowEnergy = null,
                    nfc = ProximityNfcRetrievalConfiguration(255, 256)) else ProximityRetrievalOptions(bluetoothLowEnergy = ble))
        } else ProximitySessionConfiguration.Qr(ProximityRetrievalOptions(bluetoothLowEnergy = ble)))
    }
}
