import SwiftUI
import WalletSDK

/// Shows who is asking, where the wallet will reply and what the user needs to check.
public struct SharingRequestSections: View {
    @Environment(\.reviewVerifierInitiallyExpanded) private var initiallyExpanded
    private let request: SharingRequest
    private let paymentReview: PaymentReviewState
    private let transactions: [ReviewedTransactionSection]?
    private let notifyingVerifier: Bool

    public init(request: SharingRequest, notifyingVerifier: Bool = false) {
        self.init(request: request, paymentReview: .notRequired, transactions: nil,
            notifyingVerifier: notifyingVerifier)
    }

    init(request: SharingRequest, paymentReview: PaymentReviewState, transactions: [ReviewedTransactionSection]?,
         notifyingVerifier: Bool = false) {
        self.transactions = transactions
        self.request = request
        self.paymentReview = paymentReview
        self.notifyingVerifier = notifyingVerifier
    }

    public var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            VerifierMetadataCard(request: request, notifyingVerifier: notifyingVerifier, isExpanded: initiallyExpanded)

            if let transactions {
                ForEach(transactions) { transaction in
                    let group = transaction.group
                    if group.isPaymentTransaction {
                        PaymentConsentView(state: transaction.payment, transactions: [group])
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

}

private struct VerifierMetadataCard: View {
    let request: SharingRequest
    let notifyingVerifier: Bool
    @State var isExpanded = false

    private var requester: SharingRequester? { request.requester }
    private var destination: SharingReplyDestination? { request.replyDestination }

    private var replyOnly: Bool {
        requester?.identityName == nil && requester?.verifiedOrigin == nil && destination != nil
    }

    private var hasWarning: Bool {
        let replyWarning = destination.map { !$0.usesHTTPS || $0.httpsOrigin == nil || $0.differsFromVerifierWebsite } ?? false
        switch request.readerTrust {
        case .untrusted, .notAuthenticated: return true
        default: return replyWarning || request.requestEvidence?.authentication == .unauthenticated ||
            (destination != nil && request.responseProtection == .none)
        }
    }

    private var details: [MetadataDetailItem] {
        var items: [MetadataDetailItem] = []
        if let requester, !requester.verifiedOriginIsIdentityName {
            items.append(.init(label: SharingRequester.verifiedOriginLabel, value: requester.verifiedOrigin))
        }
        if let destination {
            items.append(.init(label: "Reply address", value: destination.address.absoluteString))
            if destination.differsFromVerifierWebsite {
                items.append(.init(label: "Different reply destination", value: "The reply address has a different origin from the verifier’s website."))
            }
            if !destination.usesHTTPS {
                items.append(.init(label: "Connection", value: "The reply address does not use HTTPS."))
            } else if destination.httpsOrigin == nil {
                items.append(.init(label: "Check reply destination", value: "The wallet cannot identify a standard website origin for this reply address."))
            }
        }
        if let evidence = request.requestEvidence {
            items.append(.init(label: "Request authentication", value: evidence.authentication == .signatureVerified
                ? "Request signature verified" : "Request not authenticated"))
            if let source = evidence.metadataSource {
                items.append(.init(label: "Verifier details", value: source == .registration
                    ? "From the wallet’s registration" : "Supplied by the requester"))
            }
        }
        return items.filter(\.isVisible)
    }

    private var technicalDetails: [MetadataDetailItem] {
        request.technicalDetails
            .map { MetadataDetailItem(label: $0.label, value: $0.value, linkURI: $0.linkURI) }
            .filter(\.isVisible)
    }

    private var hasAnyContent: Bool {
        requester?.hasContent == true ||
            !details.isEmpty ||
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
                hasWarning: hasWarning,
                isExpanded: $isExpanded
            ) {
                MetadataIdentityView(
                    display: requester?.display,
                    fallbackName: requester?.identityName ?? requester?.verifiedOrigin?.presentableValue
                        ?? destination?.summary ?? String(localized: "Verifier", bundle: .module),
                    supportingText: replyOnly ? String(localized: "Reply address", bundle: .module) : requester?.identityNameCaption
                )
            } details: {
                VStack(alignment: .leading, spacing: 12) {
                    if !details.isEmpty {
                        MetadataDetailList(items: details)
                            .accessibilityIdentifier(WalletAccessibilityID.presentationRequesterDetails)
                    }
                    if let reader = request.readerTrust { ReaderTrustDetails(readerTrust: reader) }
                    ResponseProtectionDetails(protection: request.responseProtection)
                    if let requester {
                        MetadataDetailList(items: requester.details.map { .init(label: $0.label, value: $0.value, linkURI: $0.linkURI) })
                    }
                    if notifyingVerifier {
                        Text("The verifier can link a reported error to this request.", bundle: .module)
                            .font(.caption).foregroundStyle(.secondary)
                    } else if destination != nil {
                        Text("Reject sends a refusal to the verifier. Closing sends no response.", bundle: .module)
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
        case .notAuthenticated: return String(localized: "The reader did not authenticate this request.", bundle: .module)
        case .trusted: return nil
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
