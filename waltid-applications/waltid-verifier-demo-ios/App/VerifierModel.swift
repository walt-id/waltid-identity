import SwiftUI
import VerifierSDK

/// Timings of observed states only. Keep no document data and reset on every new exchange.
struct ExchangeTiming {
    private(set) var current: (phase: VerificationPhase, since: ContinuousClock.Instant)?
    private(set) var steps: [(label: String, duration: Duration)] = []

    mutating func observe(_ phase: VerificationPhase, at now: ContinuousClock.Instant = .now) {
        guard current?.phase != phase else { return }
        if let current, let label = current.phase.timingLabel {
            steps.append((label, current.since.duration(to: now)))
        }
        current = phase.timingLabel == nil ? nil : (phase, now)
    }
}

extension VerificationPhase {
    var timingLabel: String? {
        switch self {
        case .connecting: "Bluetooth connection"
        case .sendingRequest: "Request"
        case .awaitingResponse: "Until first wallet data"
        case .receivingResponse: "Bluetooth transfer"
        case .decodingResponse: "Response decoding"
        case .verifying: "Document checks"
        case .checkingStatus: "Credential status"
        case .closing: "Closing the connection"
        default: nil
        }
    }
}

struct QRPrompt: Identifiable {
    let id: ObjectIdentifier
    let submit: @MainActor (String) async -> Bool
}

@MainActor
final class VerifierModel: ObservableObject {
    @Published private(set) var preset: Preset = .age
    @Published var requests = [Preset.age.request]
    @Published var useBundled = true
    @Published var roots = ""
    @Published var chain = ""
    @Published var signed = false
    @Published var central = true
    @Published var peripheral = true
    @Published var preferL2cap = true
    @Published var policies = VerificationPolicy.defaults
    @Published private(set) var state: ProximityVerificationState?
    @Published private(set) var busy = false
    @Published private(set) var error: String?
    private(set) var engagement: Engagement = .qr
    @Published private(set) var timing = ExchangeTiming()
    private let permission: BluetoothPermission
    private var work: Task<Void, Never>?
    private var session: ProximityVerificationSession?

    init(permission: BluetoothPermission? = nil) {
        self.permission = permission ?? BluetoothPermission()
    }

    #if DEBUG && VERIFIER_DEVICE_TEST
    func requestBluetooth() { permission.requestIfNeeded {} }
    #endif

    func select(_ next: Preset) {
        preset = next
        requests = [next.request]
        error = nil
    }

    var customSummary: String? {
        if let current = try? documents(requests),
           let original = try? preset.request.document(), current == [original] { return nil }
        let names = requests.flatMap(\.fields).map(\.name).filter { !$0.isEmpty }
        return names.isEmpty ? "Custom request" : "Custom request · " + names.joined(separator: ", ")
    }

    var requestIssue: String? {
        if !central && !peripheral { return "Enable a Bluetooth reader role in Settings." }
        if (try? documents(requests)) == nil { return "Check the documents and fields in Settings → Advanced request." }
        return nil
    }

    func start(_ method: Engagement) {
        guard !busy else { return }
        error = nil
        state = nil
        timing = ExchangeTiming()
        engagement = method
        busy = true
        permission.requestIfNeeded { [weak self] in self?.begin(method) }
    }

    private func begin(_ method: Engagement) {
        work = Task {
            let verifier = Verifier(preferL2cap: preferL2cap)
            do {
                try Task.checkCancellation()
                let identity = signed ? try ReaderIdentity(chain: certificates(chain), privateKey: DemoReaderKey.load()) : nil
                let config = try ProximityVerificationConfiguration(
                    documents: documents(requests),
                    issuerRoots: issuerRoots(useBundled: useBundled, bundle: demoIssuerRoot(), custom: roots),
                    engagement: method,
                    identity: identity, central: central, peripheral: peripheral, policies: policies
                )
                let active = try await verifier.startProximityVerification(configuration: config)
                session = active
                for await next in active.states {
                    guard !Task.isCancelled else { break }
                    timing.observe(next.phase)
                    state = next
                }
                await active.close()
            } catch {
                if !Task.isCancelled {
                    self.error = "Could not start. Check the request fields, certificates and reader key."
                }
            }
            await verifier.close()
            session = nil
            work = nil
            busy = false
        }
    }

    func clear() {
        permission.cancel()
        work?.cancel()
        if work == nil { busy = false }
        timing = ExchangeTiming()
        state = nil
        error = nil
    }

    // Bind the callback when the camera is presented. A delayed scan must
    // never resolve the model's next session after a cancellation and restart.
    var qrPrompt: QRPrompt? {
        guard state?.phase == .awaitingEngagement, engagement == .qr, let session else { return nil }
        return QRPrompt(id: ObjectIdentifier(session), submit: scan)
    }

    var scan: (String) async -> Bool {
        { [weak session] value in
            await session?.submitQr(value.trimmingCharacters(in: .whitespacesAndNewlines)) == true
        }
    }

    func retry() {
        Task { [session] in _ = await session?.retryPrerequisites() }
    }
}
