import Foundation
import WalletSDK

/// Retains the original result while individual pending operations continue.
public struct IssuanceResultSummary {
    public let issuer: IssuanceIssuerPreview?
    public let pendingIDs: Set<DeferredIssuanceID>
    public let problem: IssuanceFailure?
    public let detailsError: String?
    public let pendingReview: IssuanceOutcome?
    public let sessionID: IssuanceSessionID?
    public let problemDeliveryID: DeferredIssuanceID?

    public func contains(_ delivery: DeferredCredential) -> Bool {
        pendingIDs.contains(delivery.id) &&
            (sessionID == nil || delivery.retention?.sessionID == nil || sessionID == delivery.retention?.sessionID)
    }

    public init(issuer: IssuanceIssuerPreview? = nil, pendingIDs: Set<DeferredIssuanceID> = [], problem: IssuanceFailure? = nil,
                detailsError: String? = nil, pendingReview: IssuanceOutcome? = nil,
                sessionID: IssuanceSessionID? = nil, problemDeliveryID: DeferredIssuanceID? = nil) {
        self.issuer = issuer
        self.pendingIDs = pendingIDs
        self.problem = problem
        self.detailsError = detailsError
        self.pendingReview = pendingReview
        self.sessionID = sessionID
        self.problemDeliveryID = problemDeliveryID
    }
}

extension DeferredCredential {
    public var canResume: Bool {
        status == .awaitingIssuer || status == .awaitingLocalSave
    }
}

extension IssuanceOutcome {
    public var hasPendingCredentials: Bool {
        switch self {
        case let .deferred(_, _, pending), let .failed(_, _, _, pending): return !pending.isEmpty
        default: return false
        }
    }

    public var pendingDeliveryIDs: Set<DeferredIssuanceID> {
        switch self {
        case let .deferred(_, _, pending), let .failed(_, _, _, pending): return Set(pending.map(\.id))
        default: return []
        }
    }

    public var offerSessionID: IssuanceSessionID? {
        switch self {
        case let .stored(id, _), let .deferred(id, _, _), let .cancelled(id): return id
        case let .failed(id, _, _, _): return id
        }
    }

    public func withContinuations(_ latest: [DeferredCredential]?, resumingID: DeferredIssuanceID? = nil,
                                  signingReview: IssuanceOutcome? = nil, collected: Set<DeferredIssuanceID> = [],
                                  savedIDs: [String] = []) -> IssuanceOutcome {
        var earlier: [DeferredCredential] = []
        var saved: [IssuedCredential] = []
        if case let .failed(priorID, _, priorStored, priorPending) = signingReview,
           priorID != nil, priorID == offerSessionID {
            earlier = priorPending
            saved = priorStored
        }
        func confirmed(_ stored: [IssuedCredential]) -> [IssuedCredential] {
            var seen = Set<String>()
            return (saved + stored + savedIDs.map { IssuedCredential(id: $0) }).filter { seen.insert($0.id).inserted }
        }
        func updated(_ items: [DeferredCredential]) -> [DeferredCredential] {
            let reported = Set(items.map(\.id))
            return (earlier.filter { !reported.contains($0.id) } + items).filter { !collected.contains($0.id) }.map { item in
                let owner = item.retention?.sessionID ?? offerSessionID
                let retained = latest?.first { live in
                    live.id == item.id && (owner == nil || live.retention?.sessionID == nil || live.retention?.sessionID == owner)
                }
                // Keep the ID for refresh. A result alone cannot authorize another collection.
                var status = retained?.status ?? .unresolved
                if status == .unresolved, item.status == .remoteOutcomeUncertain || item.status == .storageOutcomeUncertain {
                    status = item.status
                }
                if status == .unresolved, item.id == resumingID, case let .failed(_, error, _, _) = self {
                    if error.code == .remoteOutcomeUncertain { status = .remoteOutcomeUncertain }
                    if error.code == .storageOutcomeUncertain { status = .storageOutcomeUncertain }
                }
                return DeferredCredential(id: item.id, credentialConfigurationID: item.credentialConfigurationID,
                    intervalSeconds: item.intervalSeconds, credentialIdentifier: item.credentialIdentifier,
                    status: status, displayMetadataJSON: retained?.displayMetadataJSON ?? item.displayMetadataJSON,
                    retention: retained?.retention ?? item.retention)
            }
        }
        switch self {
        case let .stored(sessionID, stored):
            let pending = updated([])
            if pending.isEmpty { return .stored(sessionID: sessionID, stored: confirmed(stored)) }
            return .deferred(sessionID: sessionID, stored: confirmed(stored), credentials: pending)
        case let .deferred(sessionID, stored, pending):
            let outstanding = updated(pending)
            let cards = confirmed(stored)
            if !pending.isEmpty, outstanding.isEmpty, !cards.isEmpty { return .stored(sessionID: sessionID, stored: cards) }
            return .deferred(sessionID: sessionID, stored: cards, credentials: outstanding)
        case let .failed(sessionID, error, stored, pending):
            return .failed(sessionID: sessionID, error: error, stored: confirmed(stored), deferredCredentials: updated(pending))
        case .cancelled: return self
        }
    }
}
