import SwiftUI
import WalletSDK

struct SharingCredentialRow: View {
    let option: PresentationCredentialOption
    let details: CredentialDetails
    let selection: SharingSelection
    let isLoading: Bool
    let isReadOnly: Bool
    let onToggleCredential: (PresentationCredentialSelection) -> Void
    let hasAlternatives: Bool
    var showsCredentialStatus = true
    var showAdditionalInformationHint = true
    var cardNumber: Int? = nil

    var body: some View {
        let extras = informationFields(option: option, details: details, disclosures: []).filter { $0.alwaysIncluded }
            .map { $0.item.label }.reduce(into: [String]()) { labels, label in
                if !labels.contains(label) { labels.append(label) }
            }
        VStack(alignment: .leading, spacing: 0) {
        ReviewCredentialChoice(selected: selection.credentials.contains(option.selection), multiple: option.multiple || !hasAlternatives,
            enabled: !isLoading, readOnly: isReadOnly,
            hint: !showAdditionalInformationHint || extras.isEmpty ? nil : "Also shares " + extras.prefix(2).joined(separator: ", ")
                + (extras.count > 2 ? " and \(extras.count - 2) more" : ""),
            onSelect: { onToggleCredential(option.selection) }) {
                VStack(alignment: .leading, spacing: 4) {
                    CredentialSummaryRow(summary: details.cardSummary)
                    if let cardNumber {
                        Text("Card \(cardNumber)", bundle: .module).font(.caption).foregroundStyle(.secondary)
                    }
                }
                .accessibilityIdentifier(WalletAccessibilityID.presentationCredential(option.selection.id))
            }
            .accessibilityIdentifier(WalletAccessibilityID.presentationCredentialToggle(option.selection.id))
        if showsCredentialStatus { CredentialStatusSection(credentialID: option.credential.id, compact: true) }
        }
    }
}
