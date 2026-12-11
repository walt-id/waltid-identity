import Foundation

/// Authorization for due-only status maintenance on a managed local wallet.
public enum CredentialStatusMaintenancePreference: String, Sendable {
    /// Background maintenance is off and the stored grant is retired.
    case off = "OFF"
    /// Consent is retained while host policy suspends maintenance.
    case paused = "PAUSED"
    /// The wallet has an active maintenance grant.
    case enabled = "ENABLED"
}

/// The durable preference and current authorization. Off and paused have no binding.
public struct CredentialStatusMaintenanceEnrollment: Sendable {
    /// The preference committed to the managed wallet.
    public let preference: CredentialStatusMaintenancePreference
    /// The private, wallet-specific grant available while enabled. Replace saved work when it changes.
    public let binding: String?
}

/// An aggregate result. Check failures and original observation times remain available in the local wallet snapshot.
public enum CredentialStatusMaintenanceResult: Equatable, Sendable {
    /// Progress in this rotation. Checked includes failed or unreadable attempts. Unchanged includes
    /// skipped and removed entries. Remaining includes deferred, interrupted and unexamined work.
    /// Even zero can require a later rotation. Before alerting on a new durable notice, recheck the
    /// binding. Reread pending notices on unlock, including after cancellation.
    case finished(checked: Int, unchanged: Int, remaining: Int, hasNewNotice: Bool = false)
    /// Retry when storage is accessible or another execution window is available.
    case deferred
    /// Retire only the matching saved binding. A newer grant may already have replaced it.
    case ineligible
}

/// A wallet-local change to show after unlock. Acknowledgement is scoped to this version.
public struct PendingCredentialStatusNotice: Sendable, Equatable {
    /// The stored credential's identifier within this wallet.
    public let credentialID: String
    /// The opaque notice version to pass back when acknowledging it.
    public let version: String
    /// The adverse status that triggered this notice.
    public let kind: CredentialStatusIssue
    /// The time of the check that first recorded this notice version.
    public let checkedAt: Date
    /// True when current evidence no longer confirms this warning as fresh.
    public let historical: Bool
}
