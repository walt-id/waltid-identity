import XCTest
@testable import WalletDemoIdentityDocumentSupport
import WalletSDK

/// Registration planning and serialized application of provider updates.
final class IdentityDocumentRegistrationPlanTests: XCTestCase {
    private let mdl = "org.iso.18013.5.1.mDL"
    private let pid = "eu.europa.ec.eudi.pid.1"
    private var supported: Set<String> { [mdl, pid] }

    func testProviderUpdatesDoNotOverlapWhileAwaitingAuthorization() async throws {
        let queue = RegistrationReconciliationQueue()
        let registrations = SuspendedRegistrations()
        var updates: [Task<RegistrationPlan, Error>] = []
        for _ in 0..<5 {
            updates.append(await queue.enqueue(namespace: "wallet") {
                await registrations.reconcile()
            })
        }
        for update in updates { _ = try await update.value }
        let result = await registrations.result
        XCTAssertEqual(result.maximumConcurrentUpdates, 1)
        XCTAssertEqual(result.completedUpdates, 5, "Changes arriving during authorization must still be applied")
    }

    func testFailedProviderUpdateDoesNotBlockLaterChanges() async throws {
        let queue = RegistrationReconciliationQueue()
        let failed = await queue.enqueue(namespace: "wallet") {
            throw IdentityDocumentSupportFailure.missingDesiredRegistrations("wallet")
        }
        let next = await queue.enqueue(namespace: "wallet") {
            RegistrationPlan(toAdd: [], toRemove: ["removed-credential"])
        }
        do {
            _ = try await failed.value
            XCTFail("The caller must receive the original failure")
        } catch {
            XCTAssertEqual(error as? IdentityDocumentSupportFailure, .missingDesiredRegistrations("wallet"))
        }
        let plan = try await next.value
        XCTAssertEqual(plan.toRemove, ["removed-credential"])
    }

    func testEmptyStoreAddsEveryDesiredRegistration() {
        let plan = reconciliationPlan(
            desired: [
                DesiredRegistration(documentIdentifier: "walt-demo.mdoc.a", documentType: mdl),
                DesiredRegistration(documentIdentifier: "walt-demo.mdoc.b", documentType: pid),
            ],
            existing: [],
            supportedDocumentTypes: supported
        )

        XCTAssertEqual(plan.toAdd.map(\.documentIdentifier), ["walt-demo.mdoc.a", "walt-demo.mdoc.b"])
        XCTAssertTrue(plan.toRemove.isEmpty)
    }

    func testExactMatchIsANoOp() {
        let plan = reconciliationPlan(
            desired: [DesiredRegistration(documentIdentifier: "walt-demo.mdoc.a", documentType: mdl)],
            existing: [ExistingRegistration(documentIdentifier: "walt-demo.mdoc.a", documentType: mdl)],
            supportedDocumentTypes: supported
        )

        XCTAssertTrue(plan.isEmpty, "Reconciling an unchanged wallet must not touch Apple's store")
    }

    func testDeletedCredentialRemovesOnlyItsRegistration() {
        let plan = reconciliationPlan(
            desired: [DesiredRegistration(documentIdentifier: "walt-demo.mdoc.a", documentType: mdl)],
            existing: [
                ExistingRegistration(documentIdentifier: "walt-demo.mdoc.a", documentType: mdl),
                ExistingRegistration(documentIdentifier: "walt-demo.mdoc.b", documentType: mdl),
            ],
            supportedDocumentTypes: supported
        )

        XCTAssertTrue(plan.toAdd.isEmpty)
        XCTAssertEqual(plan.toRemove, ["walt-demo.mdoc.b"])
    }

    func testDoctypeChangeUnderTheSameIdentifierIsAReplacement() {
        let plan = reconciliationPlan(
            desired: [DesiredRegistration(documentIdentifier: "walt-demo.mdoc.a", documentType: pid)],
            existing: [ExistingRegistration(documentIdentifier: "walt-demo.mdoc.a", documentType: mdl)],
            supportedDocumentTypes: supported
        )

        XCTAssertEqual(plan.toRemove, ["walt-demo.mdoc.a"], "Apple has no update operation, so the stale registration must go")
        XCTAssertEqual(plan.toAdd.map(\.documentType), [pid])
    }

    func testTwoCredentialsOfTheSameDoctypeStayTwoRegistrations() {
        let plan = reconciliationPlan(
            desired: [
                DesiredRegistration(documentIdentifier: "walt-demo.mdoc.a", documentType: mdl),
                DesiredRegistration(documentIdentifier: "walt-demo.mdoc.b", documentType: mdl),
            ],
            existing: [],
            supportedDocumentTypes: supported
        )

        XCTAssertEqual(plan.toAdd.count, 2, "Registrations are per credential, not per doctype")
    }

    func testUnsupportedDoctypeIsFilteredOutRatherThanRegistered() {
        let plan = reconciliationPlan(
            desired: [
                DesiredRegistration(documentIdentifier: "walt-demo.mdoc.a", documentType: "org.iso.23220.photoid.1"),
                DesiredRegistration(documentIdentifier: "walt-demo.mdoc.b", documentType: mdl),
            ],
            existing: [],
            supportedDocumentTypes: supported
        )

        XCTAssertEqual(
            plan.toAdd.map(\.documentIdentifier),
            ["walt-demo.mdoc.b"],
            "A doctype outside the entitlement would be rejected and abort the valid additions"
        )
    }

    func testUnsupportedDoctypeAlreadyRegisteredIsRemoved() {
        let plan = reconciliationPlan(
            desired: [DesiredRegistration(documentIdentifier: "walt-demo.mdoc.a", documentType: "org.iso.23220.photoid.1")],
            existing: [ExistingRegistration(documentIdentifier: "walt-demo.mdoc.a", documentType: "org.iso.23220.photoid.1")],
            supportedDocumentTypes: supported
        )

        XCTAssertEqual(plan.toRemove, ["walt-demo.mdoc.a"], "Narrowing the advertised doctypes must retire the registration")
        XCTAssertTrue(plan.toAdd.isEmpty)
    }

    func testWithdrawalRemovesOnlyTheIdentifierThisHostPublished() throws {
        let published = try XCTUnwrap(desiredRegistrations(from: .published(
            walletID: "wallet", registrations: [.init(documentIdentifier: "opaque", documentType: mdl)]
        ))).first
        let owned = try XCTUnwrap(published).documentIdentifier
        XCTAssertEqual(owned, "walt-demo.mdoc.opaque")
        let plan = reconciliationPlan(
            desired: [],
            existing: [
                ExistingRegistration(documentIdentifier: "opaque", documentType: mdl),
                ExistingRegistration(documentIdentifier: "dc-unrelated", documentType: mdl),
                ExistingRegistration(documentIdentifier: owned, documentType: mdl),
            ],
            supportedDocumentTypes: supported
        )

        XCTAssertEqual(plan.toRemove, [owned])
        XCTAssertTrue(plan.toAdd.isEmpty)
    }

    func testEmptyWalletClearsRegistrations() {
        let plan = reconciliationPlan(
            desired: [],
            existing: [
                ExistingRegistration(documentIdentifier: "walt-demo.mdoc.a", documentType: mdl),
                ExistingRegistration(documentIdentifier: "walt-demo.mdoc.b", documentType: pid),
            ],
            supportedDocumentTypes: supported
        )

        XCTAssertEqual(plan.toRemove, ["walt-demo.mdoc.a", "walt-demo.mdoc.b"])
    }

    // MARK: - Authorization bootstrap

    func testAnUndeterminedProviderRegistersRatherThanWaitingToBeAuthorized() {
        // Registering is what raises Apple's prompt, so requiring `authorized` first deadlocks: the
        // status stays `notDetermined` forever and the demo never appears as a provider at all.
        XCTAssertEqual(
            authorizationStep(isAuthorized: false, isUndetermined: true),
            .requestAuthorization
        )
    }

    func testAnAuthorizedProviderReconcilesWithoutPromptingAgain() {
        XCTAssertEqual(authorizationStep(isAuthorized: true, isUndetermined: false), .reconcile)
    }

    func testADeclinedOrUnsupportedProviderIsLeftAloneRatherThanReprompted() {
        // `notAuthorized` and `notSupported` both land here: neither may be re-asked from a reconcile,
        // and neither may mutate Apple's store.
        XCTAssertEqual(authorizationStep(isAuthorized: false, isUndetermined: false), .leaveAlone)
    }

    // MARK: - Fail-closed reads of the shared projection

    func testACorruptProjectionYieldsNoPlanAtAllRatherThanAnEmptyOne() {
        // An undecodable projection says nothing about what the wallet holds. Read as "nothing desired"
        // it would remove every `walt-demo.mdoc.` registration below, so it must not produce a desired set at all.
        XCTAssertThrowsError(try desiredRegistrations(from: .malformed(reason: "unexpected end of input"))) { error in
            XCTAssertEqual(
                error as? IdentityDocumentSupportFailure,
                .unreadableDesiredRegistrations("unexpected end of input"),
                "The decoder message is the only trace of this on a device, so it has to be carried"
            )
        }
    }

    func testAMissingProjectionYieldsNoPlanAtAllRatherThanAnEmptyOne() throws {
        XCTAssertNil(
            try desiredRegistrations(from: .missing),
            "A fresh install has published nothing, which is not the same as wanting nothing registered"
        )
    }

    func testAPublishedEmptyProjectionDoesUnregisterManagedDocuments() throws {
        // An empty projection *is* authoritative - the wallet's last mdoc credential was deleted - so
        // failing closed must not swallow this case too.
        let desired = try XCTUnwrap(
            try desiredRegistrations(from: .published(walletID: "test-123", registrations: []))
        )
        XCTAssertTrue(desired.isEmpty)

        let plan = reconciliationPlan(
            desired: desired,
            existing: [
                ExistingRegistration(documentIdentifier: "walt-demo.mdoc.a", documentType: mdl),
                ExistingRegistration(documentIdentifier: "walt-demo.mdoc.b", documentType: pid),
            ],
            supportedDocumentTypes: supported
        )

        XCTAssertEqual(plan.toRemove, ["walt-demo.mdoc.a", "walt-demo.mdoc.b"])
        XCTAssertTrue(plan.toAdd.isEmpty)
    }

    func testPlanIsDeterministicRegardlessOfInputOrder() {
        let forward = reconciliationPlan(
            desired: [
                DesiredRegistration(documentIdentifier: "walt-demo.mdoc.b", documentType: pid),
                DesiredRegistration(documentIdentifier: "walt-demo.mdoc.a", documentType: mdl),
            ],
            existing: [ExistingRegistration(documentIdentifier: "walt-demo.mdoc.c", documentType: mdl)],
            supportedDocumentTypes: supported
        )
        let reversed = reconciliationPlan(
            desired: [
                DesiredRegistration(documentIdentifier: "walt-demo.mdoc.a", documentType: mdl),
                DesiredRegistration(documentIdentifier: "walt-demo.mdoc.b", documentType: pid),
            ],
            existing: [ExistingRegistration(documentIdentifier: "walt-demo.mdoc.c", documentType: mdl)],
            supportedDocumentTypes: supported
        )

        XCTAssertEqual(forward, reversed)
    }
}

private actor SuspendedRegistrations {
    private var active = 0
    private var maximumActive = 0
    private var completed = 0
    var result: (maximumConcurrentUpdates: Int, completedUpdates: Int) { (maximumActive, completed) }

    func reconcile() async -> RegistrationPlan {
        active += 1
        maximumActive = max(maximumActive, active)
        // Model the suspension while the system presents consent, without a wall-clock delay.
        for _ in 0..<10 { await Task.yield() }
        active -= 1
        completed += 1
        return RegistrationPlan(toAdd: [], toRemove: [])
    }
}
