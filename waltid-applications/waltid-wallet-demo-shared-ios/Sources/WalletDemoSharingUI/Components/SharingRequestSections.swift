import SwiftUI
import WalletSDK

/// Shows who is asking, where the wallet will reply and what the user needs to check.
public struct SharingRequestSections: View {
    private let request: SharingRequest
    private let paymentReview: PaymentReviewState
    private let transactions: [ClaimGroup]?
    private let authorizingCards: [PresentationCredentialSelection: String]
    private let notifyingVerifier: Bool

    public init(request: SharingRequest, notifyingVerifier: Bool = false) {
        self.init(request: request, paymentReview: .notRequired, transactions: nil, authorizingCards: [:],
            notifyingVerifier: notifyingVerifier)
    }

    init(request: SharingRequest, paymentReview: PaymentReviewState, transactions: [ClaimGroup]?,
         authorizingCards: [PresentationCredentialSelection: String], notifyingVerifier: Bool = false) {
        self.transactions = transactions
        self.authorizingCards = authorizingCards
        self.request = request
        self.paymentReview = paymentReview
        self.notifyingVerifier = notifyingVerifier
    }

    public var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            VerifierMetadataCard(request: request, notifyingVerifier: notifyingVerifier)
            if let readerTrust = request.readerTrust { ReaderTrustDetails(readerTrust: readerTrust) }

            if let transactions {
                ForEach(transactions) { group in
                    let state = group.transactionType == "urn:eudi:sca:payment:1" ? paymentReview : .notRequired
                    if let authorizer = group.authorizer {
                        authorizingCredential(authorizer, showsPaymentProof: state.consent != nil)
                    }
                    if group.isPaymentTransaction {
                        if state.consent != nil {
                            Text("Sign with a fresh biometric check.", bundle: .module)
                                .fixedSize(horizontal: false, vertical: true)
                        }
                        PaymentConsentView(state: state, transactions: [group])
                    } else {
                        ClaimGroupView(group: group, collapsible: false)
                    }
                }
            } else {
                ForEach(request.transactionData.filter { !$0.isPaymentTransaction }) { group in
                    ClaimGroupView(group: group, collapsible: false)
                }
                PaymentConsentView(state: paymentReview, transactions: request.transactionData.filter(\.isPaymentTransaction))
            }
        }
    }

    private func authorizingCredential(_ selection: PresentationCredentialSelection, showsPaymentProof: Bool) -> some View {
        let cardName = authorizingCards[selection] ?? String(localized: "Selected credential", bundle: .module)
        return MetadataDisclosure(title: String(localized: "Authorizing credential · \(cardName)", bundle: .module),
            initiallyExpanded: false, accessibilityIdentifier: "transaction-authorizer") {
            MetadataDetailList(items: [
                .init(label: String(localized: "Query ID", bundle: .module), value: selection.queryID),
                .init(label: String(localized: "Wallet credential ID", bundle: .module), value: selection.credentialID),
            ])
            if showsPaymentProof {
                Text("The issuer supplies the payment labels. The recipient can verify the signed terms. The wallet reports that you used something you have and a personal characteristic. It does not name the biometric method.", bundle: .module)
                    .font(.footnote)
            }
        }
    }
}

private struct VerifierMetadataCard: View {
    let request: SharingRequest
    let notifyingVerifier: Bool
    @State private var isExpanded = false

    private var requester: SharingRequester? { request.requester }
    private var destination: SharingReplyDestination? { request.replyDestination }

    private var requesterDetails: [MetadataDetailItem] {
        requester?.details.map { MetadataDetailItem(label: $0.label, value: $0.value, linkURI: $0.linkURI) }
            .filter(\.isVisible) ?? []
    }

    private var technicalDetails: [MetadataDetailItem] {
        request.technicalDetails
            .map { MetadataDetailItem(label: $0.label, value: $0.value, linkURI: $0.linkURI) }
            .filter(\.isVisible)
    }

    private var hasAnyContent: Bool {
        requester?.identityName != nil ||
            requester?.verifiedOrigin?.presentableValue != nil ||
            !requesterDetails.isEmpty ||
            request.readerTrust != nil ||
            request.requestEvidence != nil ||
            destination != nil ||
            request.responseProtection != .unknown ||
            !technicalDetails.isEmpty
    }

    var body: some View {
        if hasAnyContent {
            ExpandableMetadataCard(
                title: "Verifier",
                titleAccessibilityIdentifier: WalletAccessibilityID.presentationVerifierSection,
                toggleAccessibilityIdentifier: WalletAccessibilityID.presentationRequesterDetailsToggle,
                isExpanded: $isExpanded
            ) {
                VStack(alignment: .leading, spacing: 4) {
                    MetadataIdentityView(
                        display: requester?.display,
                        fallbackName: requester?.identityName
                            ?? requester?.verifiedOrigin?.presentableValue
                            ?? String(localized: "Verifier", bundle: .module),
                        supportingText: requester?.identityNameCaption
                    )
                    if let requester, !requester.verifiedOriginIsIdentityName,
                       let origin = requester.verifiedOrigin?.presentableValue {
                        Text("Verified website: \(origin)", bundle: .module).foregroundStyle(.secondary)
                    }
                    if let destination {
                        if destination.differsFromVerifierWebsite {
                            Text("Different reply destination", bundle: .module).fontWeight(.semibold)
                        } else if destination.usesHTTPS && destination.httpsOrigin == nil {
                            Text("Check reply destination", bundle: .module).fontWeight(.semibold)
                        }
                        Text("Reply to \(destination.summary)", bundle: .module)
                            .accessibilityIdentifier("review-response-recipient")
                        if !destination.usesHTTPS {
                            Text("Reply does not use HTTPS", bundle: .module).fontWeight(.semibold)
                        }
                        if request.responseProtection == .none {
                            Text("No message-level encryption", bundle: .module).fontWeight(.semibold)
                        } else if request.responseProtection == .unknown {
                            Text("Message encryption unknown", bundle: .module).fontWeight(.semibold)
                        }
                    }
                    if request.requestEvidence?.authentication == .unauthenticated {
                        Text("Request not authenticated", bundle: .module).fontWeight(.semibold)
                    }
                }
                .font(.caption)
                .fixedSize(horizontal: false, vertical: true)
            } details: {
                VStack(alignment: .leading, spacing: 12) {
                    if let destination, destination.summary != destination.address.absoluteString {
                        VStack(alignment: .leading, spacing: 1) {
                            Text("Reply destination", bundle: .module).font(.caption).foregroundStyle(.secondary)
                            Text(verbatim: destination.address.absoluteString)
                                .fixedSize(horizontal: false, vertical: true)
                                .accessibilityIdentifier("review-response-destination")
                        }
                    }
                    if request.requestEvidence?.authentication == .signatureVerified {
                        Text("Request signature verified", bundle: .module).font(.caption)
                    }
                    switch request.requestEvidence?.metadataSource {
                    case .registration:
                        Text("Verifier details come from the wallet’s registration.", bundle: .module).font(.caption)
                    case .requester:
                        Text("The requester supplied the verifier details.", bundle: .module).font(.caption)
                    case nil: EmptyView()
                    }
                    if !requesterDetails.isEmpty {
                        MetadataDetailList(items: requesterDetails)
                            .accessibilityIdentifier(WalletAccessibilityID.presentationRequesterDetails)
                    }
                    if destination != nil || request.responseProtection != .unknown {
                        if !requesterDetails.isEmpty { Divider() }
                        ResponseProtectionDetails(protection: request.responseProtection)
                    }
                    if destination != nil {
                        Group {
                            if notifyingVerifier {
                                Text("The verifier may link the error to this request. Dismissing sends no reply.", bundle: .module)
                            } else {
                                Text("The verifier may link a refusal to this request. Closing sends no reply.", bundle: .module)
                            }
                        }
                        .font(.caption).foregroundStyle(.secondary)
                    }
                    if !technicalDetails.isEmpty {
                        Divider()
                        Text("Technical request details")
                            .font(.caption.weight(.semibold))
                            .accessibilityIdentifier(WalletAccessibilityID.presentationTechnicalDetailsSection)
                        MetadataDetailList(items: technicalDetails)
                            .accessibilityIdentifier(WalletAccessibilityID.verifierTechnicalDetails)
                    }
                }
            }
        }
    }
}

private struct ReaderTrustDetails: View {
    let readerTrust: SharingReaderTrust

    private var headline: String {
        switch readerTrust {
        case .notAuthenticated: return "Reader not authenticated"
        case .pendingVerification: return String(localized: "Reader not verified yet", bundle: .module)
        case .untrusted: return "Reader identity not trusted by this wallet"
        case .trusted: return "Trusted reader"
        }
    }

    private var explanation: String? {
        switch readerTrust {
        case .pendingVerification:
            return String(localized: "The wallet checks any reader signature before sharing.", bundle: .module)
        case .untrusted(let reason):
            return reason
        case .notAuthenticated, .trusted:
            return nil
        }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(headline).font(.subheadline.weight(.medium))
            if let explanation { Text(explanation).font(.caption).foregroundStyle(.secondary) }
            if case .trusted(let readerIdentity) = readerTrust {
                MetadataDetailList(items: [MetadataDetailItem(label: "Reader identity", value: readerIdentity)])
            }
        }
        .accessibilityIdentifier(WalletAccessibilityID.presentationReaderTrustSection)
    }
}

private struct ResponseProtectionDetails: View {
    let protection: SharingResponseProtection

    private var items: [MetadataDetailItem] {
        let value = switch protection {
        case .none: String(localized: "Not requested", bundle: .module)
        case .unknown: String(localized: "Unknown", bundle: .module)
        case .encrypted: String(localized: "Required", bundle: .module)
        }
        var items = [
            MetadataDetailItem(
                label: "Message-level encryption",
                value: value
            ),
        ]
        if case let .encrypted(mechanism, keyManagement, contentEncryption, keyID, thumbprint) = protection {
            items += [
                MetadataDetailItem(label: "Encryption mechanism", value: mechanism.displayName),
                MetadataDetailItem(label: "Key management algorithm", value: keyManagement),
                MetadataDetailItem(label: "Content encryption algorithm", value: contentEncryption),
                MetadataDetailItem(label: "Verifier key ID", value: keyID),
                MetadataDetailItem(label: "Verifier key thumbprint", value: thumbprint),
            ]
        }
        return items
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text("Response protection")
                .font(.caption.weight(.semibold))
            MetadataDetailList(items: items)
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(WalletAccessibilityID.presentationResponseProtectionSection)
    }
}
