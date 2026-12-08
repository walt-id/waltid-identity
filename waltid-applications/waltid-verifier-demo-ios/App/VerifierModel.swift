import SwiftUI
import VerifierSDK

@MainActor
final class VerifierModel: ObservableObject {
    @Published var requests = [Request()]
    @Published var roots = ""
    @Published var chain = ""
    @Published var signed = false
    @Published var central = true
    @Published var peripheral = true
    @Published private(set) var state: ProximityVerificationState?
    @Published private(set) var busy = false
    @Published private(set) var error: String?
    private(set) var engagement: Engagement = .qr
    private let permission = BluetoothPermission()
    private var work: Task<Void, Never>?
    private var session: ProximityVerificationSession?

    #if DEBUG && VERIFIER_DEVICE_TEST
    func requestBluetooth() { permission.requestIfNeeded() }
    #endif

    func start(_ method: Engagement) {
        guard !busy else { return }
        error = nil
        state = nil
        engagement = method
        busy = true
        work = Task {
            let verifier = Verifier()
            do {
                let identity = signed ? try ReaderIdentity(chain: certificates(chain), privateKey: DemoReaderKey.load()) : nil
                let config = try ProximityVerificationConfiguration(
                    documents: documents(requests), issuerRoots: certificates(roots), engagement: method,
                    identity: identity, central: central, peripheral: peripheral
                )
                permission.requestIfNeeded()
                let active = try await verifier.startProximityVerification(configuration: config)
                session = active
                for await next in active.states {
                    guard !Task.isCancelled else { break }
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
        work?.cancel()
        state = nil
        error = nil
    }

    // Bind the callback when the camera is presented. A delayed scan must
    // never resolve the model's next session after a cancellation and restart.
    var scan: (String) async -> Bool {
        { [weak session] value in
            await session?.submitQr(value.trimmingCharacters(in: .whitespacesAndNewlines)) == true
        }
    }

    func retry() {
        Task { [session] in _ = await session?.retryPrerequisites() }
    }
}
