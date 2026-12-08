import SwiftUI
import WalletSDK

/// Shows the requester, any remote reply destination and expandable protocol details.
///
/// OpenID reviews show the signature result even when there are no verifier details to display.
/// Reader authentication is shown separately for transports that provide it.
public struct SharingRequestSections: View {
    private let request: SharingRequest
    private let paymentReview: PaymentReviewState
    private let transactions: [ClaimGroup]?
    private let options: [PresentationCredentialOption]

    public init(request: SharingRequest, compact: Bool = false, paymentReview: PaymentReviewState = .notRequired,
                transactions: [ClaimGroup]? = nil, options: [PresentationCredentialOption] = []) {
        self.transactions = transactions
        self.options = options
        self.request = request
        self.paymentReview = paymentReview
    }

    public var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            if let evidence = request.requestEvidence {
                Text(verbatim: evidence)
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.horizontal, 16)
            }
            VerifierMetadataCard(request: request)
            if let readerTrust = request.readerTrust { ReaderTrustDetails(readerTrust: readerTrust) }

            if let destination = request.responseDestination {
                VStack(alignment: .leading, spacing: 4) {
                    Text("Reply destination", bundle: .module).font(.subheadline.weight(.semibold))
                    Text(verbatim: destination.absoluteString)
                        .fixedSize(horizontal: false, vertical: true)
                        .accessibilityIdentifier("review-response-destination")
                    if request.responseProtection == .none {
                        Text("The reply has no message-level encryption.", bundle: .module)
                            .font(.footnote)
                    } else {
                        Text("The wallet encrypts the reply for the verifier.", bundle: .module)
                            .font(.footnote)
                    }
                    Text("A refusal sends an error the verifier may link to this request. Closing sends no reply.", bundle: .module)
                        .font(.footnote)
                }
                .padding(.horizontal, 16)
            }

            if let transactions {
                ForEach(transactions) { group in
                    if let authorizer = group.authorizer {
                        let card = options.first { $0.selection == authorizer }?.credential
                        VStack(alignment: .leading, spacing: 4) {
                            Text("Authorizing credential", bundle: .module).font(.subheadline.weight(.semibold))
                            Text(verbatim: card?.label ?? card?.format ?? authorizer.queryID)
                            Text(verbatim: "\(authorizer.queryID) · \(authorizer.credentialID)").font(.footnote)
                        }
                        .fixedSize(horizontal: false, vertical: true)
                        .accessibilityIdentifier("transaction-authorizer")
                    }
                    if group.isPaymentTransaction {
                        if group.transactionType == "urn:eudi:sca:payment:1", paymentReview.consent != nil {
                            Text("The issuer supplies the payment labels. Approve with biometrics to sign with this credential. The recipient can verify the signed terms. The wallet reports that you used something you have and a personal characteristic. It does not name the biometric method.", bundle: .module)
                                .fixedSize(horizontal: false, vertical: true)
                        }
                        PaymentConsentView(state: group.transactionType == "urn:eudi:sca:payment:1" ? paymentReview : .notRequired,
                                           transactions: [group])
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
    @State private var isExpanded = false

    private var requester: SharingRequester? { request.requester }

    private var verifiedOriginDetail: MetadataDetailItem? {
        guard let requester, !requester.verifiedOriginIsIdentityName,
              let origin = requester.verifiedOrigin?.presentableValue else { return nil }
        return MetadataDetailItem(label: SharingRequester.verifiedOriginLabel, value: origin)
    }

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
            request.responseProtection != .none ||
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
                MetadataIdentityView(
                    display: requester?.display,
                    fallbackName: requester?.identityName
                        ?? requester?.verifiedOrigin?.presentableValue
                        ?? "Verifier",
                    supportingText: requester?.identityNameCaption
                )
            } details: {
                VStack(alignment: .leading, spacing: 12) {
                    let identityItems = [verifiedOriginDetail].compactMap { $0 } + requesterDetails
                    if !identityItems.isEmpty {
                        MetadataDetailList(items: identityItems)
                            .accessibilityIdentifier(WalletAccessibilityID.presentationRequesterDetails)
                    }
                    if !identityItems.isEmpty { Divider() }
                    ResponseProtectionDetails(protection: request.responseProtection)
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
        case .pendingVerification: return String(localized: "Reader identity is unknown", bundle: .module)
        case .untrusted: return "Reader identity not trusted by this wallet"
        case .trusted: return "Trusted reader"
        }
    }

    private var explanation: String {
        switch readerTrust {
        case .notAuthenticated:
            return "The request carried no reader signature, so this wallet cannot tell you who is asking."
        case .pendingVerification:
            return String(localized: "This demo allows anonymous and untrusted readers. After Share, the wallet checks any supplied signature and stops if it is invalid.", bundle: .module)
        case .untrusted(let reason):
            return reason
        case .trusted:
            return "The reader signature was verified and this wallet recognises the reader."
        }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(headline).font(.subheadline.weight(.medium))
            Text(explanation).font(.caption).foregroundStyle(.secondary)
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
        var items = [
            MetadataDetailItem(
                label: "Message-level encryption",
                value: protection == .none ? "Not requested" : "Required"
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
