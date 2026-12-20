import Foundation

/// Actor-safe, single-use native facade over one KMP proximity session.
@available(macOS 10.15, *)
public actor ProximitySession {
    /// Observe with one consumer. The stream finishes after a terminal state. Slow observers
    /// can miss intermediate phases in the shared state. Use ``delivery`` for disclosure history.
    public nonisolated let states: AsyncStream<ProximityState>
    /// Whether this live session currently owns Core NFC's modal emulation UI.
    /// Hosts may preserve the session during the resulting background transition.
    public nonisolated var systemPresentationActive: Bool { bridge.systemPresentationActive }
    /// Winning route once connected, independent of configured and advertised methods.
    public nonisolated var connectedRoute: ProximityConnectedRoute? { bridge.connectedRoute }
    /// Local handoffs and any uncertain send, including earlier exchanges after refusal or failure.
    /// Read again after ``close()`` before restarting. If conversion fails, treat delivery as unknown.
    public nonisolated var delivery: ProximityDelivery { get throws { try bridge.delivery } }
    /// Recent authenticated request, usable only after a separate explicit approval.
    public nonisolated var sharingPlan: ProximitySharingPlan? { bridge.sharingPlan }
    /// Opens the iOS NFC sheet after an explicit user choice of a prepared NFC engagement.
    /// Calls outside NFC engagement readiness are ignored; failures arrive through ``states``.
    public func presentNfc() async {
        guard closing == nil else { return }
        await bridge.presentNfc()
    }
    /// Binds approval to the cached status warnings shown for the selected credentials.
    /// On a changed revision, read and show the updated status before a new decision.
    /// - Parameters:
    ///   - action: Approval for the displayed review. Other actions ignore revisions.
    ///   - reviewedStatus: Selected wallet IDs mapped to the `advisoryRevision` values actually shown.
    /// - Returns: Whether the action was accepted. Observe ``states`` for the terminal result.
    public func dispatchStatusReviewed(_ action: ProximityAction, reviewedStatus: [String: String]) async throws -> ProximityActionResult {
        guard closing == nil else { return try await dispatch(action) }
        return try await bridge.dispatchStatusReviewed(action, reviewedStatus: reviewedStatus)
    }

    /// Dispatches one host intent against the current session state.
    /// - Parameter action: Action derived from the current state's ``ProximityState/legalActions``.
    /// - Returns: Whether the session accepted the action.
    public func dispatch(_ action: ProximityAction) async throws -> ProximityActionResult {
        guard closing == nil else {
            return .rejected(
                ProximityError(
                    category: .policy,
                    code: "session_closed",
                    message: "The proximity presentation session is closed",
                    recovery: .none
                )
            )
        }
        return try await bridge.dispatch(action)
    }

    /// Cancels active work and waits for cleanup, even if another caller is closing the session.
    /// Await this after a terminal state before restarting or switching accounts.
    public func close() async {
        if let closing { return await closing.value }
        let cleanup = Task { [bridge] in await bridge.close() }
        closing = cleanup
        await cleanup.value
    }

    init(bridge: any ProximitySessionBridge) {
        self.bridge = bridge
        self.states = AsyncStream { continuation in
            let task = Task {
                for await state in bridge.states {
                    continuation.yield(state)
                    switch state {
                    case .preparationRequired, .completed, .noData, .cancelled, .failed:
                        continuation.finish()
                        return
                    default: break
                    }
                }
                continuation.finish()
            }
            continuation.onTermination = { _ in task.cancel() }
        }
    }

    private let bridge: any ProximitySessionBridge

    private var closing: Task<Void, Never>?
}

@available(macOS 10.15, *)
protocol ProximitySessionBridge: Sendable {
    var delivery: ProximityDelivery { get throws }
    var connectedRoute: ProximityConnectedRoute? { get }
    var sharingPlan: ProximitySharingPlan? { get }
    var systemPresentationActive: Bool { get }
    var states: AsyncStream<ProximityState> { get }
    func presentNfc() async
    func dispatch(_ action: ProximityAction) async throws -> ProximityActionResult
    func dispatchStatusReviewed(_ action: ProximityAction, reviewedStatus: [String: String]) async throws -> ProximityActionResult
    func close() async
}

@available(macOS 10.15, *)
extension ProximitySessionBridge {
    var delivery: ProximityDelivery { .init(receipts: [], unconfirmedExchange: nil) }
    var connectedRoute: ProximityConnectedRoute? { nil }
    var sharingPlan: ProximitySharingPlan? { nil }
}
