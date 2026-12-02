import Foundation

/// Errors thrown by the public Swift wallet SDK facade.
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

    /// Local wallet storage failed.
    case storage(String)

    /// The application-owned backend could not read or commit wallet records.
    case hostStorage(HostWalletStorageError)

    /// Retry when active operations finish or overlapping wallets have closed.
    case storageInUse(String)

    /// A protected wallet-key request failed for a stable, actionable reason.
    case keyUseAuthorization(WalletKeyUseAuthorizationFailure)

    /// Payment review or authorization failed for a stable reason.
    case paymentConsent(PaymentConsentFailure, message: String)

    /// The operation was cancelled.
    case cancelled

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
    /// A localized, user-readable description of the wallet error.
    public var errorDescription: String? {
        switch self {
        case .invalidInput(let message),
             .storage(let message),
             .storageInUse(let message),
             .internalFailure(let message):
            return message
        case .presentationValidation(let code, let message, let responseSafetyFailure):
            return "\(code.errorCode): \(message). Error response was not sent: \(responseSafetyFailure)"
        case .hostStorage(let reason):
            switch reason {
            case .locked: return "Unlock protected storage and reopen the wallet."
            case .unavailable: return "The wallet store is unavailable."
            case .corrupt: return "The stored wallet data failed its integrity check."
            case .inUse: return "Another connection is using the wallet."
            }
        case .paymentConsent(_, let message):
            return message
        case .keyUseAuthorization(let failure):
            return "Wallet key authorization failed: \(failure)"
        case .presentationReviewChanged:
            return "Presentation changed. Review the updated selection before sharing."
        case .credentialStatusReviewChanged:
            return "Credential status changed. Review the updated information before sharing."
        case .cancelled:
            return "The wallet operation was cancelled."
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
