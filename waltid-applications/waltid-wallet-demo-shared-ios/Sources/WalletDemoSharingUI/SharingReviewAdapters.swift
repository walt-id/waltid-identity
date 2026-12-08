import Foundation
import WalletSDK

private extension PresentationRequestAuthentication {
    func reviewRequester(_ metadata: VerifierMetadata?) -> (requester: SharingRequester?, evidence: String) {
        let signature = switch self {
        case .authenticated: String(localized: "The wallet verified the request signature.", bundle: .module)
        case .unauthenticated: String(localized: "The wallet could not authenticate this request.", bundle: .module)
        }
        guard let metadata else { return (nil, signature) }
        let requester = SharingRequester(display: metadata.display, details: [
            SharingDetail(label: "Client URI", value: metadata.clientURI, linkURI: metadata.clientURI),
            SharingDetail(label: "Privacy policy", value: metadata.policyURI, linkURI: metadata.policyURI),
            SharingDetail(label: "Terms of service", value: metadata.termsOfServiceURI, linkURI: metadata.termsOfServiceURI),
        ])
        guard requester.hasContent else { return (nil, signature) }
        let source = metadata.fromRegistration
            ? String(localized: "Verifier details come from the wallet’s registration.", bundle: .module)
            : String(localized: "The requester supplied the verifier details.", bundle: .module)
        return (requester, signature + " " + source)
    }
}

/// Maps a normal OpenID4VP preview onto the shared review model.
///
/// The dependency direction matters more than the mapping does: the protocol preview is translated
/// into the review model, never the other way round. A transport that instead impersonated an
/// OpenID4VP preview would have to invent the fields it has no answer for.
public extension PresentationPreview {
    /// The review the user is shown for this OpenID4VP presentation request.
    func sharingReview() -> SharingReviewModel {
        SharingReviewModel(
            request: request.sharingRequest(),
            credentialOptions: credentialOptions,
            credentialRequirements: credentialRequirements
        )
    }
}

public extension PresentationRequest {
    /// The request concepts of a normal OpenID4VP presentation request.
    func sharingRequest() -> SharingRequest {
        let identity = requestAuthentication.reviewRequester(verifierMetadata)
        return SharingRequest(
            requester: identity.requester,
            requestEvidence: identity.evidence,
            // Plain OpenID4VP has no reader authentication concept, so no reader-trust section is
            // offered rather than one reporting an absent reader.
            readerTrust: nil,
            responseProtection: responseEncryption.sharingResponseProtection(mechanism: .jwe),
            responseDestination: responseURI,
            transactionData: CredentialDisplayNormalizer.transactionDataGroups(for: transactionData),
            technicalDetails: [
                SharingDetail(label: "Client ID", value: clientID),
                SharingDetail(label: "State", value: state),
                SharingDetail(label: "Nonce", value: nonce),
            ]
        )
    }
}

public extension PartialPresentationRequest {
    /// The request concepts of an OpenID4VP request the wallet refuses to satisfy.
    ///
    /// A rejected request still deserves a review surface: the user has to see who asked before
    /// deciding whether to notify them.
    func sharingRequest() -> SharingRequest {
        let identity = requestAuthentication.reviewRequester(verifierMetadata)
        return SharingRequest(
            requester: identity.requester,
            requestEvidence: identity.evidence,
            readerTrust: nil,
            responseProtection: responseEncryption.sharingResponseProtection(mechanism: .jwe),
            responseDestination: responseURI,
            transactionData: [],
            technicalDetails: [
                SharingDetail(label: "Client ID", value: clientID),
                SharingDetail(label: "State", value: state),
                SharingDetail(label: "Nonce", value: nonce),
            ]
        )
    }
}

/// Maps an ISO 18013-7 Annex C preview onto the shared review model.
///
/// Annex C carries no OpenID4VP request parameters, so the review gets no client ID, state or
/// response URI at all. The requested documents and elements are reviewed through the same credential
/// and disclosure components every other transport uses, which is what makes them comparable.
public extension AnnexCPresentationPreview {
    /// The review the user is shown for this Annex C presentation request.
    func sharingReview() -> SharingReviewModel {
        try SharingReviewModel(
            request: SharingRequest(
                // The platform authenticates the website origin before consent. The origin both
                // heads the section and stays labelled as the verified fact it is.
                requester: SharingRequester(
                    fallbackName: verifiedOrigin,
                    verifiedOrigin: verifiedOrigin
                ),
                readerTrust: readerTrust.sharingReaderTrust(),
                // Annex C always session-encrypts the device response; there is no unencrypted
                // variant to report, so this states the mechanism rather than asking whether
                // encryption was requested.
                responseProtection: .encrypted(
                    mechanism: .annexCHPKE,
                    keyManagementAlgorithm: Self.annexCKeyManagementAlgorithm,
                    contentEncryptionAlgorithm: Self.annexCContentEncryptionAlgorithm
                ),
                technicalDetails: [
                    SharingDetail(
                        label: "Requested documents",
                        value: parsedRequest.documents
                            .map(\.documentType)
                            .joined(separator: ", ")
                            .presentableValue
                    ),
                ]
            ),
            credentialOptions: credentialOptions,
            credentialRequirements: credentialRequirements
        )
    }

    /// HPKE key encapsulation ISO 18013-7 Annex C mandates for the session key.
    private static var annexCKeyManagementAlgorithm: String { "DHKEM(P-256, HKDF-SHA256)" }
    /// AEAD ISO 18013-7 Annex C mandates for the sealed device response.
    private static var annexCContentEncryptionAlgorithm: String { "AES-128-GCM" }
}

public extension ReaderTrust {
    /// Translates SDK reader-trust states into review states.
    ///
    /// ``ReaderTrust/notApplicable`` becomes `nil` rather than a state, because "this protocol has no
    /// reader authentication" is answered by omitting the section, not by rendering one.
    func sharingReaderTrust() -> SharingReaderTrust? {
        switch self {
        case .notApplicable: return nil
        case .notAuthenticated: return .notAuthenticated
        case .pendingRawRequest: return .pendingVerification
        case .untrusted(let reason): return .untrusted(reason: reason)
        case .trusted(let certificateSubject): return .trusted(readerIdentity: certificateSubject)
        }
    }
}

private extension PresentationResponseEncryption {
    /// The response protection this encryption requirement describes.
    func sharingResponseProtection(mechanism: SharingEncryptionMechanism) -> SharingResponseProtection {
        switch self {
        case .notRequired:
            return .none
        case .required(let details):
            return .encrypted(
                mechanism: mechanism,
                keyManagementAlgorithm: details.keyManagementAlgorithm,
                contentEncryptionAlgorithm: details.contentEncryptionAlgorithm,
                verifierKeyID: details.verifierKeyID,
                verifierKeyThumbprint: details.verifierKeyThumbprint
            )
        }
    }
}
