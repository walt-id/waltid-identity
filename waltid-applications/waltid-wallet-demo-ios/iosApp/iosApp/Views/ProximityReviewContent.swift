import SwiftUI
import WalletDemoSharingUI
import WalletSDK
import WalletDemoIdentityDocumentSupport

struct ProximityReviewContent: View {
    @Environment(\.reviewVerifierInitiallyExpanded) private var initiallyExpanded
    let review: ProximityReview
    let selections: [ProximityDocumentSelection]
    let credentialSummaries: [CredentialSummary]
    let credentialDetailsByID: [String: CredentialDetails]
    let onSelectCredential: (Int, String) -> Void
    let onToggleElement: (Int, ProximityElementReference) -> Void
    let continueAfterResponse: Bool
    let onContinueAfterResponseChange: (Bool) -> Void
    let allowContinuation: Bool
    var enabled: Bool = true

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            ProximityReaderMetadataCard(
                review: review,
                credentialDetailsByID: credentialDetailsByID, isExpanded: initiallyExpanded
            ).id(review.reviewID)

            ForEach(review.useCases) { useCase in
                ReviewMetadataSection(title: String(localized: "Reader-stated purpose")) {
                    Text("Use case \(useCase.index + 1)\(useCase.mandatory ? " (mandatory)" : "")")
                        .font(.headline)
                    if useCase.purposeHints.isEmpty {
                        Text("No purpose hint was supplied.")
                    } else {
                        ForEach(Array(useCase.purposeHints.enumerated()), id: \.offset) { _, hint in
                            Text("\(hint.type): \(hint.code) (claimed by reader)")
                        }
                    }
                }
            }

            WalletSection(review.documents.contains { $0.credentialOptions.count > 1 }
                ? "Select credentials to share" : "Requested credentials") {
                VStack(spacing: 0) {
                    ForEach(review.documents) { document in
                        ForEach(Array(document.credentialOptions.enumerated()), id: \.element.id) { index, credential in
                            if index > 0 { Divider() }
                            ReviewCredentialChoice(
                                selected: selections.first(where: { $0.requestIndex == document.requestIndex })?.credentialID == credential.credentialID,
                                enabled: enabled, readOnly: document.credentialOptions.count == 1,
                                onSelect: { onSelectCredential(document.requestIndex, credential.credentialID) }) {
                                if let summary = credentialSummaries.first(where: { $0.id == credential.credentialID }) {
                                    CredentialSummaryRow(summary: .stored(from: summary, includeIssuer: true))
                                } else {
                                    Text(credential.label ?? String(localized: "Wallet credential"))
                                    if let issuer = credential.issuer { Text(issuer).font(.footnote).foregroundStyle(.secondary) }
                                    VStack(alignment: .leading, spacing: 2) {
                                        Text("Valid until")
                                        WalletInstantText(credential.validUntil)
                                    }.font(.footnote)
                                }
                            }.accessibilityIdentifier(WalletAccessibilityID.proximityCredential(
                                requestIndex: document.requestIndex, credentialID: credential.credentialID))
                            CredentialStatusSection(credentialID: credential.credentialID, compact: true)
                        }
                    }
                }
            }
            let intents = Set(selections.flatMap { selection -> [ClaimRetentionIntent] in
                guard let document = review.documents.first(where: { $0.requestIndex == selection.requestIndex }),
                      let credential = document.credentialOptions.first(where: { $0.credentialID == selection.credentialID }) else { return [] }
                return credential.requestedElements.compactMap { element in
                    guard selection.disclosedElements.contains(where: {
                        $0.namespace == element.namespace && $0.elementIdentifier == element.elementIdentifier
                    }) else { return nil }
                    return ClaimRetentionIntent(element.intentToRetain)
                }
            })
            WalletSection("Information to share", subtitle: ClaimRetentionIntent.summary(intents, reader: true)) {
                VStack(spacing: 0) {
                    ForEach(review.documents) { document in
                        if let selection = selections.first(where: { $0.requestIndex == document.requestIndex }),
                           let credential = document.credentialOptions.first(where: { $0.credentialID == selection.credentialID }) {
                            ProximityInformationGroup(document: document, credential: credential, selection: selection,
                                details: credentialDetailsByID[credential.credentialID], onToggleElement: onToggleElement,
                                showsRetention: intents.count > 1, showsCredentialTitle: selections.count > 1, enabled: enabled)
                        }
                    }
                }
            }.accessibilityIdentifier("review-information-to-share")

            ProximityApplicationAuthorizations(review: review, selectedIDs: selections.map(\.credentialID))

            if allowContinuation { Toggle(
                isOn: Binding(
                    get: { continueAfterResponse },
                    set: onContinueAfterResponseChange
                )
            ) {
                VStack(alignment: .leading, spacing: 3) {
                    Text("Stay connected for another request")
                    Text("You will review and approve each new request separately.")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
            }
            .disabled(!enabled)
            .accessibilityIdentifier(WalletAccessibilityID.proximityContinueAfterResponse)
            }
        }
        .accessibilityIdentifier(WalletAccessibilityID.proximityReview)
    }
}

extension CredentialDetails {
    func mdocClaims(namespace: String, elementIdentifier: String) -> [ClaimItem] {
        groups
            .flatMap(\.items)
            .filter { claim in
                claim.pathComponents.first == namespace
                    && claim.pathComponents.dropFirst().first == elementIdentifier
            }
    }
}

struct ProximityApplicationAuthorizations: View {
    let review: ProximityReview
    let selectedIDs: [String]

    var body: some View {
        ForEach(review.applicationAuthorizations, id: \.profileID) { authorization in
            ReviewMetadataSection(title: authorization.displayTitle) {
                Text("Validated application request").font(.headline)
                MetadataDetailList(items: authorization.details.map { MetadataDetailItem(label: $0.label, value: $0.value) })
                ForEach(Array(authorization.deviceSignedElements.enumerated()), id: \.offset) { _, field in
                    if selectedIDs.contains(field.credentialID) {
                        Text("Required device field").font(.subheadline.weight(.semibold))
                        if let label = review.documents.flatMap(\.credentialOptions)
                            .first(where: { $0.credentialID == field.credentialID })?.label {
                            Text(verbatim: label)
                        }
                        Text(verbatim: "\(field.namespace) / \(field.elementIdentifier)")
                        MetadataDisclosure(title: "Encoded value (CBOR, Base64URL)", initiallyExpanded: false) {
                            Text(verbatim: field.valueCBOR.base64EncodedString()
                                .replacingOccurrences(of: "+", with: "-")
                                .replacingOccurrences(of: "/", with: "_")
                                .replacingOccurrences(of: "=", with: ""))
                                .font(.footnote).textSelection(.enabled)
                        }
                    }
                }
            }
        }
    }
}
