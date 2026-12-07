import Foundation
import WalletSDK

/// Retains the original result while individual pending operations continue.
public struct IssuanceResultSummary {
    public let issuer: IssuanceIssuerPreview?
    public let pendingIDs: Set<DeferredIssuanceID>
    public let problem: IssuanceFailure?
    public let detailsError: String?
    public let pendingSigning: IssuanceOutcome?

    public init(issuer: IssuanceIssuerPreview? = nil, pendingIDs: Set<DeferredIssuanceID> = [], problem: IssuanceFailure? = nil,
                detailsError: String? = nil, pendingSigning: IssuanceOutcome? = nil) {
        self.issuer = issuer
        self.pendingIDs = pendingIDs
        self.problem = problem
        self.detailsError = detailsError
        self.pendingSigning = pendingSigning
    }
}

extension DeferredCredential {
    public var canResume: Bool {
        status != .remoteOutcomeUncertain && status != .storageOutcomeUncertain
    }
}

extension IssuanceOutcome {
    public var hasPendingCredentials: Bool {
        switch self {
        case let .deferred(_, _, pending), let .failed(_, _, _, pending): return !pending.isEmpty
        default: return false
        }
    }

    public func collectedDeliveryIDs(in latest: [DeferredCredential]?) -> Set<DeferredIssuanceID> {
        guard let latest, case let .failed(_, _, _, prior) = self else { return [] }
        return Set(prior.map(\.id)).subtracting(latest.map(\.id))
    }

    public func withContinuations(_ latest: [DeferredCredential]?, resumingID: DeferredIssuanceID? = nil,
                                  signingReview: IssuanceOutcome? = nil) -> IssuanceOutcome {
        let collected = signingReview?.collectedDeliveryIDs(in: latest) ?? []
        func updated(_ items: [DeferredCredential]) -> [DeferredCredential] {
            items.filter { !collected.contains($0.id) }.map { item in
                let retained = latest?.first(where: { $0.id == item.id })
                var status = retained?.status ?? item.status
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
        case let .deferred(sessionID, stored, pending):
            let outstanding = updated(pending)
            if !pending.isEmpty, outstanding.isEmpty, !stored.isEmpty { return .stored(sessionID: sessionID, stored: stored) }
            return .deferred(sessionID: sessionID, stored: stored, credentials: outstanding)
        case let .failed(sessionID, error, stored, pending):
            guard error.retry == nil,
                  case let .failed(priorID, _, priorStored, priorPending) = signingReview, priorID == sessionID else {
                return .failed(sessionID: sessionID, error: error, stored: stored, deferredCredentials: updated(pending))
            }
            let reportedIDs = Set(pending.map(\.id))
            let outstanding = priorPending.filter { !reportedIDs.contains($0.id) }
            let priorIDs = Set(priorStored.map(\.id))
            let confirmed = priorStored + stored.filter { !priorIDs.contains($0.id) }
            return .failed(sessionID: sessionID, error: error, stored: confirmed,
                           deferredCredentials: updated(outstanding + pending))
        default: return self
        }
    }
}
