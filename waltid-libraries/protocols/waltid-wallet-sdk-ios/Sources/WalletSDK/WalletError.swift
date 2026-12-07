import Foundation

/// Wallet failures that apps can handle by case.
///
/// Use the case to select a localized message. Associated text can contain private diagnostics.
/// Catch `CancellationError` separately for interrupted tasks. Declining a retained issuance offer
/// returns an ``IssuanceOutcome``.
public enum WalletError: Error, Equatable, Sendable {
    /// The selected credential status warning changed after it was rendered.
    case credentialStatusReviewChanged
    /// The wallet's retained selection or holder has changed since review.
    case presentationReviewChanged
    /// The SDK input could not be parsed or validated.
    case invalidInput(String)

    /// An invalid OpenID4VP request whose protocol error could not be reported safely.
    /// - Parameters:
    ///   - code: The original OpenID4VP error code.
    ///   - message: The original request-validation message.
    ///   - responseSafetyFailure: The reason the error response was not sent.
    case presentationValidation(code: PresentationErrorCode, message: String, responseSafetyFailure: String)

    /// The wallet found stored data without its matching managed key. Preserve the data and check
    /// the container, Keychain access group and entitlements before starting recovery.
    case databaseKeyMissing(String)

    /// The SDK recognized a database layout it cannot migrate. Preserve the original installation
    /// and use a fresh wallet ID. A driver can also refuse a newer database as an unlock failure.
    case unsupportedDatabaseVersion(String)

    /// The wallet could not read its database. Check access and the original key. This error alone
    /// cannot distinguish an incorrect key from a damaged or temporarily unavailable file.
    case databaseUnlockFailed(String)

    /// The wallet could not configure encrypted storage or protect its key. Check platform access
    /// and the SQLCipher installation before retrying.
    case encryptionConfigurationFailed(String)

    /// Retry when active operations finish or overlapping wallets have closed.
    case storageInUse(String)

    /// A protected wallet-key request failed for a stable, actionable reason.
    case keyUseAuthorization(WalletKeyUseAuthorizationFailure)

    /// Recovery inspection or deletion failed. Use the typed reason and reread state before retrying.
    case signingIdentity(SigningIdentityFailure)

    /// Payment review or authorization failed for a stable reason.
    case paymentConsent(PaymentConsentFailure, message: String)

    /// The SDK encountered an unexpected internal failure.
    case internalFailure(String)
}

/// Stable reasons for refusing payment consent, resolved by the shared wallet core.
public enum PaymentConsentFailure: Equatable, Sendable {
    /// The credential issuer or signature could not be authenticated.
    case untrustedCredential
    /// Required metadata could not be retrieved within the resource limits.
    case metadataUnavailable
    /// The issuer instructions are malformed or incomplete.
    case invalidMetadata
    /// Fetched metadata does not match a supplied integrity reference.
    case integrityMismatch
    /// The schema or inheritance mechanism is not supported.
    case unsupportedSchema
    /// The payment shape, currency or number of authorizations is unsupported.
    case unsupportedPayment
    /// The transaction contains invalid payment values.
    case invalidPayment
    /// No complete preferred-language catalogue is available.
    case missingTranslation
    /// This attempt has no prepared and acknowledged review.
    case consentRequired
    /// The selection or another bound input changed after review.
    case staleConsent
}

extension WalletError: LocalizedError {
    /// Diagnostic text that can include protocol or host details. Keep it out of logs and support records.
    public var errorDescription: String? {
        switch self {
        case .invalidInput(let message),
             .databaseKeyMissing(let message),
             .unsupportedDatabaseVersion(let message),
             .databaseUnlockFailed(let message),
             .encryptionConfigurationFailed(let message),
             .storageInUse(let message),
             .internalFailure(let message):
            return message
        case .presentationValidation(let code, let message, let responseSafetyFailure):
            return "\(code.errorCode): \(message). Error response was not sent: \(responseSafetyFailure)"
        case .paymentConsent(_, let message):
            return message
        case .signingIdentity(let failure):
            return "Signing identity operation failed (\(failure))"
        case .keyUseAuthorization(let failure):
            return "Wallet key authorization failed: \(failure)"
        case .presentationReviewChanged:
            return "Presentation changed. Review the updated selection before sharing."
        case .credentialStatusReviewChanged:
            return "Credential status changed. Review the updated information before sharing."
        }
    }

    /// A localized explanation of why the wallet error occurred.
    public var failureReason: String? {
        nil
    }

    /// A localized recovery suggestion for the wallet error.
    public var recoverySuggestion: String? {
        nil
    }

    /// A localized help anchor for documentation related to the wallet error.
    public var helpAnchor: String? {
        nil
    }
}
