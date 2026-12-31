import CodeScanner
import CoreBluetooth
import CryptoKit
import Security
import SwiftUI
import VerifierSDK
import XCTest
@testable import VerifierDemo

final class ExchangeTimingTests: XCTestCase {
    func testCompletedExchangeKeepsTransferAndDocumentTimings() {
        let start = ContinuousClock.now
        var timing = ExchangeTiming()
        timing.observe(.receivingResponse, at: start)
        timing.observe(.decodingResponse, at: start + .seconds(30))
        timing.observe(.verifying, at: start + .seconds(32))
        timing.observe(.completed, at: start + .seconds(66))
        XCTAssertNil(timing.current)
        XCTAssertEqual(timing.steps.map { $0.label }, ["Bluetooth transfer", "Response decoding", "Document checks"])
        XCTAssertEqual(timing.steps.map { $0.duration }, [.seconds(30), .seconds(2), .seconds(34)])
    }

    func testWalletWaitAndTransferAreSeparateEvenWhenTheTransferFails() {
        let start = ContinuousClock.now
        var timing = ExchangeTiming()
        timing.observe(.awaitingEngagement, at: start)
        timing.observe(.awaitingResponse, at: start + .seconds(2))
        timing.observe(.receivingResponse, at: start + .seconds(8))
        timing.observe(.receivingResponse, at: start + .seconds(10))
        timing.observe(.failed, at: start + .seconds(38))
        XCTAssertNil(timing.current)
        XCTAssertEqual(timing.steps.map { $0.label }, ["Until first wallet data", "Bluetooth transfer"])
        XCTAssertEqual(timing.steps.map { $0.duration }, [.seconds(6), .seconds(30)])
    }
}

#if targetEnvironment(simulator)
@MainActor
final class QRRetryTests: XCTestCase {
    private typealias Camera = CodeScannerView.ScannerViewController

    private func camera(in controller: UIViewController) -> Camera? {
        if let camera = controller as? Camera { return camera }
        for child in controller.children {
            if let camera = camera(in: child) { return camera }
        }
        return nil
    }

    private func waitUntil(file: StaticString = #filePath, line: UInt = #line, _ condition: () -> Bool) async throws {
        for _ in 0..<100 {
            if condition() { return }
            try await Task.sleep(nanoseconds: 20_000_000)
        }
        XCTAssertTrue(condition(), file: file, line: line)
    }

    func testRetryReleasesTheOneShotScannerAndSubmitsToTheNewPrompt() async throws {
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let previous = scene.windows.first { $0.isKeyWindow }
        let window = UIWindow(windowScene: scene)
        defer { window.isHidden = true; previous?.makeKeyAndVisible() }

        let model = VerifierModel()
        let sessions = [NSObject(), NSObject()]
        var submissions: [Int] = []
        func exchange(_ attempt: Int?, phase: ScenePhase = .active) -> some View {
            let qr = attempt.map { index in
                QRPrompt(id: ObjectIdentifier(sessions[index])) { _ in
                    submissions.append(index)
                    return true
                }
            }
            return Exchange(model: model, qr: qr).environment(\.scenePhase, phase)
        }
        let host = UIHostingController(rootView: exchange(0))
        window.rootViewController = host
        window.makeKeyAndVisible()
        try await waitUntil { self.camera(in: host)?.viewIfLoaded?.window != nil }
        let interrupted = try XCTUnwrap(camera(in: host))
        host.rootView = exchange(0, phase: .inactive)
        try await waitUntil { interrupted.viewIfLoaded?.window == nil }
        // A late callback from the inactive camera must not consume the prompt.
        interrupted.touchesBegan([], with: nil)
        host.rootView = exchange(0)
        try await waitUntil { self.camera(in: host)?.viewIfLoaded?.window != nil }
        let first = try XCTUnwrap(camera(in: host))
        XCTAssertFalse(interrupted === first)
        XCTAssertTrue(submissions.isEmpty)

        // CodeScanner's simulator implementation delivers a QR when touched.
        first.touchesBegan([], with: nil)
        first.touchesBegan([], with: nil)
        try await waitUntil { submissions == [0] }
        try await waitUntil { first.viewIfLoaded?.window == nil }

        host.rootView = exchange(nil)
        try await waitUntil { self.camera(in: host) == nil }
        host.rootView = exchange(1)
        try await waitUntil { self.camera(in: host)?.viewIfLoaded?.window != nil }
        let second = try XCTUnwrap(camera(in: host))
        XCTAssertFalse(first === second)
        first.touchesBegan([], with: nil)
        second.touchesBegan([], with: nil)
        try await waitUntil { second.viewIfLoaded?.window == nil && submissions.count == 2 }
        XCTAssertEqual(submissions, [0, 1])
    }
}
#endif

@MainActor
final class BluetoothPermissionTests: XCTestCase {
    private final class Manager: BluetoothPermissionManager {
        weak var delegate: CBCentralManagerDelegate?
    }

    func testFirstDecisionContinuesOnceWithoutWaitingForRadioPower() {
        for decision in [CBManagerAuthorization.allowedAlways, .denied] {
            var authorization = CBManagerAuthorization.notDetermined
            let manager = Manager()
            let permission = BluetoothPermission(authorization: { authorization }) { delegate in
                manager.delegate = delegate
                return manager
            }
            var starts = 0
            permission.requestIfNeeded { starts += 1 }
            permission.authorizationDidChange(manager)
            XCTAssertEqual(starts, 0)
            XCTAssertNotNil(manager.delegate)

            authorization = decision
            permission.authorizationDidChange(manager)
            XCTAssertEqual(starts, 1)
            XCTAssertNil(manager.delegate)
            permission.authorizationDidChange(manager)
            XCTAssertEqual(starts, 1)
        }
    }

    func testKnownDecisionsGoStraightToPrerequisiteChecks() {
        for decision in [CBManagerAuthorization.allowedAlways, .denied, .restricted] {
            let permission = BluetoothPermission(authorization: { decision }) { _ in
                XCTFail("Already decided")
                return Manager()
            }
            var starts = 0
            permission.requestIfNeeded { starts += 1 }
            XCTAssertEqual(starts, 1)
        }
    }

    func testCancelledPromptCannotStartTheNextExchange() {
        var authorization = CBManagerAuthorization.notDetermined
        var managers: [Manager] = []
        let permission = BluetoothPermission(authorization: { authorization }) { delegate in
            let manager = Manager()
            manager.delegate = delegate
            managers.append(manager)
            return manager
        }
        let model = VerifierModel(permission: permission)
        model.start(.qr)
        XCTAssertTrue(model.busy)
        model.clear()
        XCTAssertFalse(model.busy)
        XCTAssertNil(managers.first?.delegate)

        model.start(.nfc)
        guard managers.count == 2 else { return XCTFail("Expected a fresh manager") }
        authorization = .allowedAlways
        permission.authorizationDidChange(managers[0])
        XCTAssertNotNil(managers[1].delegate)
        model.clear()
        XCTAssertFalse(model.busy)
        permission.authorizationDidChange(managers[1])
        XCTAssertFalse(model.busy)
        XCTAssertNil(managers[1].delegate)
    }
}

final class RequestTests: XCTestCase {
    func testMinimalAgeRequest() throws {
        let fields = try Request().document().elements
        XCTAssertEqual(fields.map(\.name), ["age_over_18"])
        XCTAssertTrue(fields[0].required)
        XCTAssertFalse(fields[0].intentToRetain)
    }

    func testConflictingDuplicateFailsBeforeScanning() {
        var request = Request()
        request.fields.append(Field(name: " age_over_18 ", required: false))
        XCTAssertThrowsError(try request.document())
    }

    func testDocumentsKeepSeparateFieldsAndRejectDuplicateTypes() throws {
        let extra = Request(type: " example.other ", fields: [Field(namespace: "other", name: "flag", retain: true)])
        let result = try documents([Request(), extra])
        XCTAssertEqual(result.map(\.docType), ["org.iso.18013.5.1.mDL", "example.other"])
        XCTAssertTrue(result[1].elements[0].intentToRetain)
        XCTAssertThrowsError(try documents([Request(), .licence]))
    }

    func testComposeSigningHelperMatchesTheDisplayedPublicKey() throws {
        let key = try P256.Signing.PublicKey(pemRepresentation: DemoReaderKey.publicPEM())
        let message = Data("synthetic reader payload".utf8)
        let signature = try P256.Signing.ECDSASignature(rawRepresentation: DemoReaderKey.sign(message))
        XCTAssertTrue(key.isValidSignature(signature, for: message))
        XCTAssertFalse(key.isValidSignature(signature, for: Data()))
    }

    @MainActor
    func testPresetRestoresEditedFieldsAndLeavesTrustChoiceAlone() throws {
        let model = VerifierModel()
        XCTAssertTrue(model.useBundled)
        model.useBundled = false
        model.select(.licence)
        XCTAssertNil(model.customSummary)
        model.requests[0].fields[0].retain = true
        XCTAssertNotNil(model.customSummary)
        model.select(.euPid)
        XCTAssertEqual(try documents(model.requests), [try Request.euPid.document()])
        XCTAssertNil(model.customSummary)
        XCTAssertFalse(model.useBundled)
    }

    private func pem(_ body: String) -> String { "-----BEGIN CERTIFICATE-----\n\(body)\n-----END CERTIFICATE-----" }

    func testBundledTrustIsAdditiveAndExplicitlyOptional() throws {
        let bundle = pem("AQ==") + pem("Ag==")
        XCTAssertEqual(try issuerRoots(useBundled: true, bundle: bundle, custom: pem("Aw==")),
                       [Data([1]), Data([2]), Data([3])])
        XCTAssertEqual(try issuerRoots(useBundled: false, bundle: bundle, custom: pem("Aw==")), [Data([3])])
        XCTAssertTrue(try issuerRoots(useBundled: false, bundle: bundle, custom: "").isEmpty)
        for invalid in [nil, "", bundle + "bad"] {
            XCTAssertThrowsError(try issuerRoots(useBundled: true, bundle: invalid, custom: pem("Aw==")))
        }
    }

    func testPackagedTrustContainsCertificates() throws {
        let roots = try issuerRoots(useBundled: true, bundle: demoIssuerRoot(), custom: "")
        // Adding a default trust anchor must be an explicit decision, including on rotation.
        let fingerprints = roots.map { SHA256.hash(data: $0).map { String(format: "%02x", $0) }.joined() }
        XCTAssertEqual(fingerprints.sorted(), [
            "31aa01bd86b0abccb3465de8c6dbdcdeff07e3044b1a1a7f0f6273823cb11caa",
            "4ca419b5acd2b72ff79e0aaf12b2833b55a8632f49680dca90432b84fbf25df1",
            "914f89f7f3d7951843d22cb85bdae54ee1c4327f8cf5123b477350cad57234d0",
            "97dbfc11224e70e880b8b2a7f6e81ff1e7d9977706c8018a019c105a34a330d3",
            "fa0634129e0b4f41d4e71452765169368691c94e343a6f9818b5583c59b84428",
        ])
        XCTAssertTrue(roots.allSatisfy { SecCertificateCreateWithData(nil, $0 as CFData) != nil })
    }

    func testCertificateOrderAndMalformedSuffix() throws {
        XCTAssertEqual(try certificates(pem("AQ==") + pem("Ag==")), [Data([1]), Data([2])])
        XCTAssertThrowsError(try certificates(pem("AQ==") + "bad"))
    }
}
