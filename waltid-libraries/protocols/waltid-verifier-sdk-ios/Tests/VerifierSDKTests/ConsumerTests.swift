import Foundation
import XCTest
import VerifierSDK

final class ConsumerTests: XCTestCase {
    private var request: ProximityVerificationConfiguration {
        .init(documents: [.init(docType: "org.iso.18013.5.1.mDL", elements: [
            .init(namespace: "org.iso.18013.5.1", name: "age_over_18")
        ])], issuerRoots: [], engagement: .qr)
    }

    func testCloseDeliversTerminalStateAndAllowsRestart() async throws {
        let verifier = Verifier()
        let session = try await verifier.startProximityVerification(configuration: request)
        do {
            _ = try await verifier.startProximityVerification(configuration: request)
            XCTFail("Concurrent sessions must be rejected")
        } catch let error as VerifierError {
            XCTAssertEqual(error, .busy)
        }
        await session.close()
        var terminal: VerificationPhase?
        for await state in session.states { terminal = state.phase }
        XCTAssertEqual(terminal, .cancelled)
        let next = try await verifier.startProximityVerification(configuration: request)
        await session.close()
        await verifier.close()
        await next.close()
        do {
            _ = try await verifier.startProximityVerification(configuration: request)
            XCTFail("Closed verifier accepted a session")
        } catch let error as VerifierError {
            XCTAssertEqual(error, .closed)
        }
    }

    func testStreamOnlyConsumerKeepsExchangeUntilTerminal() async throws {
        let verifier = Verifier()
        let states = try await verifier.startProximityVerification(configuration: request).states
        do {
            _ = try await verifier.startProximityVerification(configuration: request)
            XCTFail("Discarding the session handle must not release a live exchange")
        } catch let error as VerifierError {
            XCTAssertEqual(error, .busy)
        }
        await verifier.close()
        var terminal: VerificationPhase?
        for await state in states { terminal = state.phase }
        XCTAssertEqual(terminal, .cancelled)
    }

    func testIdleVerifierReleasesFinishedSession() async throws {
        let verifier = Verifier()
        weak var released: ProximityVerificationSession?
        do {
            let session = try await verifier.startProximityVerification(configuration: request)
            released = session
            await session.close()
        }
        let deadline = Date().addingTimeInterval(5)
        while released != nil && Date() < deadline {
            try await Task.sleep(nanoseconds: 10_000_000)
        }
        XCTAssertNil(released, "An idle verifier must release the session and its buffered result")
        await verifier.close()
    }

    func testCancellingStreamObservationReleasesKotlinSession() async throws {
        let verifier = Verifier()
        let session = try await verifier.startProximityVerification(configuration: request)
        let observing = expectation(description: "Public state stream started")
        let observer = Task {
            var first = true
            for await _ in session.states {
                if first {
                    first = false
                    observing.fulfill()
                }
            }
        }
        await fulfillment(of: [observing], timeout: 5)
        observer.cancel()
        await observer.value

        // AsyncStream termination schedules asynchronous Kotlin cleanup. A new start
        // is the public proof of release. Keep the first actor alive and never close it
        // during this check so neither deinit nor explicit close can mask a broken bridge.
        let deadline = Date().addingTimeInterval(5)
        while true {
            do {
                let next = try await verifier.startProximityVerification(configuration: request)
                await next.close()
                break
            } catch VerifierError.busy where Date() < deadline {
                try await Task.sleep(nanoseconds: 10_000_000)
            }
        }
        await session.close()
        await verifier.close()
    }

    func testPolicySelectionCrossesTheBridge() async throws {
        XCTAssertEqual(request.policies, [.certificateProfile, .documentValidity, .issuerJurisdiction])
        let verifier = Verifier()
        for policies in [Set(VerificationPolicy.allCases), []] {
            let session = try await verifier.startProximityVerification(configuration: .init(
                documents: request.documents, issuerRoots: [], engagement: .qr, policies: policies
            ))
            await session.close()
        }
        await verifier.close()
    }

    func testRejectsMalformedIssuerCertificateThroughSwiftBoundary() async {
        let verifier = Verifier()
        do {
            _ = try await verifier.startProximityVerification(configuration: .init(
                documents: request.documents, issuerRoots: [Data([0x30, 0xff])], engagement: .qr
            ))
            XCTFail("Malformed trust anchor accepted")
        } catch {
            XCTAssertEqual(error as? VerifierError, .invalidConfiguration)
        }
        await verifier.close()
    }
}
