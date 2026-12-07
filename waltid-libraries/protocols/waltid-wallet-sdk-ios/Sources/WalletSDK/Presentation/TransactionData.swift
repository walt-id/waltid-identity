import Foundation

/// Decoded transaction candidate in a preview. For confirmation, display ``PresentationReview/transactions``.
public struct PresentationTransactionData: Equatable, Sendable {
    /// Transaction data type.
    public let type: String

    /// Human-readable label from the accepted wallet profile.
    public let displayName: String

    /// Related DCQL credential query identifiers.
    public let credentialQueryIDs: [String]

    /// Decoded JSON for inspection. Its spelling can differ from the original encoded proof input.
    public let rawJSON: String

    /// Transaction type-specific details encoded as JSON.
    public let detailsJSON: String

    /// Creates transaction data for display.
    ///
    /// - Parameters:
    ///   - type: Transaction data type.
    ///   - displayName: Human-readable label from the accepted wallet profile.
    ///   - credentialQueryIDs: Related DCQL credential query identifiers.
    ///   - rawJSON: Decoded raw transaction data JSON.
    ///   - detailsJSON: Transaction type-specific details encoded as JSON.
    public init(
        type: String,
        displayName: String,
        credentialQueryIDs: [String],
        rawJSON: String,
        detailsJSON: String
    ) throws {
        guard !credentialQueryIDs.isEmpty else {
            throw WalletError.invalidInput("Transaction data must reference at least one credential query ID.")
        }
        guard credentialQueryIDs.allSatisfy(isPresentationIdentifierNonBlank) else {
            throw WalletError.invalidInput("Transaction data must contain non-blank credential query IDs.")
        }
        self.type = type
        self.displayName = displayName
        self.credentialQueryIDs = credentialQueryIDs
        self.rawJSON = rawJSON
        self.detailsJSON = detailsJSON
    }
}
