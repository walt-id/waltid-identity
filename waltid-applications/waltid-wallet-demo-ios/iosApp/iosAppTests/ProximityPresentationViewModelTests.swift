import Foundation
import SwiftUI
import UIKit
import XCTest
import WalletDemoSharingUI
import ZXingCpp
@testable import iosApp
import WalletDemoIdentityDocumentSupport
@testable import WalletSDK
@preconcurrency import WalletCore

final class ProximityPresentationViewModelTests: XCTestCase {
    func testReaderCertificateNameCanBeDisplayedWithoutGrantingReaderTrust() async throws {
        let config = try WalletSDK.ProximityConfiguration().displayingReaderName()
        let evaluator = try XCTUnwrap(config.readerTrustEvaluator)
        let decision = try await evaluator.evaluate(.init(scope: .wholeRequest,
            certificateChainDER: [ProximityCRLFixtures.profileReader, ProximityCRLFixtures.issuerWithoutCdp]))
        let signature = WalletSDK.ProximityReaderAuthentication(scope: .wholeRequest, outcome: .valid(decision),
            authenticationIndex: 0, readerIndex: 0)
        XCTAssertEqual(signature.suppliedReaderName, "Swift profile reader")
        XCTAssertEqual(signature.trust, .validButUntrusted)
        XCTAssertNil(signature.displayName)
        XCTAssertNil(signature.authorityName)
    }

    @MainActor
    func testClosingDuringAnUnconfirmedSendKeepsTheWarningUntilAcknowledged() async throws {
        let session = FakeProximitySession(delivery: .init(receipts: [], unconfirmedExchange: 1))
        let client = FakeProximityWalletClient(session: session)
        let model = ProximityPresentationViewModel(client: client, hostActions: FakeProximityHostActionExecutor())
        model.start()
        try await chooseConnectionAndWaitForStart(model, client: client, count: 1)
        await session.emit(.sendingResponse(exchange: 1))
        try await waitUntil { model.sessionState == .sendingResponse(exchange: 1) }
        model.requestClose()
        try await waitUntil { model.isTerminal }
        XCTAssertTrue(model.deliveryUncertain)
        XCTAssertTrue(model.active)
        model.requestClose()
        try await waitUntil { !model.active }
    }

    @MainActor
    func testClosingAfterHandoffExplainsThatTheReaderMayHaveReceivedTheData() async throws {
        let review = combinedProximityReview()
        let receipt = WalletSDK.ProximitySharingReceipt(review: review, submission: try fixtureSubmission(review),
            approvalTiming: .duringConnection, completedAt: Date())
        let session = FakeProximitySession(delivery: .init(receipts: [receipt], unconfirmedExchange: nil))
        let client = FakeProximityWalletClient(session: session)
        let model = ProximityPresentationViewModel(client: client, hostActions: FakeProximityHostActionExecutor())
        model.start()
        try await chooseConnectionAndWaitForStart(model, client: client, count: 1)
        await session.emit(.sendingResponse(exchange: 1))
        try await waitUntil { model.sessionState == .sendingResponse(exchange: 1) }
        model.requestClose()
        try await waitUntil { model.sessionState == .cancelled }
        XCTAssertFalse(model.deliveryUncertain)
        XCTAssertEqual(model.sentResponses, 1)
        let content = ProximityTerminalContent.cancelled(sentResponses: model.sentResponses)
        XCTAssertEqual(content.title, "Stopped waiting")
        XCTAssertEqual(content.message, "The reader may already have received your data.")
        model.requestClose()
        try await waitUntil { !model.active }
    }

    @MainActor
    func testOneCloseCancelsOnceAndKeepsTaskVisibleUntilCleanup() async throws {
        let session = FakeProximitySession(suspendClose: true)
        let client = FakeProximityWalletClient(session: session)
        let model = ProximityPresentationViewModel(client: client, hostActions: FakeProximityHostActionExecutor())
        model.start()
        try await chooseConnectionAndWaitForStart(model, client: client, count: 1)
        await session.emit(.engagementReady([.qr(payload: "mdoc:test")]))
        try await waitUntil { model.qrPayload == "mdoc:test" }
        XCTAssertTrue(model.canChangeConnectionOptions)
        model.requestClose()
        model.requestClose()
        try await waitUntilAsync { await session.closeCount == 1 }
        let actions = await session.actions
        XCTAssertEqual(actions.count, 1)
        guard case .cancel = try XCTUnwrap(actions.first) else { return XCTFail("Close must dispatch cancellation") }
        XCTAssertTrue(model.active)
        XCTAssertTrue(model.closing)
        XCTAssertFalse(model.canClose)
        await session.resumeClose()
        try await waitUntil { !model.active }
        XCTAssertFalse(model.closing)
    }

    @MainActor
    func testRejectedCloseRetainsTaskAndActualError() async throws {
        let error = WalletSDK.ProximityError(category: .transport, code: "close_rejected", message: "The request is still active", recovery: .startNewSession)
        let session = FakeProximitySession(actionResult: .rejected(error))
        let client = FakeProximityWalletClient(session: session)
        let model = ProximityPresentationViewModel(client: client, hostActions: FakeProximityHostActionExecutor())
        model.start()
        try await chooseConnectionAndWaitForStart(model, client: client, count: 1)
        await session.emit(.engagementReady([.qr(payload: "mdoc:test")]))
        try await waitUntil { model.qrPayload == "mdoc:test" }
        XCTAssertTrue(model.canChangeConnectionOptions)
        model.requestClose()
        try await waitUntil { model.actionErrorMessage != nil }
        XCTAssertTrue(model.active)
        XCTAssertFalse(model.closing)
        XCTAssertEqual(model.actionErrorMessage, error.message)
        XCTAssertEqual(model.qrPayload, "mdoc:test")
        let closeCount = await session.closeCount
        XCTAssertEqual(closeCount, 0)
        await model.closeAndAwait()
    }

    @MainActor
    func testTerminatingDisallowsCloseAndTerminalDoneDoesNotCancelAgain() async throws {
        let session = FakeProximitySession()
        let client = FakeProximityWalletClient(session: session)
        let model = ProximityPresentationViewModel(client: client, hostActions: FakeProximityHostActionExecutor())
        model.start()
        try await chooseConnectionAndWaitForStart(model, client: client, count: 1)
        await session.emit(.terminating(exchange: 1))
        try await waitUntil { if case .terminating = model.sessionState { return true }; return false }
        XCTAssertFalse(model.canClose)
        model.requestClose()
        await Task.yield()
        XCTAssertTrue(model.active)
        let before = await session.actions
        XCTAssertTrue(before.isEmpty)
        await session.emit(.cancelled)
        try await waitUntil { model.isTerminal }
        model.requestClose()
        try await waitUntil { !model.active }
        let after = await session.actions
        XCTAssertTrue(after.isEmpty)
    }

    func testSessionConfigurationMatrixRoundTripsThroughKotlinBridge() throws {
        let ble = WalletSDK.ProximityBLEConfiguration(roles: .centralClient, bearerPolicy: .gattOnly)
        let nfc = try WalletSDK.ProximityNFCRetrievalConfiguration(maximumCommandDataLength: 255, maximumResponseDataLength: 256)
        let plans: [WalletSDK.ProximityRetrievalOptions] = try [
            .init(bluetoothLowEnergy: ble),
            .init(bluetoothLowEnergy: nil, nfc: nfc),
            .init(bluetoothLowEnergy: ble, nfc: nfc),
            .init(bluetoothLowEnergy: nil, wifiAware: true),
            .init(bluetoothLowEnergy: ble, wifiAware: true),
            .init(bluetoothLowEnergy: nil, nfc: nfc, wifiAware: true),
            .init(bluetoothLowEnergy: ble, nfc: nfc, wifiAware: true),
        ]
        var sessions = plans.map(WalletSDK.ProximitySessionConfiguration.qr)
        for handover in [WalletSDK.ProximityNFCHandover.staticHandover, .negotiatedHandover] {
            for retrieval in plans {
                for qr in [nil] + plans.map(Optional.some) {
                    sessions.append(.nfc(try .init(handover: handover, retrieval: retrieval, qrFallback: qr)))
                }
            }
        }
        for limit in [1, 65_536] {
            for qr in [nil] + plans.map(Optional.some) {
                for wifiAware in [false, true] {
                    for bluetooth in [nil, ble] {
                        sessions.append(.provisionalNFCV2(try .init(
                            maximumCommandDataLength: limit, bluetoothLowEnergy: bluetooth,
                            qrFallback: qr, wifiAware: wifiAware
                        )))
                    }
                }
            }
        }
        for profile in WalletSDK.ProximityProfile.allCases {
            for session in sessions where profile != .iso1801352021 || !session.usesProvisionalNFCV2 {
                let configuration = try WalletSDK.ProximityConfiguration(
                    profile: profile, session: session,
                    readerPolicy: profile == .eudiARF3FCAF202608 ? .requireTrusted : .allowAnonymousOrUntrusted
                )
                XCTAssertEqual(try swiftSession(configuration.toKMPConfiguration().session), session)
            }
        }
    }

    func testLifecyclePolicyPreservesTransientInactiveStateAndInterruptsOnBackground() throws {
        XCTAssertFalse(ProximityPresentationLifecyclePolicy.shouldInterrupt(for: .active))
        XCTAssertFalse(ProximityPresentationLifecyclePolicy.shouldInterrupt(for: .inactive))
        XCTAssertTrue(ProximityPresentationLifecyclePolicy.shouldInterrupt(for: .background))

    }

    @MainActor
    func testResetWaitsForLateStartupAndCloseAfterSettingsDismissal() async throws {
        let session = FakeProximitySession(suspendClose: true)
        let client = FakeProximityWalletClient(session: session, suspendStart: true)
        let viewModel = ProximityPresentationViewModel(client: client, hostActions: FakeProximityHostActionExecutor())
        viewModel.start()
        try await chooseConnectionAndWaitForStart(viewModel, client: client, count: 1)
        viewModel.dismiss()
        var deleted = false
        let reset = Task { await viewModel.closeAndAwait(); deleted = true }
        await Task.yield()
        XCTAssertFalse(deleted)
        client.resumeStart()
        try await waitUntilAsync { await session.closeCount == 1 }
        XCTAssertFalse(deleted)
        await session.resumeClose()
        await reset.value
        XCTAssertTrue(deleted)
    }

    @MainActor
    func testCompletedReceiptLoadsOnlyTheApprovedCredentialsAfterAnOrdinaryReview() async throws {
        let session = FakeProximitySession()
        let client = FakeProximityWalletClient(session: session)
        let viewModel = ProximityPresentationViewModel(client: client, hostActions: FakeProximityHostActionExecutor())
        viewModel.start()
        try await chooseConnectionAndWaitForStart(viewModel, client: client, count: 1)
        let review = combinedProximityReview()
        await session.emit(.reviewRequired(review))
        try await waitUntil { viewModel.review == review }
        let candidates = Set(review.documents.flatMap { $0.credentialOptions.map(\.credentialID) })
        XCTAssertEqual(viewModel.displayedCredentialIDs, ["proof-credential"])
        viewModel.selectCredential(requestIndex: 0, credentialID: "payment-a")
        let selected = try fixtureSubmission(review)
        var details: [String: CredentialDetails] = [:]
        let load = Task {
            details = await loadProximityCredentialDetails(review: review, for: viewModel.displayedCredentialIDs) { id in
                if id == "payment-b" { try await Task.sleep(nanoseconds: 60_000_000_000) }
                if id == "proof-credential" { return nil }
                return Credential(id: id, format: "mso_mdoc",
                    credentialDataJSON: #"{"org.iso.18013.5.1":{"family_name":"Replaced"}}"#, label: id)
            }
        }
        defer { load.cancel() }
        try await waitUntil { Set(details.keys) == Set(selected.documents.map(\.credentialID)) }
        XCTAssertEqual(details["payment-a"]?.credentialDataJSON, review.issuerClaimsJSON["payment-a"])
        XCTAssertTrue(viewModel.canApprove)
        viewModel.approve()
        try await waitUntilAsync { await session.actions.count == 1 }
        await session.emit(.completed(exchanges: 1, declined: false,
            receipt: .init(review: review, submission: selected, approvalTiming: .duringConnection, completedAt: Date())))
        try await waitUntil { viewModel.isTerminal }
        XCTAssertNil(viewModel.preparedSharing)
        XCTAssertEqual(viewModel.displayedCredentialIDs, Set(selected.documents.map(\.credentialID)))
        XCTAssertGreaterThan(candidates.count, selected.documents.count)
    }

    @MainActor
    func testPendingReviewReservesOneDecisionAndNextReviewCanProceed() async throws {
        let session = FakeProximitySession()
        let client = FakeProximityWalletClient(session: session)
        let viewModel = ProximityPresentationViewModel(client: client, hostActions: FakeProximityHostActionExecutor())
        viewModel.start()
        try await chooseConnectionAndWaitForStart(viewModel, client: client, count: 1)
        let review = combinedProximityReview()
        await session.emit(.reviewRequired(review))
        try await waitUntil { viewModel.review == review }
        viewModel.selectCredential(requestIndex: 0, credentialID: "payment-b")
        viewModel.approve()
        viewModel.approve()
        viewModel.decline()
        try await waitUntilAsync { await session.actions.count == 1 }
        XCTAssertFalse(viewModel.canApprove)
        let next = combinedProximityReview()
        await session.emit(.reviewRequired(next))
        try await waitUntil { viewModel.review == next }
        XCTAssertNil(viewModel.pendingReviewID)
        viewModel.selectCredential(requestIndex: 0, credentialID: "payment-b")
        viewModel.approve()
        try await waitUntilAsync { await session.actions.count == 2 }
        await viewModel.closeAndAwait()
    }

    @MainActor
    func testDismissedReaderLoadFailureStillBlocksNearbyStartup() async {
        let persistence = InMemoryDemoReaderTrustSettingsPersistence()
        persistence.encodedSettings = "invalid"
        let settings = DemoReaderTrustSettingsController(persistence: persistence)
        await settings.awaitPendingOperations()
        settings.dismissError()
        let client = FakeProximityWalletClient(session: FakeProximitySession())
        let viewModel = ProximityPresentationViewModel(
            client: client,
            configurationProvider: { try settings.sessionSnapshot().applying() },
            hostActions: FakeProximityHostActionExecutor()
        )
        viewModel.start()
        XCTAssertTrue(viewModel.startupFailed)
        XCTAssertEqual(client.startCount, 0)
        XCTAssertTrue(client.configurations.isEmpty)
        viewModel.dismiss()
    }

    @MainActor
    func testInvalidHostConfigurationDoesNotStartSessionAndCanBeDismissed() throws {
        let client = FakeProximityWalletClient(session: FakeProximitySession())
        let viewModel = ProximityPresentationViewModel(
            client: client,
            configurationProvider: { try ProximityConfiguration(maximumMessageBytes: 0) },
            hostActions: FakeProximityHostActionExecutor()
        )
        viewModel.start()
        XCTAssertEqual(client.startCount, 0)
        XCTAssertTrue(viewModel.startupFailed)
        XCTAssertNotNil(viewModel.actionErrorMessage)
        viewModel.dismiss()
        XCTAssertFalse(viewModel.active)
        XCTAssertFalse(viewModel.startupFailed)
    }


    @MainActor
    func testStartExplainsBluetoothAndWaitsForExplicitActionBeforeCreatingSession() async throws {
        let session = FakeProximitySession()
        let client = FakeProximityWalletClient(
            session: session,
            capabilityResults: [
                makeProximityCapabilities(
                    bluetoothAvailable: false,
                    nfcAvailable: false,
                    bluetoothRemediation: [.requestBluetoothPermission]
                ),
                makeProximityCapabilities(),
            ]
        )
        let hostActions = FakeProximityHostActionExecutor()
        let viewModel = ProximityPresentationViewModel(client: client, hostActions: hostActions)

        viewModel.start()
        try await waitUntil { client.capabilityCallCount == 1 }
        XCTAssertTrue(hostActions.actions.isEmpty)
        XCTAssertEqual(client.startCount, 0)
        viewModel.remediate(.requestBluetoothPermission)
        try await waitUntil { !viewModel.pendingEngagementChoices.isEmpty }
        XCTAssertEqual(client.capabilityCallCount, 2)
        XCTAssertEqual(client.startCount, 0)
        try await chooseConnectionAndWaitForStart(viewModel, client: client)

        XCTAssertEqual(hostActions.actions, [.requestBluetoothPermission])
        XCTAssertEqual(client.startCount, 1)
    }

    @MainActor
    func testStartRequiresRemediationWhenEveryRetrievalRouteIsUnavailable() async throws {
        let session = FakeProximitySession()
        let capabilities = makeProximityCapabilities(
            bluetoothAvailable: false,
            nfcAvailable: false,
            bluetoothRemediation: [.openApplicationSettings]
        )
        let client = FakeProximityWalletClient(
            session: session,
            capabilityResults: [capabilities]
        )
        let viewModel = ProximityPresentationViewModel(
            client: client,
            hostActions: FakeProximityHostActionExecutor()
        )

        viewModel.start()
        try await waitUntil { client.capabilityCallCount == 1 }

        XCTAssertEqual(client.startCount, 0)
        XCTAssertEqual(viewModel.sessionState, .checkingPrerequisites(capabilities))
    }

    @MainActor
    func testSelectedBluetoothPermissionIsOfferedOnceEvenWhenNfcCanStart() async throws {
        for capabilities in [
            makeProximityCapabilities(
                bluetoothAvailable: false,
                bluetoothRemediation: [.requestBluetoothPermission]
            ),
            makeProximityCapabilities(nfcAvailable: false),
        ] {
            let session = FakeProximitySession()
            let client = FakeProximityWalletClient(session: session, capabilityResults: [capabilities])
            let hostActions = FakeProximityHostActionExecutor()
            let viewModel = ProximityPresentationViewModel(client: client, hostActions: hostActions)
            viewModel.start()
            try await waitUntil { client.capabilityCallCount == 1 }
            if capabilities.remediationActions.contains(.requestBluetoothPermission) {
                XCTAssertTrue(hostActions.actions.isEmpty)
                viewModel.remediate(.requestBluetoothPermission)
            }
            try await chooseConnectionAndWaitForStart(viewModel, client: client, count: 1)
            XCTAssertEqual(hostActions.actions, capabilities.remediationActions.contains(.requestBluetoothPermission)
                ? [.requestBluetoothPermission] : [])
            viewModel.dismiss()
            try await waitUntilAsync { await session.closeCount == 1 }
        }
    }

    @MainActor
    func testNfcSystemPresentationBackgroundDoesNotCancelActiveExchange() async throws {
        let session = FakeProximitySession()
        session.presentment.setActive(true)
        let client = FakeProximityWalletClient(session: session)
        let viewModel = ProximityPresentationViewModel(
            client: client,
            hostActions: FakeProximityHostActionExecutor()
        )

        viewModel.start()
        try await chooseConnectionAndWaitForStart(viewModel, client: client)
        await session.emit(.preparing(profile: .iso180135Edition2DIS2026))
        await session.emit(.engagementReady([.qr(payload: "mdoc:device-engagement")]))
        try await waitUntil { viewModel.qrPayload == "mdoc:device-engagement" }

        XCTAssertEqual(client.startCount, 1)
        let configuration = try XCTUnwrap(client.lastConfiguration)
        guard case let .nfc(nfc) = configuration.session, nfc.handover == .negotiatedHandover, nfc.qrFallback != nil else {
            return XCTFail("The demo must prepare QR and NFC Negotiated Handover")
        }
        guard nfc.retrieval.bluetoothLowEnergy != nil,
              nfc.retrieval.nfc != nil else {
            return XCTFail("The demo must prepare BLE and conventional NFC retrieval")
        }
        XCTAssertTrue(viewModel.active)

        viewModel.handleLifecycleInterruption()
        let actions = await session.actions
        XCTAssertEqual(actions, [])

        viewModel.dismiss()
        try await waitUntilAsync { await session.closeCount == 1 }
    }

    @MainActor
    func testConfiguredNfcCancelsOnBackgroundOutsideSystemPresentment() async throws {
        for state in [
            WalletSDK.ProximityState.preparing(profile: .iso180135Edition2DIS2026),
            .engagementReady([.nfc]),
            .awaitingRequest(exchange: 1),
            .reviewRequired(combinedProximityReview()),
        ] {
            let session = FakeProximitySession()
            let client = FakeProximityWalletClient(session: session)
            let viewModel = ProximityPresentationViewModel(
                client: client,
                hostActions: FakeProximityHostActionExecutor()
            )
            viewModel.start()
            try await chooseConnectionAndWaitForStart(viewModel, client: client)
            await session.emit(state)
            try await waitUntil { viewModel.sessionState == state }
            session.presentment.setActive(true)
            viewModel.handleLifecycleInterruption()
            let actions = await session.actions
            XCTAssertEqual(actions, [])
            session.presentment.setActive(false)
            viewModel.handleLifecycleInterruption()
            try await waitUntilAsync { await session.actions == [.cancel] }
            viewModel.dismiss()
            try await waitUntilAsync { await session.closeCount == 1 }
        }
    }

    @MainActor
    func testQrOnlyLifecycleBackgroundCancelsActiveExchange() async throws {
        let session = FakeProximitySession()
        let client = FakeProximityWalletClient(session: session)
        let viewModel = ProximityPresentationViewModel(
            client: client,
            configurationProvider: { WalletSDK.ProximityConfiguration() },
            hostActions: FakeProximityHostActionExecutor()
        )

        viewModel.start()
        try await chooseConnectionAndWaitForStart(viewModel, client: client)
        await session.emit(.preparing(profile: .iso180135Edition2DIS2026))
        await session.emit(.engagementReady([.qr(payload: "mdoc:device-engagement")]))
        try await waitUntil { viewModel.qrPayload == "mdoc:device-engagement" }

        viewModel.handleLifecycleInterruption()
        try await waitUntilAsync { await session.actions == [.cancel] }

        await session.emit(.cancelled)
        try await waitUntil { viewModel.isTerminal }
        XCTAssertEqual(viewModel.sessionState, .cancelled)
        XCTAssertEqual(ProximityTerminalContent.cancelled(sentResponses: viewModel.sentResponses).title,
                       "Presentation cancelled")
    }

    @MainActor
    func testStartupCancellationClosesSessionReturnedByLateStartWithoutRestoringState() async throws {
        let session = FakeProximitySession()
        let client = FakeProximityWalletClient(session: session, suspendStart: true)
        let viewModel = ProximityPresentationViewModel(
            client: client,
            hostActions: FakeProximityHostActionExecutor()
        )

        viewModel.start()
        try await chooseConnectionAndWaitForStart(viewModel, client: client, count: 1)
        viewModel.cancel()
        client.resumeStart()

        try await waitUntilAsync { await session.closeCount == 1 }
        XCTAssertFalse(viewModel.active)
        XCTAssertNil(viewModel.sessionState)
        XCTAssertFalse(viewModel.startupFailed)
    }

    @MainActor
    func testCombinedReviewDefaultsAndApprovalPreserveExactHolderSelections() async throws {
        let session = FakeProximitySession()
        let client = FakeProximityWalletClient(session: session)
        let viewModel = ProximityPresentationViewModel(
            client: client,
            hostActions: FakeProximityHostActionExecutor()
        )
        let review = combinedProximityReview()
        let familyName = try WalletSDK.ProximityElementReference(
            namespace: "org.iso.18013.5.1",
            elementIdentifier: "family_name"
        )

        viewModel.start()
        try await chooseConnectionAndWaitForStart(viewModel, client: client, count: 1)
        await session.emit(.reviewRequired(review))
        try await waitUntil { viewModel.review == review }

        XCTAssertEqual(viewModel.selections.count, 1)
        XCTAssertNil(viewModel.selections.first(where: { $0.requestIndex == 0 }))
        XCTAssertFalse(viewModel.canApprove)

        viewModel.selectCredential(requestIndex: 0, credentialID: "payment-b")
        XCTAssertEqual(
            viewModel.selections.first(where: { $0.requestIndex == 0 })?.credentialID,
            "payment-b"
        )
        viewModel.toggleElement(requestIndex: 0, element: familyName)
        XCTAssertFalse(viewModel.canApprove)
        viewModel.toggleElement(requestIndex: 0, element: familyName)
        XCTAssertTrue(viewModel.canApprove)

        viewModel.setContinueAfterResponse(true)
        viewModel.approve()
        try await waitUntilAsync { await session.actions.count == 1 }
        let actions = await session.actions
        guard case .approve(let reviewID, let submission) = try XCTUnwrap(actions.first) else {
            return XCTFail("Expected an approval action")
        }
        XCTAssertEqual(reviewID, review.reviewID)
        XCTAssertEqual(submission.documents.count, 2)
        XCTAssertTrue(submission.continueAfterResponse)
        XCTAssertEqual(
            submission.documents.first(where: { $0.requestIndex == 0 })?.credentialID,
            "payment-b"
        )
        XCTAssertEqual(
            submission.documents.first(where: { $0.requestIndex == 1 })?.credentialID,
            "proof-credential"
        )

        XCTAssertEqual(submission.documents.first(where: { $0.requestIndex == 0 })?.disclosedElements,
                       [familyName])
        XCTAssertEqual(submission.documents.first(where: { $0.requestIndex == 1 })?.disclosedElements,
                       [try .init(namespace: "org.waltid.example.proof", elementIdentifier: "eligible")])

        await session.emit(.awaitingNextRequest(completedExchanges: 1))
        try await waitUntil { viewModel.sessionState == .awaitingNextRequest(completedExchanges: 1) }
        await session.emit(.reviewRequired(combinedProximityReview(exchange: 2)))
        try await waitUntil { viewModel.review?.exchange == 2 }

        XCTAssertFalse(viewModel.continueAfterResponse)
        XCTAssertNil(viewModel.selections.first(where: { $0.requestIndex == 0 }))
        XCTAssertFalse(viewModel.canApprove)
        let nextReviewID = try XCTUnwrap(viewModel.review?.reviewID)
        XCTAssertNotEqual(nextReviewID, review.reviewID)
        viewModel.decline()
        try await waitUntilAsync { await session.actions.count == 2 }
        let laterActions = await session.actions
        XCTAssertEqual(laterActions.last, .decline(reviewID: nextReviewID))
    }

    @MainActor
    func testPreparingCreatesOneFreshSessionReopensNfcAndRevokesOnDismissal() async throws {
        let review = combinedProximityReview()
        let bridge = FakePreparedSharingBridge()
        let submission = try fixtureSubmission(review)
        let sharing = WalletSDK.ProximityPreparedSharing(review: review, submission: submission,
            expiresAt: Date().addingTimeInterval(60), bridge: bridge)
        let plan = WalletSDK.ProximitySharingPlan(review: review, expiresAt: Date().addingTimeInterval(600),
            readerCertificateSHA256: "test-fingerprint", bridge: FakeSharingPlanBridge(sharing: sharing))
        let session = FakeProximitySession(connectedRoute: .init(engagement: .nfc, transport: .nfc))
        let next = FakeProximitySession()
        let client = FakeProximityWalletClient(session: session, nextSession: next)
        let viewModel = ProximityPresentationViewModel(client: client, hostActions: FakeProximityHostActionExecutor())
        viewModel.start()
        try await chooseConnectionAndWaitForStart(viewModel, client: client, count: 1)
        await session.emit(.preparationRequired(plan))
        try await waitUntil { viewModel.preparingApproval }
        XCTAssertFalse(viewModel.canApprove)
        viewModel.selectCredential(requestIndex: 0, credentialID: "payment-b")
        viewModel.setContinueAfterResponse(true)
        XCTAssertFalse(viewModel.continueAfterResponse)
        viewModel.approve()
        viewModel.approve()
        try await chooseConnectionAndWaitForStart(viewModel, client: client, count: 2)
        let oldActions = await session.actions
        XCTAssertTrue(oldActions.isEmpty, "Preparation cannot approve the first connection")
        guard case .prepared(let issued) = client.lastConfiguration?.approval else {
            return XCTFail("Expected the explicit approval in the new configuration")
        }
        XCTAssertTrue(issued === sharing)
        await next.emit(.engagementReady([.qr(payload: "mdoc:new"), .nfc]))
        try await waitUntilAsync { await next.presentNfcCalls == 1 }
        await next.emit(.engagementReady([.qr(payload: "mdoc:new"), .nfc]))
        try await Task.sleep(nanoseconds: 20_000_000)
        let presentCount = await next.presentNfcCalls
        XCTAssertEqual(presentCount, 1)
        viewModel.dismiss()
        try await waitUntilAsync { await bridge.revoked }
        XCTAssertNil(viewModel.review)
        XCTAssertNil(viewModel.preparedSharing)
    }

    @MainActor
    func testPreparedRetryReturnsToReviewBeforeCreatingAnotherSession() async throws {
        let review = combinedProximityReview()
        let sharing = WalletSDK.ProximityPreparedSharing(review: review,
            submission: try fixtureSubmission(review), expiresAt: Date().addingTimeInterval(60),
            bridge: FakePreparedSharingBridge())
        let plan = WalletSDK.ProximitySharingPlan(review: review, expiresAt: Date().addingTimeInterval(600),
            readerCertificateSHA256: "test-fingerprint", bridge: FakeSharingPlanBridge(sharing: sharing))
        let session = FakeProximitySession()
        let next = FakeProximitySession()
        let client = FakeProximityWalletClient(session: session, nextSession: next)
        let viewModel = ProximityPresentationViewModel(client: client, hostActions: FakeProximityHostActionExecutor())
        viewModel.start()
        try await chooseConnectionAndWaitForStart(viewModel, client: client, count: 1)
        await session.emit(.preparationRequired(plan))
        try await waitUntil { viewModel.preparingApproval }
        viewModel.selectCredential(requestIndex: 0, credentialID: "payment-a")
        viewModel.approve()
        try await chooseConnectionAndWaitForStart(viewModel, client: client, count: 2)
        await next.emit(.failed(.init(category: .policy, code: "prepared_sharing_expired",
            message: "Prepared sharing expired", recovery: .startNewSession)))
        try await waitUntil { viewModel.isTerminal }
        viewModel.restart()
        XCTAssertTrue(viewModel.preparingApproval)
        XCTAssertFalse(viewModel.canApprove, "A new approval requires choosing among multiple credentials again")
        XCTAssertEqual(client.startCount, 2)
        XCTAssertNil(viewModel.preparedSharing)
        viewModel.dismiss()
    }

    @MainActor
    func testBackgroundDuringPreparedPermissionSetupRevokesAndCloses() async throws {
        let review = combinedProximityReview()
        let bridge = FakePreparedSharingBridge()
        let sharing = WalletSDK.ProximityPreparedSharing(review: review, submission: try fixtureSubmission(review),
            expiresAt: Date().addingTimeInterval(60), bridge: bridge)
        let plan = WalletSDK.ProximitySharingPlan(review: review, expiresAt: Date().addingTimeInterval(600),
            readerCertificateSHA256: "fixture", bridge: FakeSharingPlanBridge(sharing: sharing))
        let first = FakeProximitySession()
        let next = FakeProximitySession()
        let client = FakeProximityWalletClient(session: first, nextSession: next)
        let viewModel = ProximityPresentationViewModel(client: client, hostActions: FakeProximityHostActionExecutor())
        viewModel.start()
        try await chooseConnectionAndWaitForStart(viewModel, client: client, count: 1)
        await first.emit(.preparationRequired(plan))
        try await waitUntil { viewModel.preparingApproval }
        viewModel.selectCredential(requestIndex: 0, credentialID: "payment-a")
        viewModel.approve()
        try await chooseConnectionAndWaitForStart(viewModel, client: client, count: 2)
        let checking = WalletSDK.ProximityState.checkingPrerequisites(makeProximityCapabilities(bluetoothAvailable: false, nfcAvailable: false))
        await next.emit(checking)
        try await waitUntil { viewModel.sessionState == checking }
        viewModel.handleLifecycleInterruption()
        try await waitUntilAsync { await bridge.revoked }
        try await waitUntilAsync { await next.closeCount == 1 }
        try await waitUntil { !viewModel.active }
        // The sheet still renders the revoked approval until HomeView reports dismissal.
        XCTAssertTrue(viewModel.preparedSharing === sharing)
        viewModel.finishDismissedPresentation()
        XCTAssertNil(viewModel.preparedSharing)
    }

    @MainActor
    func testPreparedSharingScreensRenderReviewReadyAndReceipt() async throws {
        let base = combinedProximityReview()
        let review = WalletSDK.ProximityReview(reviewID: base.reviewID, exchange: 1,
            documents: [WalletSDK.ProximityDocumentReview(requestIndex: 0, documentType: "org.iso.18013.5.1.mDL",
                credentialOptions: [.init(credentialID: "credential", label: "Mobile Driving Licence", issuer: "Example issuer",
                    validUntil: Date(timeIntervalSince1970: 1_893_456_000), deviceAuthentication: .signature,
                    requestedElements: [.init(namespace: "org.iso.18013.5.1", elementIdentifier: "given_name",
                        intentToRetain: false, satisfiesRequestedElements: [])])])],
            readerAuthentication: [.init(scope: .wholeRequest,
                outcome: .valid(try .init(state: .trusted, certificatePath: .valid, displayName: "City service desk")),
                authenticationIndex: 0, readerIndex: 0)],
            readerAuthenticationSummary: .trusted, trustedReaderName: "City service desk", useCases: [], applicationAuthorizations: [])
        let selection = try fixtureSubmission(review)
        let sharing = WalletSDK.ProximityPreparedSharing(review: review, submission: selection,
            expiresAt: Date().addingTimeInterval(60), bridge: FakePreparedSharingBridge())
        let plan = WalletSDK.ProximitySharingPlan(review: review, expiresAt: Date().addingTimeInterval(600),
            readerCertificateSHA256: "fixture-certificate", bridge: FakeSharingPlanBridge(sharing: sharing))
        let first = FakeProximitySession(connectedRoute: .init(engagement: .nfc, transport: .nfc))
        let next = FakeProximitySession()
        let client = FakeProximityWalletClient(session: first, nextSession: next)
        let stored = Credential(id: "credential", format: "mso_mdoc",
            credentialDataJSON: #"{"org.iso.18013.5.1":{"given_name":"Ada"}}"#,
            issuer: "Example issuer", label: "Credential")
        let wallet = WalletViewModel(walletID: "proximity-ui-fixture",
            walletClient: MockWalletClient(storedCredentials: [stored]), proximityWalletClient: client)
        await wallet.readerTrustSettings.awaitPendingOperations()
        wallet.selectedTab = .present
        wallet.dismissStatus()
        let viewModel = wallet.proximityPresentation
        viewModel.start()
        try await chooseConnectionAndWaitForStart(viewModel, client: client, count: 1)
        await first.emit(.preparationRequired(plan))
        try await waitUntil { viewModel.preparingApproval }
        XCTAssertTrue(viewModel.canApprove)

        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let previous = scene.windows.first { $0.isKeyWindow }
        let window = UIWindow(windowScene: scene)
        window.rootViewController = UIHostingController(rootView: PresentView(viewModel: wallet))
        window.makeKeyAndVisible()
        defer { viewModel.dismiss(); window.isHidden = true; previous?.makeKeyAndVisible() }
        func capture(_ name: String) async throws {
            try await Task.sleep(nanoseconds: 500_000_000)
            window.layoutIfNeeded()
            let image = UIGraphicsImageRenderer(bounds: window.bounds).image { _ in
                XCTAssertTrue(window.drawHierarchy(in: window.bounds, afterScreenUpdates: true))
            }
            let attachment = XCTAttachment(image: image)
            attachment.name = name
            attachment.lifetime = .keepAlways
            add(attachment)
        }
        try await capture("native-preparation")
        viewModel.approve()
        try await chooseConnectionAndWaitForStart(viewModel, client: client, count: 2)
        await next.emit(.engagementReady([.nfc]))
        try await waitUntil { viewModel.displayedEngagement == .nfc }
        try await capture("native-prepared-ready")
        await next.emit(.completed(exchanges: 1, declined: false,
            receipt: .init(review: review, submission: selection, approvalTiming: .beforeConnection, completedAt: Date())))
        try await waitUntil { viewModel.isTerminal }
        XCTAssertEqual(viewModel.displayedCredentialIDs, Set(selection.documents.map(\.credentialID)))
        try await capture("native-sharing-receipt")
    }

    @MainActor
    func testQRCodeIsScannableInsideWalletChromeAtPhoneSizes() async throws {
        try await assertScannableWalletQr(name: "phone", size: CGSize(width: 390, height: 844))
    }

    @MainActor
    func testQRCodeIsScannableInsideWalletChromeOnSmallPhone() async throws {
        try await assertScannableWalletQr(name: "small", size: CGSize(width: 360, height: 640))
    }

    @MainActor
    private func assertScannableWalletQr(name: String, size: CGSize) async throws {
        let payload = "mdoc:" + String(repeating: "A7v9kQ2_x-", count: 30)
        let session = FakeProximitySession()
        let client = FakeProximityWalletClient(session: session)
        let wallet = WalletViewModel(walletID: "proximity-qr-layout-fixture", walletClient: MockWalletClient(), proximityWalletClient: client)
        await wallet.readerTrustSettings.awaitPendingOperations()
        wallet.isReady = true
        wallet.selectedTab = .present
        wallet.dismissStatus()
        let model = wallet.proximityPresentation
        model.start()
        try await chooseConnectionAndWaitForStart(model, client: client, count: 1)
        await session.emit(.engagementReady([.qr(payload: payload), .nfc]))
        try await waitUntil { model.engagementChoices.count == 2 }
        model.showEngagement(.qr)
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let previous = scene.windows.first { $0.isKeyWindow }
        let window = UIWindow(windowScene: scene)
        defer { model.dismiss(); window.isHidden = true; previous?.makeKeyAndVisible() }
            window.rootViewController = UIHostingController(rootView: PresentView(viewModel: wallet, onBack: {}, nearbySheet: true)
                .frame(width: size.width, height: size.height)
                .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading))
            window.makeKeyAndVisible()
            try await Task.sleep(nanoseconds: 700_000_000)
            window.layoutIfNeeded()
            let image = UIGraphicsImageRenderer(bounds: window.bounds).image { _ in
                XCTAssertTrue(window.drawHierarchy(in: window.bounds, afterScreenUpdates: true))
            }
            let attachment = XCTAttachment(image: image)
            attachment.name = "native-qr-\(name)"
            attachment.lifetime = .keepAlways
            add(attachment)
            let result = try XCTUnwrap(try ZXIBarcodeReader().read(try XCTUnwrap(image.cgImage)).first)
            XCTAssertEqual(result.text, payload, "Full QR must be scannable without scrolling at \(size)")
    }

    func testQRCodeRendererRoundTripsRealisticLongDeviceEngagementPayload() throws {
        let payload = "mdoc:" + String(repeating: "A7v9kQ2_x-", count: 120)
        let image = try XCTUnwrap(
            WalletQRCodeRenderer.proximityImage(payload: payload)
        )
        let cgImage = try XCTUnwrap(image.cgImage)
        let result = try XCTUnwrap(try ZXIBarcodeReader().read(cgImage).first)

        XCTAssertEqual(result.text, payload)
        XCTAssertEqual(result.bytes as Data, Data(payload.utf8))
    }

    func testQRCodeRendererRejectsUnsupportedProximityPayloadsAndOversizeText() throws {
        XCTAssertNil(WalletQRCodeRenderer.proximityImage(payload: "https://example.com"))
        XCTAssertNil(WalletQRCodeRenderer.proximityImage(payload: "mdoc:é"))
        for control in ["\u{0}", "\n", "\t", "\u{7f}"] {
            XCTAssertNil(WalletQRCodeRenderer.proximityImage(payload: "mdoc:A" + control + "B"))
        }
        XCTAssertNil(
            WalletQRCodeRenderer.proximityImage(
                payload: "mdoc:" + String(repeating: "A", count: 4_000)
            )
        )
    }

    @MainActor
    func testConfigurationProviderIsResolvedOncePerSession() async throws {
        let session = FakeProximitySession()
        let client = FakeProximityWalletClient(session: session)
        var policy = WalletSDK.ProximityReaderPolicy.allowAnonymousOrUntrusted
        var resolutionCount = 0
        let viewModel = ProximityPresentationViewModel(
            client: client,
            configurationProvider: {
                resolutionCount += 1
                return try WalletSDK.ProximityConfiguration(readerPolicy: policy)
            },
            hostActions: FakeProximityHostActionExecutor()
        )

        viewModel.start()
        try await chooseConnectionAndWaitForStart(viewModel, client: client, count: 1)
        XCTAssertEqual(resolutionCount, 1)
        XCTAssertEqual(client.configurations.single?.readerPolicy, .allowAnonymousOrUntrusted)

        policy = .requireTrusted
        viewModel.start()
        XCTAssertEqual(client.startCount, 1)
        XCTAssertEqual(resolutionCount, 1)

        viewModel.dismiss()
        try await waitUntilAsync { await session.closeCount == 1 }
        viewModel.start()
        try await chooseConnectionAndWaitForStart(viewModel, client: client, count: 2)
        XCTAssertEqual(resolutionCount, 2)
        XCTAssertEqual(client.configurations.last?.readerPolicy, .requireTrusted)
    }

    @MainActor
    func testConfigurationProviderCombinesTransportAndReaderSettings() async throws {
        let session = FakeProximitySession()
        let client = FakeProximityWalletClient(session: session)
        var profile = WalletDemoProximityTransportProfile.provisionalNfcV2Direct
        var policy = WalletSDK.ProximityStoredReaderPolicy.requireTrusted
        let viewModel = ProximityPresentationViewModel(
            client: client,
            configurationProvider: {
                try WalletSDK.ProximityReaderTrustSettings(readerPolicy: policy).applying(
                    to: profile.configuration
                )
            },
            hostActions: FakeProximityHostActionExecutor()
        )

        viewModel.start()
        try await chooseConnectionAndWaitForStart(viewModel, client: client, count: 1)
        let first = try XCTUnwrap(client.lastConfiguration)
        guard case .provisionalNFCV2 = first.session else {
            return XCTFail("The selected transport profile must be preserved")
        }
        XCTAssertEqual(first.readerPolicy, .requireTrusted)

        profile = .defaultProfile
        policy = .allowAnonymousOrUntrusted
        XCTAssertEqual(client.configurations.count, 1)

        viewModel.dismiss()
        try await waitUntilAsync { await session.closeCount == 1 }
        viewModel.start()
        try await chooseConnectionAndWaitForStart(viewModel, client: client, count: 2)
        let second = try XCTUnwrap(client.lastConfiguration)
        guard case let .nfc(nfc) = second.session, nfc.handover == .negotiatedHandover, nfc.qrFallback != nil else {
            return XCTFail("The next session must use the newly selected transport profile")
        }
        XCTAssertEqual(second.readerPolicy, .allowAnonymousOrUntrusted)
    }

    func testNativeProfilesResolveToTheSameTransportConfigurationsAsCompose() throws {
        let defaultConfiguration = WalletDemoProximityTransportProfile.defaultProfile.configuration
        guard case let .nfc(nfc) = defaultConfiguration.session, nfc.handover == .negotiatedHandover, nfc.qrFallback != nil else {
            return XCTFail("The default profile must use negotiated QR/NFC engagement")
        }
        XCTAssertNotNil(nfc.retrieval.bluetoothLowEnergy)
        XCTAssertNotNil(nfc.retrieval.nfc)

        let hybridConfiguration = WalletDemoProximityTransportProfile
            .provisionalNfcV2Hybrid.configuration
        guard case let .provisionalNFCV2(hybridRetrieval) = hybridConfiguration.session else {
            return XCTFail("The hybrid profile must use NFCv2 engagement and retrieval")
        }
        XCTAssertEqual(hybridRetrieval.bluetoothLowEnergy?.roles, .centralClient)
        XCTAssertEqual(hybridRetrieval.bluetoothLowEnergy?.bearerPolicy, .gattOnly)
        XCTAssertNil(hybridRetrieval.qrFallback)

        let directConfiguration = WalletDemoProximityTransportProfile
            .provisionalNfcV2Direct.configuration
        guard case let .provisionalNFCV2(directRetrieval) = directConfiguration.session else {
            return XCTFail("The direct profile must use NFCv2 engagement and retrieval")
        }
        XCTAssertNil(directRetrieval.bluetoothLowEnergy)
        XCTAssertNil(directRetrieval.qrFallback)
    }

    func testCompatibilityProfilesPreserveEngagementAndNarrowTransfer() throws {
        for profile in [WalletDemoProximityTransportProfile.bluetooth, .wifiAware] {
            guard case .nfc(let session) = profile.configuration.session else { return XCTFail("Expected NFC with QR fallback") }
            XCTAssertEqual(session.handover, .negotiatedHandover)
            XCTAssertEqual(session.retrieval, session.qrFallback)
            XCTAssertNil(session.retrieval.nfc)
            XCTAssertEqual(session.retrieval.bluetoothLowEnergy != nil, profile == .bluetooth)
            XCTAssertEqual(session.retrieval.wifiAware, profile == .wifiAware)
        }
        guard case .provisionalNFCV2(let nfc) = WalletDemoProximityTransportProfile.provisionalNfcV2WifiAware.configuration.session else {
            return XCTFail("Expected NFCv2")
        }
        XCTAssertTrue(nfc.wifiAware)
        XCTAssertNil(nfc.bluetoothLowEnergy)
        XCTAssertNil(nfc.qrFallback)
    }

    func testNativeProfilePersistenceUsesStableComposeValuesAndFallsBackSafely() throws {
        let suiteName = "id.walt.walletdemo.tests.\(UUID().uuidString)"
        defer { UserDefaults.standard.removePersistentDomain(forName: suiteName) }

        XCTAssertEqual(DemoSharingSettings.proximityApprovalMode(appGroupIdentifier: suiteName), .askEachTime)
        DemoSharingSettings.setProximityApprovalMode(.prepareSharing, appGroupIdentifier: suiteName)
        XCTAssertEqual(DemoSharingSettings.proximityApprovalMode(appGroupIdentifier: suiteName), .prepareSharing)
        XCTAssertEqual(UserDefaults(suiteName: suiteName)?.string(forKey: DemoSharingSettings.proximityApprovalModeKey), "prepare_sharing")
        UserDefaults(suiteName: suiteName)?.set("unknown", forKey: DemoSharingSettings.proximityApprovalModeKey)
        XCTAssertEqual(DemoSharingSettings.proximityApprovalMode(appGroupIdentifier: suiteName), .askEachTime)
        let prepareConfiguration = WalletSDK.ProximityConfiguration().withApproval(.prepareBeforeSharing)
        XCTAssertTrue(prepareConfiguration.toKMPConfiguration().approval is WalletCore.ProximityApprovalPrepareBeforeSharing)

        XCTAssertEqual(
            DemoSharingSettings.proximityTransportProfile(appGroupIdentifier: suiteName),
            .defaultProfile
        )
        DemoSharingSettings.setProximityTransportProfile(
            .provisionalNfcV2Hybrid,
            appGroupIdentifier: suiteName
        )
        XCTAssertEqual(
            DemoSharingSettings.proximityTransportProfile(appGroupIdentifier: suiteName),
            .provisionalNfcV2Hybrid
        )
        XCTAssertEqual(
            UserDefaults(suiteName: suiteName)?
                .string(forKey: DemoSharingSettings.proximityTransportProfileKey),
            "provisional_nfc_v2_hybrid"
        )

        UserDefaults(suiteName: suiteName)?
            .set("unknown_future_profile", forKey: DemoSharingSettings.proximityTransportProfileKey)
        XCTAssertEqual(
            DemoSharingSettings.proximityTransportProfile(appGroupIdentifier: suiteName),
            .defaultProfile
        )
    }

    @MainActor
    func testStartSnapshotsTheSelectedNativeProfileBeforeLaunchingTheSession() async throws {
        var selectedProfile = WalletDemoProximityTransportProfile.defaultProfile
        let session = FakeProximitySession()
        let client = FakeProximityWalletClient(session: session, suspendStart: true)
        let viewModel = ProximityPresentationViewModel(
            client: client,
            configurationProvider: { selectedProfile.configuration },
            hostActions: FakeProximityHostActionExecutor()
        )

        viewModel.start()
        try await chooseConnectionAndWaitForStart(viewModel, client: client, count: 1)
        selectedProfile = .provisionalNfcV2Direct

        let startedConfiguration = try XCTUnwrap(client.lastConfiguration)
        guard case let .nfc(nfc) = startedConfiguration.session, nfc.handover == .negotiatedHandover, nfc.qrFallback != nil else {
            return XCTFail("The active session must retain the profile selected at start")
        }

        viewModel.cancel()
        client.resumeStart()
        try await waitUntilAsync { await session.closeCount == 1 }
    }
    @MainActor
    func testPreparedEngagementSelectionKeepsSessionAndControlsQrVisibility() async throws {
        let session = FakeProximitySession()
        let client = FakeProximityWalletClient(session: session)
        let viewModel = ProximityPresentationViewModel(client: client, hostActions: FakeProximityHostActionExecutor())
        viewModel.start()
        try await waitUntil { viewModel.pendingEngagementChoices.count == 2 }
        XCTAssertEqual(client.startCount, 0)
        XCTAssertNil(viewModel.displayedEngagement)
        XCTAssertNil(viewModel.qrPayload)
        try await chooseConnectionAndWaitForStart(viewModel, client: client)
        await session.emit(.engagementReady([.qr(payload: "mdoc:stable"), .nfc]))
        try await waitUntil { viewModel.qrPayload == "mdoc:stable" }
        for count in 1...3 {
            viewModel.showEngagement(.qr)
            XCTAssertEqual(viewModel.qrPayload, "mdoc:stable")
            viewModel.showEngagement(.nfc)
            XCTAssertNil(viewModel.qrPayload)
            try await waitUntilAsync { await session.presentNfcCalls == count }
        }
        XCTAssertEqual(client.startCount, 1)
        let closeCount = await session.closeCount
        XCTAssertEqual(closeCount, 0)
        await session.emit(.engagementReady([.qr(payload: "mdoc:stable")]))
        try await waitUntil { viewModel.engagementChoices == [.qr] }
        viewModel.showEngagement(.nfc)
        XCTAssertEqual(viewModel.displayedEngagement, .qr)
        XCTAssertEqual(viewModel.qrPayload, "mdoc:stable")
        viewModel.dismiss()
        XCTAssertNil(viewModel.qrPayload)
        XCTAssertNil(viewModel.preferredEngagement)
    }

    @MainActor
    func testConnectingAndConsentRejectAllConnectionChanges() async throws {
        let session = FakeProximitySession()
        let client = FakeProximityWalletClient(session: session)
        let viewModel = ProximityPresentationViewModel(client: client, hostActions: FakeProximityHostActionExecutor())
        viewModel.start()
        try await chooseConnectionAndWaitForStart(viewModel, client: client, count: 1)
        for state in [WalletSDK.ProximityState.connecting([.qr(payload: "mdoc:stable")]), .reviewRequired(combinedProximityReview())] {
            await session.emit(state)
            try await waitUntil { viewModel.sessionState == state }
            viewModel.showEngagement(.qr)
            XCTAssertEqual(viewModel.sessionState, state)
            XCTAssertTrue(viewModel.engagementChoices.isEmpty)
            XCTAssertNil(viewModel.qrPayload)
            XCTAssertEqual(client.startCount, 1)
            let closeCount = await session.closeCount
            XCTAssertEqual(closeCount, 0)
        }
        XCTAssertFalse(viewModel.canApprove)
        viewModel.selectCredential(requestIndex: 0, credentialID: "payment-a")
        XCTAssertTrue(viewModel.canApprove)
        viewModel.dismiss()
    }

    @MainActor
    func testOptionalPermissionCanBeSkippedOnlyWithViableAlternative() async throws {
        for nfcAvailable in [false, true] {
            let session = FakeProximitySession()
            let capabilities = makeProximityCapabilities(bluetoothAvailable: false, nfcAvailable: nfcAvailable,
                bluetoothRemediation: [.requestBluetoothPermission])
            let client = FakeProximityWalletClient(session: session, capabilityResults: [capabilities])
            let host = FakeProximityHostActionExecutor()
            let viewModel = ProximityPresentationViewModel(client: client, hostActions: host)
            viewModel.start()
            try await waitUntil { viewModel.capabilities != nil }
            viewModel.continueWithAvailableConnection()
            if nfcAvailable { try await chooseConnectionAndWaitForStart(viewModel, client: client, count: 1) }
            else { XCTAssertEqual(client.startCount, 0) }
            XCTAssertTrue(host.actions.isEmpty)
            viewModel.dismiss()
        }
    }

    @MainActor
    func testModeRefreshKeepsConnectionLayoutWithoutOldQRCode() async throws {
        var mode = WalletDemoProximityApprovalMode.askEachTime
        let first = FakeProximitySession(suspendClose: true)
        let next = FakeProximitySession()
        let client = FakeProximityWalletClient(session: first, nextSession: next)
        let model = ProximityPresentationViewModel(client: client,
            configurationProvider: { WalletDemoProximityTransportProfile.defaultProfile.configuration.withApproval(mode.approval) }, hostActions: FakeProximityHostActionExecutor())
        model.start()
        try await chooseConnectionAndWaitForStart(model, client: client, count: 1)
        await first.emit(.engagementReady([.qr(payload: "mdoc:old"), .nfc]))
        try await waitUntil { model.canChangeApprovalMode }
        model.showEngagement(.qr)
        model.refreshPreferences()
        XCTAssertEqual(client.startCount, 1)
        mode = .prepareSharing
        model.refreshPreferences()
        try await waitUntilAsync { await first.closeCount == 1 }
        XCTAssertTrue(model.showsEngagement)
        XCTAssertTrue(model.refreshingEngagement)
        XCTAssertEqual(model.displayedEngagement, .qr)
        XCTAssertNil(model.qrPayload)
        XCTAssertFalse(model.canChangeApprovalMode)
        model.showEngagement(.nfc)
        model.refreshPreferences()
        XCTAssertEqual(model.displayedEngagement, .qr)
        XCTAssertEqual(model.approvalMode, .prepareSharing)
        XCTAssertEqual(client.startCount, 1)
        await first.resumeClose()
        try await chooseConnectionAndWaitForStart(model, client: client, count: 2)
        XCTAssertTrue(model.refreshingEngagement)
        guard case .prepareBeforeSharing = client.lastConfiguration?.approval else { return XCTFail("Expected preparation") }
        await next.emit(.engagementReady([.qr(payload: "mdoc:new"), .nfc]))
        try await waitUntil { model.canChangeApprovalMode }
        XCTAssertFalse(model.refreshingEngagement)
        XCTAssertEqual(model.qrPayload, "mdoc:new")
        await next.emit(.connecting([.nfc]))
        try await waitUntil { !model.showsEngagement }
        model.refreshPreferences()
        XCTAssertEqual(client.startCount, 2)
        model.dismiss()
    }

    @MainActor
    func testSavedTransportChangeReplacesOpenJourneyAndRemovesStaleChoicesImmediately() async throws {
        let profiles: [(WalletDemoProximityTransportProfile, WalletDemoProximityTransportProfile)] = [
            (.defaultProfile, .provisionalNfcV2Direct), (.provisionalNfcV2Direct, .defaultProfile),
        ]
        for (initial, target) in profiles {
            let first = FakeProximitySession(suspendClose: true)
            let next = FakeProximitySession()
            let client = FakeProximityWalletClient(session: first, nextSession: next)
            let wallet = WalletViewModel(walletID: "proximity-transport-fixture", walletClient: MockWalletClient(), proximityWalletClient: client)
            await wallet.readerTrustSettings.awaitPendingOperations()
            let previousProfile = wallet.proximityTransportProfile
            let previousMode = wallet.proximityApprovalMode
            wallet.proximityTransportProfile = initial
            wallet.proximityApprovalMode = .askEachTime
            let model = wallet.proximityPresentation
            defer {
                model.dismiss()
                wallet.proximityTransportProfile = previousProfile
                wallet.proximityApprovalMode = previousMode
            }
            model.start()
            try await chooseConnectionAndWaitForStart(model, client: client, count: 1)
            await first.emit(.engagementReady(initial == .defaultProfile ? [.qr(payload: "mdoc:old"), .nfc] : [.nfc]))
            try await waitUntil { model.canChangeApprovalMode }
            model.showEngagement(.qr)
            // No mounted view or event-loop turn is needed to invalidate the old QR/choices.
            wallet.proximityTransportProfile = target
            XCTAssertFalse(model.showsEngagement)
            XCTAssertTrue(model.engagementChoices.isEmpty)
            XCTAssertNil(model.qrPayload)
            try await waitUntilAsync { await first.closeCount == 1 }
            XCTAssertEqual(client.startCount, 1)
            await first.resumeClose()
            try await chooseConnectionAndWaitForStart(model, client: client, count: 2)
            XCTAssertEqual(client.lastConfiguration?.session, target.configuration.session)
            await next.emit(.engagementReady(target == .defaultProfile ? [.qr(payload: "mdoc:new"), .nfc] : [.nfc]))
            try await waitUntil { model.canChangeApprovalMode }
            XCTAssertEqual(model.engagementChoices.contains(.qr), target == .defaultProfile)
            model.refreshPreferences()
            XCTAssertEqual(client.startCount, 2)
        }
    }

    @MainActor
    func testSavedModeChangeInvalidatesQRCodeSynchronouslyWithoutMountedView() async throws {
        let first = FakeProximitySession(suspendClose: true)
        let client = FakeProximityWalletClient(session: first)
        let wallet = WalletViewModel(walletID: "proximity-mode-latency-fixture", walletClient: MockWalletClient(), proximityWalletClient: client)
        await wallet.readerTrustSettings.awaitPendingOperations()
        let previousMode = wallet.proximityApprovalMode
        wallet.proximityApprovalMode = .askEachTime
        let model = wallet.proximityPresentation
        defer { model.dismiss(); wallet.proximityApprovalMode = previousMode }
        model.start()
        try await chooseConnectionAndWaitForStart(model, client: client, count: 1)
        await first.emit(.engagementReady([.qr(payload: "mdoc:old"), .nfc]))
        try await waitUntil { model.canChangeApprovalMode }
        model.showEngagement(.qr)
        wallet.proximityApprovalMode = .prepareSharing
        XCTAssertNil(model.qrPayload)
        XCTAssertTrue(model.refreshingEngagement)
        XCTAssertEqual(model.approvalMode, .prepareSharing)
        try await waitUntilAsync { await first.closeCount == 1 }
        model.dismiss()
        await first.resumeClose()
    }

    @MainActor
    func testSettingsChangedDuringStartupReplaceBlockedPreflightBeforeStartingSession() async throws {
        var profile = WalletDemoProximityTransportProfile.defaultProfile
        var mode = WalletDemoProximityApprovalMode.askEachTime
        let client = FakeProximityWalletClient(session: FakeProximitySession(), capabilityResults: [
            makeProximityCapabilities(bluetoothAvailable: false, nfcAvailable: false,
                bluetoothRemediation: [.requestBluetoothPermission]),
            makeProximityCapabilities(),
        ])
        let model = ProximityPresentationViewModel(client: client,
            configurationProvider: { profile.configuration.withApproval(mode.approval) },
            hostActions: FakeProximityHostActionExecutor())
        model.start()
        profile = .provisionalNfcV2Direct
        mode = .prepareSharing
        try await waitUntil { !model.pendingEngagementChoices.isEmpty }
        XCTAssertEqual(client.capabilityCallCount, 2)
        XCTAssertEqual(client.startCount, 0)
        try await chooseConnectionAndWaitForStart(model, client: client)
        XCTAssertEqual(client.lastConfiguration?.session, profile.configuration.session)
        guard case .prepareBeforeSharing = client.lastConfiguration?.approval else { return XCTFail("Startup lost preference") }
        model.dismiss()
    }

    @MainActor
    func testModeRefreshLeavesNFCAvailableForExplicitNewSheet() async throws {
        var mode = WalletDemoProximityApprovalMode.askEachTime
        let first = FakeProximitySession()
        let next = FakeProximitySession()
        let client = FakeProximityWalletClient(session: first, nextSession: next)
        let model = ProximityPresentationViewModel(client: client,
            configurationProvider: { WalletDemoProximityTransportProfile.defaultProfile.configuration.withApproval(mode.approval) }, hostActions: FakeProximityHostActionExecutor())
        model.start()
        try await chooseConnectionAndWaitForStart(model, client: client, count: 1)
        await first.emit(.engagementReady([.nfc]))
        try await waitUntil { model.canChangeApprovalMode }
        model.showEngagement(.nfc)
        try await waitUntilAsync { await first.presentNfcCalls == 1 }
        mode = .prepareSharing
        model.refreshPreferences()
        try await waitUntil { !model.pendingEngagementChoices.isEmpty }
        XCTAssertEqual(client.startCount, 1)
        XCTAssertNil(model.displayedEngagement)
        let presentations = await next.presentNfcCalls
        XCTAssertEqual(presentations, 0)
        model.showEngagement(.nfc)
        try await waitUntil { client.startCount == 2 }
        await next.emit(.engagementReady([.nfc]))
        try await waitUntilAsync { await next.presentNfcCalls == 1 }
        model.dismiss()
    }

    @MainActor
    func testDismissDuringModeRefreshDoesNotStartReplacement() async throws {
        var mode = WalletDemoProximityApprovalMode.askEachTime
        let session = FakeProximitySession(suspendClose: true)
        let client = FakeProximityWalletClient(session: session)
        let model = ProximityPresentationViewModel(client: client,
            configurationProvider: { WalletDemoProximityTransportProfile.defaultProfile.configuration.withApproval(mode.approval) }, hostActions: FakeProximityHostActionExecutor())
        model.start()
        try await chooseConnectionAndWaitForStart(model, client: client, count: 1)
        await session.emit(.engagementReady([.qr(payload: "mdoc:old")]))
        try await waitUntil { model.canChangeApprovalMode }
        mode = .prepareSharing
        model.refreshPreferences()
        try await waitUntilAsync { await session.closeCount == 1 }
        model.cancel()
        await session.resumeClose()
        try await Task.sleep(nanoseconds: 100_000_000)
        XCTAssertFalse(model.showsEngagement)
        XCTAssertFalse(model.active)
        XCTAssertEqual(client.startCount, 1)
    }

    @MainActor
    func testSavedPreferenceReachesMountedSharingScreenAndSurvivesCompletion() async throws {
        let first = FakeProximitySession(suspendClose: true)
        let next = FakeProximitySession()
        let client = FakeProximityWalletClient(session: first, nextSession: next)
        let wallet = WalletViewModel(walletID: "proximity-preference-fixture", walletClient: MockWalletClient(), proximityWalletClient: client)
        await wallet.readerTrustSettings.awaitPendingOperations()
        let previousMode = wallet.proximityApprovalMode
        wallet.proximityApprovalMode = .askEachTime
        wallet.selectedTab = .present
        wallet.dismissStatus()
        let model = wallet.proximityPresentation
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let previousWindow = scene.windows.first { $0.isKeyWindow }
        let window = UIWindow(windowScene: scene)
        window.rootViewController = UIHostingController(rootView: PresentView(viewModel: wallet))
        window.makeKeyAndVisible()
        defer {
            model.dismiss()
            wallet.proximityApprovalMode = previousMode
            window.isHidden = true
            previousWindow?.makeKeyAndVisible()
        }
        func capture(_ name: String) async throws {
            try await Task.sleep(nanoseconds: 500_000_000)
            window.layoutIfNeeded()
            let image = UIGraphicsImageRenderer(bounds: window.bounds).image { _ in
                XCTAssertTrue(window.drawHierarchy(in: window.bounds, afterScreenUpdates: true))
            }
            let attachment = XCTAttachment(image: image)
            attachment.name = name
            attachment.lifetime = .keepAlways
            add(attachment)
        }
        model.start()
        try await chooseConnectionAndWaitForStart(model, client: client, count: 1)
        try await capture("native-startup-ready-preflight")
        await first.emit(.engagementReady([.qr(payload: "mdoc:old"), .nfc]))
        try await waitUntil { model.canChangeApprovalMode }
        model.showEngagement(.qr)
        try await capture("native-before-preference-refresh")
        wallet.proximityApprovalMode = .prepareSharing
        XCTAssertNil(model.qrPayload)
        XCTAssertTrue(model.refreshingEngagement)
        try await capture("native-during-preference-refresh")
        try await waitUntilAsync { await first.closeCount == 1 }
        XCTAssertEqual(model.approvalMode, .prepareSharing)
        XCTAssertEqual(DemoSharingSettings.proximityApprovalMode(
            appGroupIdentifier: IdentityDocumentSharedConfiguration.appGroupIdentifier), .prepareSharing)
        await first.resumeClose()
        try await chooseConnectionAndWaitForStart(model, client: client, count: 2)
        await next.emit(.engagementReady([.qr(payload: "mdoc:new"), .nfc]))
        try await waitUntil { model.canChangeApprovalMode }
        await next.emit(.completed(exchanges: 1, declined: false))
        try await waitUntil { model.isTerminal }
        model.dismiss()
        model.start()
        try await chooseConnectionAndWaitForStart(model, client: client, count: 3)
        XCTAssertEqual(wallet.proximityApprovalMode, .prepareSharing)
        XCTAssertEqual(model.approvalMode, .prepareSharing)
        guard case .prepareBeforeSharing = client.lastConfiguration?.approval else { return XCTFail("Next share lost preference") }
    }

    @MainActor
    func testRetryUsesPreferenceChangedDuringPreviousExchange() async throws {
        var mode = WalletDemoProximityApprovalMode.askEachTime
        var profile = WalletDemoProximityTransportProfile.defaultProfile
        let session = FakeProximitySession()
        let client = FakeProximityWalletClient(session: session)
        let model = ProximityPresentationViewModel(client: client,
            configurationProvider: { profile.configuration.withApproval(mode.approval) },
            hostActions: FakeProximityHostActionExecutor())
        model.start()
        try await chooseConnectionAndWaitForStart(model, client: client, count: 1)
        await session.emit(.connecting([.nfc]))
        try await waitUntil { model.sessionState == .connecting([.nfc]) }
        mode = .prepareSharing
        profile = .provisionalNfcV2Direct
        model.refreshPreferences()
        XCTAssertEqual(client.startCount, 1)
        await session.emit(.completed(exchanges: 1, declined: false))
        try await waitUntil { model.isTerminal }
        model.restart()
        try await chooseConnectionAndWaitForStart(model, client: client, count: 2)
        XCTAssertEqual(model.approvalMode, .prepareSharing)
        XCTAssertEqual(client.lastConfiguration?.session, profile.configuration.session)
        guard case .prepareBeforeSharing = client.lastConfiguration?.approval else { return XCTFail("Retry lost preference") }
        model.dismiss()
    }

    @MainActor
    func testRetryWaitsForCleanupBeforeStartingFreshSession() async throws {
        let session = FakeProximitySession(suspendClose: true)
        let client = FakeProximityWalletClient(session: session)
        let viewModel = ProximityPresentationViewModel(client: client, hostActions: FakeProximityHostActionExecutor())
        viewModel.start()
        try await chooseConnectionAndWaitForStart(viewModel, client: client, count: 1)
        let initialConfiguration = client.lastConfiguration
        await session.emit(.failed(.init(category: .transport, code: "nfc_failed",
            message: "Connection failed", recovery: .startNewSession)))
        try await waitUntil { viewModel.isTerminal }
        viewModel.restart()
        try await waitUntilAsync { await session.closeCount == 1 }
        XCTAssertEqual(client.startCount, 1)
        XCTAssertNil(viewModel.review)
        await session.resumeClose()
        try await chooseConnectionAndWaitForStart(viewModel, client: client, count: 2)
        XCTAssertEqual(client.lastConfiguration?.session, initialConfiguration?.session)
        viewModel.dismiss()
    }

    @MainActor
    func testTerminalNfcDenialRetainsGuidanceAndUsesFreshSessionAfterSettings() async throws {
        let session = FakeProximitySession()
        let client = FakeProximityWalletClient(session: session)
        let host = FakeProximityHostActionExecutor(suspendAction: true)
        let viewModel = ProximityPresentationViewModel(client: client, hostActions: host)
        viewModel.start()
        try await chooseConnectionAndWaitForStart(viewModel, client: client, count: 1)
        await session.emit(.failed(.init(category: .capability, code: "nfc_access_not_accepted",
            message: "NFC access was not accepted", recovery: .startNewSession,
            remediationActions: [.openApplicationSettings])))
        try await waitUntil { viewModel.isTerminal }
        viewModel.remediate(.openApplicationSettings)
        try await waitUntil { host.actions == [.openApplicationSettings] }
        let closeCount = await session.closeCount
        XCTAssertEqual(closeCount, 1)
        XCTAssertEqual(client.startCount, 1)
        host.resumeAction()
        try await chooseConnectionAndWaitForStart(viewModel, client: client, count: 2)
        let actions = await session.actions
        XCTAssertTrue(actions.isEmpty)
        viewModel.dismiss()
    }

    @MainActor
    func testNoDataIsTerminalAndKeepsFinalExchangeUntilDismissal() async throws {
        let session = FakeProximitySession()
        let client = FakeProximityWalletClient(session: session)
        let viewModel = ProximityPresentationViewModel(client: client, hostActions: FakeProximityHostActionExecutor())
        viewModel.start()
        try await chooseConnectionAndWaitForStart(viewModel, client: client, count: 1)
        let summary = try WalletSDK.ProximityUnsatisfiedRequest(documents: [
            .init(requestIndex: 0, documentType: "org.example.photoid", requestedElements: [
                .init(namespace: "org.example.identity", elementIdentifier: "portrait", intentToRetain: true, satisfiesRequestedElements: []),
            ]),
        ])
        await session.emit(.noData(exchange: 2, unsatisfiedRequest: summary))
        try await waitUntil { viewModel.isTerminal }
        XCTAssertEqual(viewModel.sessionState, .noData(exchange: 2, unsatisfiedRequest: summary))
        XCTAssertFalse(viewModel.canApprove)
        XCTAssertNil(viewModel.review)
        try await captureNoDataScreen(viewModel, name: "nearby-unmatched-request-native-ios")
        viewModel.dismiss()
        XCTAssertNil(viewModel.sessionState)
    }

    @MainActor
    private func captureNoDataScreen(_ viewModel: ProximityPresentationViewModel, name: String) async throws {
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let previousWindow = scene.windows.first(where: \.isKeyWindow)
        let window = UIWindow(windowScene: scene)
        window.frame = CGRect(x: 0, y: 0, width: 393, height: 852)
        let host = UIHostingController(rootView: NavigationView {
            ProximityPresentationView(viewModel: viewModel, approvalMode: .constant(.askEachTime), credentialDetailsByID: [:])
                .navigationTitle("Share nearby").navigationBarTitleDisplayMode(.inline)
        }.navigationViewStyle(.stack))
        window.rootViewController = host
        window.makeKeyAndVisible()
        defer { window.isHidden = true; previousWindow?.makeKeyAndVisible() }
        host.view.layoutIfNeeded()
        await Task.yield()
        let image = UIGraphicsImageRenderer(bounds: window.bounds).image { _ in
            XCTAssertTrue(window.drawHierarchy(in: window.bounds, afterScreenUpdates: true))
        }
        let attachment = XCTAttachment(image: image)
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
    }

    @MainActor
    func testUnsatisfiedRequestEvidenceMatrix() async throws {
        func document(_ index: Int, _ type: String, _ namespace: String, _ fields: [String], retain: Bool = false) throws -> WalletSDK.ProximityUnsatisfiedDocument {
            try .init(requestIndex: index, documentType: type, requestedElements: fields.map {
                .init(namespace: namespace, elementIdentifier: $0, intentToRetain: retain, satisfiesRequestedElements: [])
            })
        }
        let cases: [(String, [WalletSDK.ProximityUnsatisfiedDocument])] = [
            ("N1", [try document(0, "unknown.document", "org.iso.18013.5.1", ["given_name"])]),
            ("N2", [try document(0, "org.iso.18013.5.1.mDL", "unknown.namespace", ["given_name"])]),
            ("N3", [try document(0, "org.iso.18013.5.1.mDL", "org.iso.18013.5.1", ["given_name", "family_name"]),
                    try document(1, "missing.document", "namespace", ["name"])]),
            ("N4", [try document(0, "missing.document", "first.namespace", ["名", "age"], retain: true),
                    try .init(requestIndex: 1, documentType: "missing.document", requestedElements: [
                        .init(namespace: "second.namespace", elementIdentifier: "portrait", intentToRetain: false, satisfiesRequestedElements: []),
                        .init(namespace: "third.namespace", elementIdentifier: "address", intentToRetain: false, satisfiesRequestedElements: [])])]),
            ("nearby-unmatched-large-initial", try (0..<6).map { try document($0, "document-\($0)", "namespace", (0..<21).map { "field_\($0)" }) }),
        ]
        for (name, documents) in cases {
            let session = FakeProximitySession()
            let client = FakeProximityWalletClient(session: session)
            let viewModel = ProximityPresentationViewModel(client: client, hostActions: FakeProximityHostActionExecutor())
            viewModel.start()
            try await chooseConnectionAndWaitForStart(viewModel, client: client, count: 1)
            let summary = try WalletSDK.ProximityUnsatisfiedRequest(documents: documents)
            await session.emit(.noData(exchange: 2, unsatisfiedRequest: summary))
            try await waitUntil { viewModel.isTerminal }
            XCTAssertEqual(viewModel.sessionState, .noData(exchange: 2, unsatisfiedRequest: summary))
            XCTAssertFalse(viewModel.canApprove)
            XCTAssertNil(viewModel.review)
            try await captureNoDataScreen(viewModel, name: name)
            viewModel.dismiss()
            XCTAssertNil(viewModel.sessionState)
        }
    }

    @MainActor
    func testActualConnectedRouteSurvivesSkippedConnectingStateAndCompletion() async throws {
        let route = WalletSDK.ProximityConnectedRoute(engagement: .nfc, transport: .bluetoothLowEnergy)
        let session = FakeProximitySession(connectedRoute: route)
        let client = FakeProximityWalletClient(session: session)
        let viewModel = ProximityPresentationViewModel(client: client, hostActions: FakeProximityHostActionExecutor())
        viewModel.start()
        try await chooseConnectionAndWaitForStart(viewModel, client: client, count: 1)
        await session.emit(.awaitingRequest(exchange: 1))
        try await waitUntil { viewModel.connectedRoute == route }
        await session.emit(.completed(exchanges: 1, declined: false))
        try await waitUntil { viewModel.isTerminal }
        XCTAssertEqual(viewModel.connectedRoute, route)
        viewModel.dismiss()
        XCTAssertNil(viewModel.connectedRoute)
    }


}

private func fixtureSubmission(_ review: WalletSDK.ProximityReview) throws -> WalletSDK.ProximitySubmission {
    try .init(documents: review.documents.map { document in
        let credential = document.credentialOptions[0]
        return try .init(requestIndex: document.requestIndex, credentialID: credential.credentialID,
            disclosedElements: Set(try credential.requestedElements.map {
                try .init(namespace: $0.namespace, elementIdentifier: $0.elementIdentifier)
            }))
    })
}

private func combinedProximityReview(exchange: Int = 1) -> WalletSDK.ProximityReview {
    let familyName = WalletSDK.ProximityRequestedElement(
        namespace: "org.iso.18013.5.1",
        elementIdentifier: "family_name",
        intentToRetain: true,
        satisfiesRequestedElements: []
    )
    let eligibility = WalletSDK.ProximityRequestedElement(
        namespace: "org.waltid.example.proof",
        elementIdentifier: "eligible",
        intentToRetain: false,
        satisfiesRequestedElements: []
    )
    func credential(
        id: String,
        label: String,
        elements: [WalletSDK.ProximityRequestedElement]
    ) -> WalletSDK.ProximityCredentialOption {
        WalletSDK.ProximityCredentialOption(
            credentialID: id,
            label: label,
            issuer: "Example issuer",
            validUntil: .distantFuture,
            deviceAuthentication: .signature,
            requestedElements: elements
        )
    }
    return WalletSDK.ProximityReview(
        reviewID: WalletSDK.ProximityReviewID(value: UUID().uuidString),
        exchange: exchange,
        documents: [
            WalletSDK.ProximityDocumentReview(
                requestIndex: 0,
                documentType: "org.waltid.example.payment",
                credentialOptions: [
                    credential(id: "payment-a", label: "Payment credential A", elements: [familyName]),
                    credential(id: "payment-b", label: "Payment credential B", elements: [familyName]),
                ]
            ),
            WalletSDK.ProximityDocumentReview(
                requestIndex: 1,
                documentType: "org.waltid.example.proof",
                credentialOptions: [
                    credential(id: "proof-credential", label: "Proof of eligibility", elements: [eligibility])
                ]
            ),
        ],
        readerAuthentication: [],
        readerAuthenticationSummary: .absent, trustedReaderName: nil,
        useCases: [],
        applicationAuthorizations: [],
        issuerClaimsJSON: [
            "payment-a": #"{"org.iso.18013.5.1":{"family_name":"Example"}}"#,
            "proof-credential": #"{"org.waltid.example":{"eligible":true}}"#
        ]
    )

}

@MainActor
private final class FakeProximityWalletClient: ProximityWalletClient {
    private let session: any DemoProximityPresentationSession
    private let nextSession: (any DemoProximityPresentationSession)?
    private let suspendStart: Bool
    private let capabilityResults: [WalletSDK.ProximityCapabilities]
    private var startContinuation: CheckedContinuation<Void, Never>?
    private(set) var capabilityCallCount = 0
    private(set) var startCount = 0
    private(set) var configurations: [WalletSDK.ProximityConfiguration] = []
    var lastConfiguration: WalletSDK.ProximityConfiguration? { configurations.last }

    init(
        session: any DemoProximityPresentationSession,
        nextSession: (any DemoProximityPresentationSession)? = nil,
        suspendStart: Bool = false,
        capabilityResults: [WalletSDK.ProximityCapabilities] = [makeProximityCapabilities()]
    ) {
        self.session = session
        self.nextSession = nextSession
        self.suspendStart = suspendStart
        self.capabilityResults = capabilityResults
    }

    func proximityPresentationCapabilities(
        configuration: WalletSDK.ProximityConfiguration
    ) async throws -> WalletSDK.ProximityCapabilities {
        let index = min(capabilityCallCount, capabilityResults.count - 1)
        capabilityCallCount += 1
        return capabilityResults[index]
    }

    func startProximityPresentation(
        configuration: WalletSDK.ProximityConfiguration
    ) async throws -> any DemoProximityPresentationSession {
        startCount += 1
        configurations.append(configuration)
        if suspendStart {
            await withCheckedContinuation { startContinuation = $0 }
        }
        return startCount > 1 ? nextSession ?? session : session
    }

    func resumeStart() {
        let continuation = startContinuation
        startContinuation = nil
        continuation?.resume()
    }
}

private extension Collection {
    var single: Element? { count == 1 ? first : nil }
}

private actor FakeProximitySession: DemoProximityPresentationSession {
    nonisolated let delivery: WalletSDK.ProximityDelivery
    nonisolated let presentment = FakePresentmentState()
    nonisolated let connectedRoute: WalletSDK.ProximityConnectedRoute?
    private var suspendClose: Bool
    private let actionResult: WalletSDK.ProximityActionResult
    private var closeContinuation: CheckedContinuation<Void, Never>?
    nonisolated var systemPresentationActive: Bool { presentment.active }
    nonisolated let states: AsyncStream<WalletSDK.ProximityState>
    private let continuation: AsyncStream<WalletSDK.ProximityState>.Continuation
    private(set) var actions: [WalletSDK.ProximityAction] = []
    private(set) var closeCount = 0
    private(set) var presentNfcCalls = 0

    func presentNfc() async { presentNfcCalls += 1 }

    init(suspendClose: Bool = false, connectedRoute: WalletSDK.ProximityConnectedRoute? = nil,
         actionResult: WalletSDK.ProximityActionResult = .accepted,
         delivery: WalletSDK.ProximityDelivery = .init(receipts: [], unconfirmedExchange: nil)) {
        self.delivery = delivery
        self.suspendClose = suspendClose
        self.actionResult = actionResult
        self.connectedRoute = connectedRoute
        var continuation: AsyncStream<WalletSDK.ProximityState>.Continuation!
        states = AsyncStream { continuation = $0 }
        self.continuation = continuation
    }

    func emit(_ state: WalletSDK.ProximityState) {
        continuation.yield(state)
    }

    func dispatch(_ action: WalletSDK.ProximityAction) async throws -> WalletSDK.ProximityActionResult {
        actions.append(action)
        return actionResult
    }

    func close() async {
        closeCount += 1
        if suspendClose { await withCheckedContinuation { closeContinuation = $0 } }
        continuation.finish()
    }

    func resumeClose() {
        suspendClose = false
        let continuation = closeContinuation
        closeContinuation = nil
        continuation?.resume()
    }
}

@MainActor
private final class FakeProximityHostActionExecutor: ProximityHostActionExecutor {
    private(set) var actions: [WalletSDK.ProximityRemediationAction] = []
    private var suspendAction: Bool
    private var continuation: CheckedContinuation<Void, Never>?

    init(suspendAction: Bool = false) { self.suspendAction = suspendAction }

    func resumeAction() {
        suspendAction = false
        let pending = continuation
        continuation = nil
        pending?.resume()
    }

    func perform(
        _ action: WalletSDK.ProximityRemediationAction
    ) async -> WalletSDK.ProximityHostActionResult {
        actions.append(action)
        if suspendAction { await withCheckedContinuation { continuation = $0 } }
        return .completed
    }
}

private func makeProximityCapabilities(
    bluetoothAvailable: Bool = true,
    nfcAvailable: Bool = true,
    bluetoothRemediation: [WalletSDK.ProximityRemediationAction] = [],
    unavailableMessage: String = "The selected test capability is unavailable"
) -> WalletSDK.ProximityCapabilities {
    func capability(
        available: Bool,
        selected: Bool,
        remediation: [WalletSDK.ProximityRemediationAction] = []
    ) -> WalletSDK.ProximityTransportCapability {
        WalletSDK.ProximityTransportCapability(
            implemented: true,
            profilePermitted: true,
            runtime: !selected ? .notChecked : available ? .available : .unavailable(
                WalletSDK.ProximityError(
                    category: .capability,
                    code: "test_unavailable",
                    message: unavailableMessage,
                    recovery: remediation.isEmpty ? .none : .retryPrerequisites
                ),
                remediationActions: remediation
            ),
            selected: selected
        )
    }

    return WalletSDK.ProximityCapabilities(
        profile: .iso180135Edition2DIS2026,
        session: WalletDemoProximityTransportProfile.defaultProfile.configuration.session,
        qrEngagement: capability(available: true, selected: true),
        nfcEngagement: capability(available: true, selected: true),
        bluetoothLowEnergy: capability(
            available: bluetoothAvailable,
            selected: true,
            remediation: bluetoothRemediation
        ),
        nfcRetrieval: capability(available: nfcAvailable, selected: true),
        nfcV2Retrieval: capability(available: false, selected: false),
        wifiAwareRetrieval: capability(available: false, selected: false)
    )
}

@MainActor
private func chooseConnectionAndWaitForStart(
    _ model: ProximityPresentationViewModel,
    client: FakeProximityWalletClient,
    count: Int = 1
) async throws {
    try await waitUntil { client.startCount == count || !model.pendingEngagementChoices.isEmpty }
    if client.startCount != count {
        let choices = model.pendingEngagementChoices
        model.showEngagement(try XCTUnwrap(choices.contains(.qr) ? .qr : choices.first))
    }
    try await waitUntil { client.startCount == count }
}

@MainActor
private func waitUntil(
    timeout: TimeInterval = 2,
    condition: @escaping @MainActor () -> Bool
) async throws {
    let deadline = Date().addingTimeInterval(timeout)
    while !condition() {
        if Date() >= deadline { XCTFail("Timed out waiting for condition"); return }
        try await Task.sleep(nanoseconds: 10_000_000)
    }
}

private func waitUntilAsync(
    timeout: TimeInterval = 2,
    condition: @escaping () async -> Bool
) async throws {
    let deadline = Date().addingTimeInterval(timeout)
    while !(await condition()) {
        if Date() >= deadline { XCTFail("Timed out waiting for condition"); return }
        try await Task.sleep(nanoseconds: 10_000_000)
    }
}

private final class FakePresentmentState: @unchecked Sendable {
    private let lock = NSLock()
    private var value = false
    var active: Bool {
        lock.lock()
        defer { lock.unlock() }
        return value
    }
    func setActive(_ value: Bool) {
        lock.lock()
        self.value = value
        lock.unlock()
    }
}

private struct FakeSharingPlanBridge: ProximitySharingPlanBridge {
    let sharing: WalletSDK.ProximityPreparedSharing
    var isExpired: Bool { false }
    func approveStatusReviewed(_ submission: WalletSDK.ProximitySubmission, reviewedStatus: [String: String]) throws -> WalletSDK.ProximityPreparationResult {
        throw WalletError.internalFailure("Preparation fixture does not support reviewed approval")
    }
    func approve(_ submission: WalletSDK.ProximitySubmission) throws -> WalletSDK.ProximityPreparationResult {
        .prepared(sharing)
    }
}

private actor FakePreparedSharingBridge: ProximityPreparedSharingBridge {
    nonisolated let remainingSeconds = 60
    private(set) var revoked = false
    func revoke() { revoked = true }
}

/// Reuses the behavior suite's fake session; visual tests never start Bluetooth or NFC.
@MainActor
func makeWalletVisualProximityModel(qrPayload: String) async throws -> WalletViewModel {
    let session = FakeProximitySession()
    let client = FakeProximityWalletClient(session: session)
    let wallet = WalletViewModel(
        walletID: "visual-nearby", signingProtectionStore: InMemoryWalletDemoSigningProtectionStore(),
        walletClient: MockWalletClient(), proximityWalletClient: client,
        readerTrustSettingsPersistence: InMemoryDemoReaderTrustSettingsPersistence(),
        identityDocumentRegistrationUpdate: {}, pinStore: InMemoryDemoPinStore()
    )
    await wallet.readerTrustSettings.awaitPendingOperations()
    wallet.isReady = true
    wallet.statusMessage = ""
    wallet.selectedTab = .present
    wallet.proximityPresentation.start()
    try await chooseConnectionAndWaitForStart(wallet.proximityPresentation, client: client, count: 1)
    await session.emit(.engagementReady([.qr(payload: qrPayload), .nfc]))
    try await waitUntil { wallet.proximityPresentation.qrPayload == qrPayload }
    return wallet
}

@MainActor
func makeWalletVisualProximityState(_ kind: String) async throws -> WalletViewModel {
    let fixtures = try WalletVisualFixtures()
    let fields = try fixtures.nearbyReviewData()
    func text(_ key: String) throws -> String { try XCTUnwrap(fields[key]) }
    let unsigned = kind.hasPrefix("reader.unsigned")
    let mixed = kind.hasPrefix("reader.mixed")
    let untrusted = kind.hasPrefix("reader.untrusted")
    func signature(index: Int, name: String, trusted: Bool) throws -> WalletSDK.ProximityReaderAuthentication {
        .init(scope: .wholeRequest, outcome: .valid(try .init(state: trusted ? .trusted : .validButUntrusted,
            certificatePath: trusted ? .valid : .unknownAuthority, displayName: name,
            reason: trusted ? nil : "The wallet does not trust this reader’s certificate authority.",
            authorityName: trusted ? "City reader CA" : nil)), authenticationIndex: index, readerIndex: index)
    }
    var statements = unsigned ? [] : [try signature(index: 0, name: text("reader"), trusted: !untrusted)]
    if mixed { statements.append(try signature(index: 1, name: "Visitor desk", trusted: false)) }
    let review = WalletSDK.ProximityReview(reviewID: try .init(value: text("id")), exchange: 1,
        documents: [.init(requestIndex: 0, documentType: try text("docType"), credentialOptions: [
            .init(credentialID: try text("credentialId"), label: try text("title"), issuer: try text("issuer"),
                validUntil: Date(timeIntervalSince1970: 1_893_456_000), deviceAuthentication: .signature,
                requestedElements: [.init(namespace: try text("namespace"), elementIdentifier: try text("element"),
                    intentToRetain: true, satisfiesRequestedElements: [])])])],
        readerAuthentication: statements, readerAuthenticationSummary: unsigned ? .absent : untrusted ? .validButUntrusted : .trusted,
        trustedReaderName: unsigned || mixed || untrusted ? nil : try text("reader"), useCases: [], applicationAuthorizations: [])
    let receipt = WalletSDK.ProximitySharingReceipt(review: review, submission: try fixtureSubmission(review),
        approvalTiming: .beforeConnection, completedAt: try XCTUnwrap(ISO8601DateFormatter().date(from: text("completedAt"))))
    let previous = ["delivery.previous", "delivery.both", "receipt"].contains(kind)
    let uncertain = ["delivery.uncertain", "delivery.both"].contains(kind)
    let session = FakeProximitySession(delivery: .init(receipts: previous ? [receipt] : [],
        unconfirmedExchange: uncertain ? (previous ? 2 : 1) : nil))
    let client = FakeProximityWalletClient(session: session, capabilityResults: [kind == "permission"
        ? makeProximityCapabilities(bluetoothAvailable: false, nfcAvailable: false,
            bluetoothRemediation: [.requestBluetoothPermission], unavailableMessage: try text("permissionMessage"))
        : makeProximityCapabilities()])
    let wallet = WalletViewModel(walletID: "visual-nearby-\(kind)", signingProtectionStore: InMemoryWalletDemoSigningProtectionStore(),
        walletClient: MockWalletClient(), proximityWalletClient: client,
        readerTrustSettingsPersistence: InMemoryDemoReaderTrustSettingsPersistence(),
        identityDocumentRegistrationUpdate: {}, pinStore: InMemoryDemoPinStore())
    await wallet.readerTrustSettings.awaitPendingOperations()
    wallet.isReady = true
    wallet.statusMessage = ""
    wallet.selectedTab = .present
    wallet.credentials = [CredentialSummary(try fixtures.nearbyCredential())]
    wallet.proximityPresentation.start()
    if kind == "permission" {
        try await waitUntil { wallet.proximityPresentation.sessionState != nil }
        return wallet
    }
    try await chooseConnectionAndWaitForStart(wallet.proximityPresentation, client: client, count: 1)
    let state: WalletSDK.ProximityState
    switch kind {
    case _ where kind == "review" || kind.hasPrefix("reader."): state = .reviewRequired(review)
    case "delivery.previous": state = .completed(exchanges: 2, declined: true, receipt: nil)
    case "delivery.uncertain", "delivery.both": state = .failed(.init(category: .transport, code: "send_failed",
        message: "The connection closed while sending data.", recovery: .startNewSession))
    case "expired": state = .failed(.init(category: .policy, code: "prepared_sharing_expired",
        message: try text("expiredMessage"), recovery: .startNewSession))
    case "receipt": state = .completed(exchanges: 1, declined: false, receipt: receipt)
    default: throw NSError(domain: "Unknown nearby fixture", code: 1)
    }
    await session.emit(state)
    try await waitUntil { wallet.proximityPresentation.sessionState == state }
    return wallet
}
