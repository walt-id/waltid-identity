import SwiftUI
import WalletSDK

/// The wallet's single presentation-review surface, shared by every transport that can ask for a
/// credential.
///
/// The host owns the transport, the preview handle and the operating-system result; this view owns
/// only the rendering of what the user is being asked and the reporting of what they chose.
public struct SharingReviewView: View {
    @Environment(\.credentialStatusUI) private var statusUI
    @StateObject private var submission = ReviewSubmissionGate<ReviewSubmissionBinding<SharingSubmissionKey?>>()
    private let review: SharingReviewModel
    private let selection: SharingSelection
    private let selectionComplete: Bool
    private let isLoading: Bool
    private let isReadOnly: Bool
    private let onToggleCredential: (PresentationCredentialSelection) -> Void
    private let onToggleDisclosure: (Set<PresentationDisclosureSelection>) -> Void
    private let onSubmit: ([String: String]) -> Void
    private let requestIdentity: AnyHashable?
    private let onReject: (() -> Void)?
    private let onCancel: () -> Void
    private let compact: Bool
    private let showsCredentialStatus: Bool
    private let showActions: Bool
    private let paymentReview: PaymentReviewState
    private let claimReview: ClaimReviewState
    private let onRetryClaimReview: () -> Void
    @State private var normalizedDetails: [CredentialDetails] = []
    private struct NormalizationInput: Equatable {
        let options: [PresentationCredentialOption]
        let includeDisclosures: Bool
    }
    @State private var normalizedInput: NormalizationInput?
    private var usesLegacyClaimReview: Bool { if case .legacy = claimReview { return true }; return false }
    private var normalizationInput: NormalizationInput {
        NormalizationInput(options: review.credentialOptions, includeDisclosures: usesLegacyClaimReview)
    }
    private var isNormalized: Bool { normalizedInput == normalizationInput }
    private var credentialDetails: [CredentialDetails] { isNormalized ? normalizedDetails : [] }

    /// Renders one sharing review.
    ///
    /// - Parameters:
    ///   - review: What the user is being asked to share, already mapped off the transport's preview.
    ///   - selection: Credentials and disclosures currently chosen.
    ///   - selectionComplete: Whether the request is satisfied, which is what enables Share.
    ///   - isLoading: Whether an operation is in flight, which disables every action.
    ///   - isReadOnly: Whether the review is a record of a finished presentation rather than a prompt.
    ///   - onReject: Sends a protocol-level refusal to the requester. Pass `nil` for transports with
    ///     no such message - the platform Digital Credentials APIs return a cancellation instead, and
    ///     offering both Reject and Cancel there would promise the requester gets told two different
    ///     things.
    public init(
        review: SharingReviewModel,
        selection: SharingSelection,
        selectionComplete: Bool,
        isLoading: Bool = false,
        isReadOnly: Bool = false,
        onToggleCredential: @escaping (PresentationCredentialSelection) -> Void,
        onToggleDisclosure: @escaping (Set<PresentationDisclosureSelection>) -> Void,
        onSubmit: @escaping ([String: String]) -> Void,
        onReject: (() -> Void)? = nil,
        onCancel: @escaping () -> Void,
        compact: Bool = false,
        showActions: Bool = true,
        showsCredentialStatus: Bool = true,
        paymentReview: PaymentReviewState = .notRequired,
        claimReview: ClaimReviewState = .legacy,
        onRetryClaimReview: @escaping () -> Void = {},
        requestIdentity: AnyHashable? = nil
    ) {
        self.review = review
        self.selection = selection
        self.selectionComplete = selectionComplete
        self.isLoading = isLoading
        self.isReadOnly = isReadOnly
        self.onToggleCredential = onToggleCredential
        self.onToggleDisclosure = onToggleDisclosure
        self.onSubmit = onSubmit
        self.onReject = onReject
        self.onCancel = onCancel
        self.compact = compact
        self.showsCredentialStatus = showsCredentialStatus
        self.showActions = showActions
        self.paymentReview = paymentReview
        self.claimReview = claimReview
        self.onRetryClaimReview = onRetryClaimReview
        self.requestIdentity = requestIdentity
    }

    @ViewBuilder
    private func disclosureChoices(_ option: PresentationCredentialOption) -> some View {
        let current = selection.disclosures.forSelectedCredentials([option.selection])
        ForEach(option.disclosureChoices.indices, id: \.self) { index in
            let paths = option.disclosureChoices[index]
            let choice = option.selections(for: paths)
            let names = paths.map { path in option.disclosures.first { $0.path == path }?.name ?? path }
            let details = names.isEmpty ? "Required information only" : names.joined(separator: ", ")
            let title = "Option \(index + 1) · \(details)"
            if isReadOnly {
                if current == choice { Text(verbatim: title).padding() }
            } else {
                Button {
                    if current != choice { onToggleDisclosure(current.symmetricDifference(choice)) }
                } label: {
                    Label(title, systemImage: current == choice ? "largecircle.fill.circle" : "circle")
                        .frame(maxWidth: .infinity, alignment: .leading).padding()
                }
                .accessibilityAddTraits(current == choice ? .isSelected : [])
                .disabled(isLoading)
            }
        }
    }

    private var queryLabels: [String: String] {
        guard review.request.readerTrust == nil,
              review.credentialRequirements.contains(where: { !$0.required || $0.options.count > 1 }) else { return [:] }
        var labels: [String: String] = [:]
        for option in review.credentialOptions where labels[option.queryID] == nil {
            labels[option.queryID] = "Group \(labels.count + 1)"
        }
        return labels
    }

    @ViewBuilder
    private func credentialGroups(_ labels: [String: String]) -> some View {
        ForEach(review.credentialRequirements.indices, id: \.self) { index in
            let requirement = review.credentialRequirements[index]
            let choices = requirement.options.compactMap { ids -> String? in
                let names = ids.compactMap { labels[$0] }
                return names.count == ids.count ? names.joined(separator: " and ") : nil
            }
            if !choices.isEmpty {
                let role = requirement.required ? "Required" : "Optional"
                Text(verbatim: role + " · " + choices.joined(separator: " or "))
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.horizontal, 16).padding(.vertical, 4)
            }
        }
    }

    public var body: some View {
        let labels = queryLabels
        let transactions = claimReview.canConfirm ? claimReview.previous?.transactions : nil
        let authorizingCards = transactions?.contains(where: { $0.authorizer != nil }) == true
            ? SharingAuthorizerCard.forOptions(review.credentialOptions, details: credentialDetails) : [:]
        VStack(alignment: .leading, spacing: 14) {
            if showActions { ReviewChangedNotice(submission) }
            SharingRequestSections(request: review.request, paymentReview: paymentReview,
                                   transactions: transactions, authorizingCards: authorizingCards.mapValues(\.label))

            if !review.credentialOptions.isEmpty && credentialDetails.isEmpty {
                WalletProgressRow("Loading credentials…")
            }

            WalletSection(compact || !review.credentialOptions.contains(where: review.allowsCredentialSelection)
                ? "Requested credentials" : "Select credentials to share") {
                VStack(spacing: 0) {
                    if review.credentialOptions.isEmpty {
                        Text("No credentials available").font(.caption).foregroundStyle(.secondary).padding(16)
                    }
                    if !labels.isEmpty { credentialGroups(labels) }
                    ForEach(Array(review.credentialOptions.enumerated()), id: \.element.id) { index, option in
                        if let details = credentialDetails.first(where: { $0.id == option.selection.id }) {
                            if index > 0 { Divider() }
                            let annexC = review.request.readerTrust != nil
                            let required = review.requiresQuery(option.queryID)
                            if let label = labels[option.queryID] {
                                Text(verbatim: label).font(.subheadline.weight(.semibold))
                                    .frame(maxWidth: .infinity, alignment: .leading)
                                    .padding(.horizontal, 16).padding(.vertical, 8)
                            }
                            if annexC {
                                VStack(alignment: .leading, spacing: 4) {
                                    Text(required ? "Required document" : "Optional document", bundle: .module)
                                        .font(.subheadline.weight(.semibold))
                                    let fields = option.disclosures.filter { $0.annexCElement != nil }
                                    let intents = Set(fields.map { ClaimRetentionIntent($0.intentToRetain) })
                                    if intents.count == 1, let intent = intents.first {
                                        Text("Reader retention: \(intent.label)", bundle: .module).font(.caption)
                                    } else {
                                        ForEach(fields) { field in
                                            if let element = field.annexCElement {
                                                Text(verbatim: "\(element) · \(ClaimRetentionIntent(field.intentToRetain).label)").font(.caption)
                                            }
                                        }
                                    }
                                }
                                .padding(.horizontal, 16)
                                .padding(.vertical, 8)
                            }
                            SharingCredentialRow(option: option, details: details, selection: selection,
                                isLoading: isLoading, isReadOnly: isReadOnly || !review.allowsCredentialSelection(option),
                                onToggleCredential: onToggleCredential,
                                hasAlternatives: required &&
                                    review.credentialOptions.filter { $0.queryID == option.queryID }.count > 1,
                                showsCredentialStatus: showsCredentialStatus,
                                showAdditionalInformationHint: usesLegacyClaimReview,
                                cardNumber: authorizingCards[option.selection]?.number)
                            if option.groupedChoices && option.disclosureChoices.count > 1 && selection.credentials.contains(option.selection) {
                                disclosureChoices(option)
                            }
                        }
                    }
                }
            }
            if case .legacy = claimReview {
            let groups = review.informationToShare(selection: selection, details: credentialDetails)
            WalletSection(String(localized: "Information to share", bundle: .module)) {
                VStack(spacing: 0) {
                    if groups.isEmpty {
                        Text("Select a credential to see what will be shared.", bundle: .module)
                            .font(.body).padding(16)
                    }
                    ForEach(Array(groups.enumerated()), id: \.element.id) { index, group in
                        if index > 0 { Divider() }
                        let showTitle = review.credentialOptions.count > 1 || groups.count > 1 ||
                            !group.options.allSatisfy { review.requiresQuery($0.queryID) }
                        ReviewInformationGroup(title: showTitle ? group.details.cardSummary.title : nil) {
                            ForEach(Array(group.fields.enumerated()), id: \.element.id) { index, field in
                                if index > 0 { Divider() }
                                if !field.optionalSelections.isEmpty && !isReadOnly {
                                    Toggle(isOn: Binding(get: { field.included }, set: { include in
                                        onToggleDisclosure(Set(field.optionalSelections.filter { selection.disclosures.contains($0) != include }))
                                    })) { fieldContent(field) }
                                    .toggleStyle(ReviewCheckboxToggleStyle()).disabled(isLoading)
                                    .accessibilityIdentifier(WalletAccessibilityID.presentationDisclosureToggle(field.optionalSelections.sorted { $0.id < $1.id }[0].id))
                                } else { fieldContent(field) }
                            }
                            if group.fields.isEmpty { Text("No additional information to share.", bundle: .module).font(.footnote) }
                        }
                    }
                }
            }.accessibilityElement(children: .contain)
                .accessibilityIdentifier("review-information-to-share")
            } else {
                EffectiveSharingInformationView(state: claimReview, enabled: !isLoading, readOnly: isReadOnly,
                    hasCredentialChoice: review.credentialOptions.count > 1,
                    onToggle: { onToggleDisclosure([$0]) }, onRetry: onRetryClaimReview)
            }

            if !isReadOnly && showActions {
                ReviewActions(
                    gate: submission,
                    selectionComplete: selectionComplete && isNormalized && claimReview.canConfirm && requestIdentity != nil,
                    isLoading: isLoading,
                    reviewKey: requestIdentity.map { SharingSubmissionKey(requestIdentity: $0, review: review, selection: selection, claimReview: claimReview) },
                    credentialStatuses: statusUI.selectedStatuses(review: review, selection: selection),
                    onSubmit: onSubmit,
                    onReject: onReject,
                    onCancel: onCancel,
                    paymentReview: paymentReview,
                    isPayment: review.request.hasPaymentTransaction
                )
            }
        }
        .preference(key: SharingReviewReadinessKey.self, value: isNormalized ? review.credentialOptions : [])
        .task(id: normalizationInput) { [input = normalizationInput] in
            normalizedInput = nil
            normalizedDetails = []
            let snapshot = await CredentialDisplayNormalizer.sharingDetails(
                for: input.options, includeDisclosures: input.includeDisclosures
            )
            guard !Task.isCancelled else { return }
            normalizedDetails = snapshot
            normalizedInput = input
        }
    }

    private func fieldContent(_ field: SharingInformationField) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            ClaimValueRow(item: field.item)
            if let element = field.annexCElement {
                Text(verbatim: element).font(.footnote).foregroundStyle(.secondary)
            }
            if field.alwaysIncluded || !field.optionalSelections.isEmpty {
                Text(!field.included ? "Not shared" : field.alwaysIncluded ? "Always included by this credential" : "Optional")
                    .font(.footnote).foregroundStyle(.secondary)
            }
        }
    }
}

/// A card number is shared by the chooser and the payment authorization disclosure.
struct SharingAuthorizerCard {
    let label: String
    let number: Int?

    static func forOptions(_ options: [PresentationCredentialOption], details: [CredentialDetails]) -> [PresentationCredentialSelection: Self] {
        let titles = Dictionary(details.map { ($0.id, $0.cardTitle) }, uniquingKeysWith: { first, _ in first })
        let cards = options.compactMap { option in
            titles[option.selection.id].map { (selection: option.selection, title: $0) }
        }
        return Dictionary(grouping: cards, by: { $0.title }).values.reduce(into: [:]) { result, sameTitle in
            let ids = sameTitle.map { $0.selection.credentialID }.reduce(into: [String]()) { ids, id in
                if !ids.contains(id) { ids.append(id) }
            }
            for card in sameTitle {
                let number = ids.count > 1 ? ids.firstIndex(of: card.selection.credentialID).map { $0 + 1 } : nil
                let label = number.map { String(localized: "\(card.title), card \($0)", bundle: .module) } ?? card.title
                result[card.selection] = Self(label: label, number: number)
            }
        }
    }
}

/// The exact options whose normalized rows entered layout. Hosts gate confirmation on this snapshot.
public struct SharingReviewReadinessKey: PreferenceKey {
    public static let defaultValue: [PresentationCredentialOption] = []
    public static func reduce(value: inout [PresentationCredentialOption], nextValue: () -> [PresentationCredentialOption]) {
        value += nextValue()
    }
}
