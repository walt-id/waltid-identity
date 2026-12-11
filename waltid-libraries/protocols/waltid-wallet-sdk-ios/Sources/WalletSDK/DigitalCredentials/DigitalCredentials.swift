import Foundation
#if os(iOS)
import IdentityDocumentServices
#endif
#if canImport(WalletCore) && os(iOS)
import WalletCore
#endif

/// Outcome of reconciling the wallet's stored credentials with its registration provider.
public enum CredentialRegistrationResult: Equatable, Sendable {
    /// The platform accepted this many entries, including zero for an explicit clear.
    case applied(entryCount: Int)
    /// The SDK saved the desired entries for the host to publish. A reason describes current platform unavailability.
    case projectionSaved(entryCount: Int, unavailableReason: String?)
    /// The provider could not save or replace the entries. An older registration may still be visible.
    case unavailable(reason: String)
}

/// Shared runtime-status bridge used by the SDK and an IdentityDocument provider extension.
///
/// Only Swift can query `IdentityDocumentProviderRegistrationStore`, and only the wallet core knows
/// how the status is stored. So this translates Apple's status into the wallet core's status type and
/// hands it over; neither the App Group key nor the stored spelling of a status is written here.
public enum DigitalCredentialRegistrationStorage {
    #if canImport(WalletCore) && os(iOS)
    /// Desired mdoc registrations of the wallet that currently owns `appGroupIdentifier`.
    ///
    /// This is the wallet's intent, not Apple's state: it is published regardless of provider
    /// authorization so that a later authorization can be reconciled without reissuing credentials.
    ///
    /// The three outcomes are kept apart rather than flattened to a list, because only a published
    /// projection authorizes removing registrations; see ``DesiredRegistrationProjection``.
    ///
    /// - Parameter appGroupIdentifier: App Group shared by the wallet and its provider extension.
    public static func desiredRegistrations(
        appGroupIdentifier: String
    ) -> DesiredRegistrationProjection {
        WalletCoreRuntime.initializeIfNeeded()
        let result = IosIdentityDocumentRegistry.companion
            .readDesiredRegistrations(appGroupIdentifier: appGroupIdentifier)
        if result is IosIdentityDocumentProjectionResultMissing { return .missing }
        if let malformed = result as? IosIdentityDocumentProjectionResultMalformed {
            return .malformed(reason: malformed.reason)
        }
        if let published = result as? IosIdentityDocumentProjectionResultPublished {
            return .published(
                walletID: published.state.walletId,
                registrations: published.state.registrations.map {
                    DesiredIdentityDocumentRegistration(
                        documentIdentifier: $0.documentIdentifier,
                        documentType: $0.documentType
                    )
                }
            )
        }
        // A future case this SDK build does not know about says nothing about the wallet's intent,
        // so it must not authorize mutating Apple's store either.
        return .malformed(reason: "Unrecognized identity document projection state")
    }

    /// Records the authorization observed in Apple's registration store for wallet capability checks.
    ///
    /// Call this when the observed status changes. The wallet still needs the host to reconcile
    /// ``desiredRegistrations(appGroupIdentifier:)`` with Apple's store.
    ///
    /// - Parameters:
    ///   - status: Current authorization reported by the registration store.
    ///   - appGroupIdentifier: App Group shared by the wallet and its provider extension.
    @available(iOS 26.0, *)
    public static func persist(
        status: IdentityDocumentProviderRegistrationStore.Status,
        appGroupIdentifier: String
    ) {
        WalletCoreRuntime.initializeIfNeeded()
        IosIdentityDocumentRegistry.companion.reportRegistrationStatus(
            appGroupIdentifier: appGroupIdentifier,
            status: status.walletRegistrationStatus
        )
    }
    #endif
}

/// One mdoc registration the active wallet wants Apple's registration store to hold.
///
/// Exactly the two values `IdentityDocumentProviderRegistrationStore` takes. How the wallet persists
/// its projection, and which credential a registration came from, are not part of this contract.
public struct DesiredIdentityDocumentRegistration: Equatable, Sendable {
    /// `MobileDocumentRegistration.documentIdentifier` to register under.
    public let documentIdentifier: String
    /// ISO mdoc doctype to register, for example `org.iso.18013.5.1.mDL`.
    public let documentType: String

    /// Creates a desired registration.
    ///
    /// - Parameters:
    ///   - documentIdentifier: Identifier to register the document under.
    ///   - documentType: ISO mdoc doctype to register.
    public init(documentIdentifier: String, documentType: String) {
        self.documentIdentifier = documentIdentifier
        self.documentType = documentType
    }
}

/// What the shared App Group says about the active wallet's desired registrations.
///
/// Deliberately not an array: reconciliation *removes* registrations, and removing one stops the
/// platform offering a document that may still be presentable. Only ``published(walletID:registrations:)``
/// is a statement of intent; the other two mean the intent is unknown and Apple's store must be left
/// exactly as it is.
public enum DesiredRegistrationProjection: Equatable, Sendable {
    /// No wallet has published a projection yet - a fresh install, or a build without the App Group.
    case missing
    /// A projection exists but could not be decoded, so nothing can be concluded from it.
    ///
    /// - Parameter reason: Decoder message, for the log that is the only trace of this on a device.
    case malformed(reason: String)
    /// The active wallet's authoritative desired state.
    ///
    /// An empty list requests removal, including when the holder withdraws entries while keeping
    /// the corresponding credentials in the wallet.
    ///
    /// - Parameters:
    ///   - walletID: Wallet these registrations belong to; the extension must open this wallet.
    ///   - registrations: One desired registration per presentable mdoc credential.
    case published(walletID: String, registrations: [DesiredIdentityDocumentRegistration])
}

#if canImport(WalletCore) && os(iOS)
@available(iOS 26.0, *)
private extension IdentityDocumentProviderRegistrationStore.Status {
    /// An unrecognized future status is reported as unsupported: the conservative choice, since
    /// registration proceeds only for `.authorized`.
    var walletRegistrationStatus: IosIdentityDocumentRegistrationStatus {
        switch self {
        case .authorized: .authorized
        case .notDetermined: .notDetermined
        case .notAuthorized: .notAuthorized
        case .notSupported: .notSupported
        @unknown default: .notSupported
        }
    }
}
#endif

/// Runtime support advertised by the platform adapter, not a compile-time promise.
public struct DigitalCredentialCapabilities: Equatable, Sendable {
    /// Platform that supplied this capability snapshot.
    public let platform: String
    /// Whether the platform APIs required for digital credentials are available.
    public let platformAvailable: Bool
    /// Minimum OS version required by the platform adapter.
    public let minimumOSVersion: String
    /// Whether the last reported platform authorization permits registration. Reconcile entries separately.
    public let registrationAvailable: Bool
    /// Protocol-specific capabilities supported by the platform adapter.
    public let capabilities: [DigitalCredentialCapability]
}

/// Protocol-specific digital credential capability advertised by the wallet.
public struct DigitalCredentialCapability: Equatable, Sendable {
    /// Platform protocol identifier.
    public let protocolIdentifier: String
    /// Credential formats accepted for this protocol.
    public let credentialFormats: [String]
    /// Possible mechanisms. An Annex C reader may be anonymous unless your policy requires trust.
    public let requestProtection: [String]
    /// Response protection mechanisms supported by this protocol.
    public let responseProtection: [String]
    /// Whether the adapter reports support. Check entitlement, reconciliation and request policy separately.
    public let supported: Bool
    /// Reason the protocol is unavailable when ``supported`` is `false`.
    public let unsupportedReason: String?
}

/// Who may receive an Annex C response. Neither choice permits invalid signatures, revoked
/// readers or a failed evaluation. A verified website origin alone does not establish reader trust.
public enum AnnexCReaderPolicy: Sendable {
    /// Require trusted signatures covering the request. On Apple the check finishes after Share.
    case requireTrusted(any ProximityReaderTrustEvaluator)

    /// Permit unsigned requests and valid signatures without established trust. Explain this at consent.
    case allowUntrusted(evaluator: (any ProximityReaderTrustEvaluator)? = nil)
}

/// Parsed ISO 18013-7 request Apple exposes before raw request access is granted.
public struct AnnexCParsedRequest: Equatable, Sendable {
    /// Document requests in the order supplied by the platform.
    public let documents: [AnnexCDocumentRequest]

    /// Every platform-reported reader certificate chain, leaf first in DER. These are unverified
    /// before consent. The wallet compares them with the verified signatures before signing.
    public let readerCertificateChains: [[Data]]

    /// Describes the request available before the holder approves release.
    ///
    /// - Parameters:
    ///   - documents: All requested documents, in platform order.
    ///   - readerCertificateChains: Unverified DER chains, each leaf first. Pass an empty array for an unsigned request.
    public init(documents: [AnnexCDocumentRequest], readerCertificateChains: [[Data]]) {
        self.documents = documents
        self.readerCertificateChains = readerCertificateChains
    }
}

/// Requested document type, requirement and retention intent from Annex C.
public struct AnnexCDocumentRequest: Equatable, Sendable {
    /// ISO mdoc document type requested by the verifier.
    public let documentType: String

    /// Each namespace maps element names to the reader's stated intent to retain the value.
    public let intentToRetain: [String: [String: Bool]]

    /// Whether the holder must select this document. A response always needs at least one document.
    public let mandatory: Bool

    /// Preserves the platform's request for comparison with the raw request after approval.
    ///
    /// - Parameters:
    ///   - documentType: Requested mdoc type.
    ///   - intentToRetain: Each requested namespace and element with its stated retention flag.
    ///   - mandatory: Whether the request requires this document.
    public init(documentType: String, intentToRetain: [String: [String: Bool]], mandatory: Bool) {
        self.documentType = documentType
        self.intentToRetain = intentToRetain
        self.mandatory = mandatory
    }
}

/// Reader-authentication trust result for an Annex C presentation request.
///
/// Only ``trusted(certificateSubject:)`` means the reader was identified, and it requires both a
/// valid signature and an accepting application trust policy. A request whose reader authentication
/// fails cryptographic verification produces no result at all - it is rejected - so every case here
/// describes a request that is still processable, differing in why the reader is not identified.
public enum ReaderTrust: Equatable, Sendable {
    /// The protocol carries no reader authentication, as with the OpenID4VP Digital Credentials API.
    case notApplicable
    /// The request supports reader authentication but carried none, so the reader is anonymous.
    case notAuthenticated
    /// Not checked yet: IdentityDocumentServices withholds the raw request until the user consents.
    ///
    /// The wallet checks any signatures and enforces the configured reader policy at submission.
    /// A permissive policy also accepts an unsigned request. The consent dialog cannot name a
    /// verified reader at this stage.
    case pendingRawRequest
    /// The signature is cryptographically valid, but no application trust policy accepts the reader.
    ///
    /// Not a verification failure. It means the wallet has no basis for telling the user who the
    /// reader is, which is also what a wallet with no configured trust policy always reports.
    case untrusted(reason: String)
    /// Reader authentication is cryptographically valid and an application trust policy accepted it.
    case trusted(certificateSubject: String)
}

/// Consent state retained in the KMP wallet until the raw post-consent request arrives.
public struct AnnexCPresentationPreview: Equatable, Sendable {
    /// In-memory handle on the same open wallet. Submit or discard it within ten minutes.
    /// Earlier eviction is possible. After process loss or reopening, obtain a fresh request.
    public let requestID: String
    /// Verified origin bound to the presentation request.
    public let verifiedOrigin: String
    /// Parsed request that the raw post-consent request must match.
    public let parsedRequest: AnnexCParsedRequest
    /// Credentials eligible for user consent.
    public let credentialOptions: [PresentationCredentialOption]
    /// Required document selections. When empty the holder may choose any nonempty subset.
    public let credentialRequirements: [PresentationCredentialRequirement]
    /// Result of reader-authentication trust evaluation.
    public let readerTrust: ReaderTrust

    /// Creates a value for display or tests. Only a wallet preview creates a usable request ID.
    ///
    /// - Parameters:
    ///   - requestID: Wallet-bound handle used to submit the retained preview.
    ///   - verifiedOrigin: Verified origin bound to the presentation request.
    ///   - parsedRequest: Parsed request the raw post-consent request must match.
    ///   - credentialOptions: Credentials eligible for user consent.
    ///   - credentialRequirements: Required document selections.
    ///   - readerTrust: Result of reader-authentication trust evaluation.
    public init(
        requestID: String,
        verifiedOrigin: String,
        parsedRequest: AnnexCParsedRequest,
        credentialOptions: [PresentationCredentialOption],
        credentialRequirements: [PresentationCredentialRequirement],
        readerTrust: ReaderTrust
    ) {
        self.requestID = requestID
        self.verifiedOrigin = verifiedOrigin
        self.parsedRequest = parsedRequest
        self.credentialOptions = credentialOptions
        self.credentialRequirements = credentialRequirements
        self.readerTrust = readerTrust
    }
}

/// Encrypted ISO 18013-7 response JSON returned to IdentityDocumentServices.
public struct DigitalCredentialResponse: Equatable, Sendable {
    /// Platform protocol identifier for the encrypted response.
    public let protocolIdentifier: String
    /// Protocol response encoded as JSON.
    public let dataJSON: String

    /// Creates an encrypted digital-credential response.
    ///
    /// Public so that provider orchestration outside this package can be exercised against a stand-in
    /// wallet, which is the only way to test a flow the platform starts.
    ///
    /// - Parameters:
    ///   - protocolIdentifier: Platform protocol identifier for the encrypted response.
    ///   - dataJSON: Protocol response encoded as JSON.
    public init(protocolIdentifier: String, dataJSON: String) {
        self.protocolIdentifier = protocolIdentifier
        self.dataJSON = dataJSON
    }
}
