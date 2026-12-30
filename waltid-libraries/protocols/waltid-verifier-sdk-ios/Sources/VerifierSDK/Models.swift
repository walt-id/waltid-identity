import CryptoKit
import Foundation
import Security

public enum VerifierError: Error, Sendable, Equatable {
    case invalidConfiguration, unavailable, signingFailed, closed, busy
}

public enum Engagement: Sendable, Hashable, CaseIterable { case qr, nfc }

public struct RequestedElement: Sendable, Hashable {
    public let namespace: String
    public let name: String
    public let required: Bool
    public let intentToRetain: Bool

    public init(namespace: String, name: String, required: Bool = true, intentToRetain: Bool = false) {
        self.namespace = namespace
        self.name = name
        self.required = required
        self.intentToRetain = intentToRetain
    }
}

public struct RequestedDocument: Sendable, Hashable {
    public let docType: String
    public let elements: [RequestedElement]

    public init(docType: String, elements: [RequestedElement]) {
        self.docType = docType
        self.elements = elements
    }
}

/// A leaf-first DER chain and a signer for the ReaderAuth COSE structure.
public struct ReaderIdentity: Sendable {
    public let chain: [Data]
    let sign: @Sendable (Data) async throws -> Data

    /// The signer must return a raw 64-byte ES256 signature.
    public init(chain: [Data], sign: @escaping @Sendable (Data) async throws -> Data) {
        self.chain = chain
        self.sign = sign
    }

    /// Sign using a Keychain or Secure Enclave handle. The private key stays with Security.framework.
    public init(chain: [Data], privateKey: SecKey) throws {
        guard let leaf = chain.first, let certificate = SecCertificateCreateWithData(nil, leaf as CFData),
              let expected = SecCertificateCopyKey(certificate),
              let actual = SecKeyCopyPublicKey(privateKey),
              let expectedBytes = SecKeyCopyExternalRepresentation(expected, nil),
              let actualBytes = SecKeyCopyExternalRepresentation(actual, nil),
              (expectedBytes as Data) == (actualBytes as Data), CFDataGetLength(actualBytes) == 65,
              SecKeyIsAlgorithmSupported(privateKey, .sign, .ecdsaSignatureMessageX962SHA256)
        else { throw VerifierError.invalidConfiguration }

        let signer = PlatformSigner(key: privateKey)
        self.init(chain: chain) { payload in try signer.sign(payload) }
    }
}

// Security exposes an opaque key handle without Sendable annotations. This wrapper
// retains it privately and serializes signing when an identity is shared by sessions.
private final class PlatformSigner: @unchecked Sendable {
    private let lock = NSLock()
    private let key: SecKey
    init(key: SecKey) { self.key = key }

    func sign(_ payload: Data) throws -> Data {
        lock.lock()
        defer { lock.unlock() }
        try Task.checkCancellation()
        guard let signature = SecKeyCreateSignature(
            key, .ecdsaSignatureMessageX962SHA256, payload as CFData, nil
        ) else { throw VerifierError.signingFailed }
        return try P256.Signing.ECDSASignature(derRepresentation: signature as Data).rawRepresentation
    }
}

/// Checks the application can turn on or off. Issuer signature, data integrity, device authentication,
/// key authorization and age proofs always run and have no setting.
public enum VerificationPolicy: String, Sendable, Hashable, CaseIterable {
    /// Signer certificate rules for the document type: ISO 18013-5 for mDLs and ETSI for EU PIDs.
    case certificateProfile
    /// The signed document is inside its validity period.
    case documentValidity
    /// The issuing country or state agrees between the certificates and the document.
    case issuerJurisdiction
    /// The issuer has not revoked the document. Needs a network connection.
    case credentialStatus

    /// Policies that run without a network connection.
    public static let defaults: Set<VerificationPolicy> = [.certificateProfile, .documentValidity, .issuerJurisdiction]
}

public enum PolicyOutcome: String, Sendable {
    case passed, failed
    /// Turned off, or made unnecessary by an earlier result.
    case skipped
    /// Nothing to check for this document.
    case notApplicable
    /// No decision was possible, for example without a network connection.
    case unavailable
}

public struct PolicyResult: Sendable, Equatable {
    public let docType: String
    public let policy: VerificationPolicy
    public let outcome: PolicyOutcome
    /// Stable reason identifiers without certificate contents or disclosed values.
    public let detail: String?
}

public struct ProximityVerificationConfiguration: Sendable {
    public let documents: [RequestedDocument]
    public let issuerRoots: [Data]
    public let engagement: Engagement
    public let identity: ReaderIdentity?
    public let central: Bool
    public let peripheral: Bool
    public let timeoutSeconds: Int
    /// A policy left out is reported as skipped and cannot reject a document.
    public let policies: Set<VerificationPolicy>

    public init(documents: [RequestedDocument], issuerRoots: [Data], engagement: Engagement,
                identity: ReaderIdentity? = nil, central: Bool = true, peripheral: Bool = true,
                timeoutSeconds: Int = 120, policies: Set<VerificationPolicy> = VerificationPolicy.defaults) {
        self.documents = documents
        self.issuerRoots = issuerRoots
        self.engagement = engagement
        self.identity = identity
        self.central = central
        self.peripheral = peripheral
        self.timeoutSeconds = timeoutSeconds
        self.policies = policies
    }
}

public struct ProximityVerificationCapabilities: Sendable, Equatable {
    public let unavailableReason: String?
    public let unavailableCode: String?
}

public enum VerificationPhase: String, Sendable {
    case checkingPrerequisites, prerequisitesRequired, awaitingEngagement, connecting
    case sendingRequest, awaitingResponse, receivingResponse, decodingResponse, verifying, checkingStatus
    case closing, completed, failed, cancelled
}

public enum VerificationVerdict: String, Sendable {
    case verified, untrusted, invalid, incomplete, declined
    /// An enabled policy could not reach a decision. Do not accept the presentation.
    case indeterminate
}

public enum VerificationFailure: String, Sendable {
    case timeout, invalidEngagement, protocolError, peerResponse, signing, transport
}

public struct VerifiedElement: Sendable, Equatable {
    public let namespace: String
    public let name: String
    public let source: String
    public let valueCbor: Data?
    /// Actual authenticated identifier when an element was disclosed.
    public let signedName: String?
    /// Issuer-signed answer to the requested mDL age threshold.
    public let ageOver: Bool?
    public let displayText: String?
    public let binaryValue: Data?
}

public struct VerifiedDocument: Sendable, Equatable {
    public let docType: String
    public let trusted: Bool
    public let authentication: String
    public let elements: [VerifiedElement]
}

/// Only a verified verdict satisfies all mandatory checks and enabled policies.
public struct VerificationResult: Sendable, Equatable {
    public let verdict: VerificationVerdict
    public let documents: [VerifiedDocument]
    /// True only when the issuer's status was read for every presented document.
    public let revocationChecked: Bool
    public let failedCheck: String?
    /// Outcome of every policy for each presented document, including rejected documents.
    public let policies: [PolicyResult]
}

public struct ProximityVerificationState: Sendable, Equatable {
    public let phase: VerificationPhase
    public let message: String?
    public let result: VerificationResult?
    public let failure: VerificationFailure?
}
