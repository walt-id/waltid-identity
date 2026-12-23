import SwiftUI
import WalletDemoSharingUI
import WalletSDK

struct OfferReviewView: View {
    let preview: IssuanceOfferPreview
    let isReviewEnabled: Bool
    let selectionLocked: Bool
    let copies: [String: Int]
    let onCopiesChange: (String, Int) -> Void
    let txCode: String
    let onTxCodeChange: (String) -> Void
    let transactionCodeFocus: FocusState<Bool>.Binding
    let signingTargets: [IssuanceCredentialTarget]

    private var awaitingSigning: Bool { !signingTargets.isEmpty }

    var body: some View {
        let signingRecords = Dictionary(grouping: signingTargets, by: \.configurationID)
        let credentials = preview.credentials.filter { !awaitingSigning || signingRecords[$0.configurationID] != nil }
        VStack(alignment: .leading, spacing: 14) {
            IssuanceIssuerSection(issuer: preview.issuer)

            if !credentials.isEmpty {
                WalletSection(awaitingSigning ? "Credentials to sign" : "Offered credentials",
                    titleIdentifier: WalletAccessibilityID.offerCredentialsSection) {
                    VStack(spacing: 0) {
                        ForEach(credentials, id: \.configurationID) { credential in
                            OfferedCredentialRow(credential: credential,
                                issuerName: preview.issuer.display.name ?? preview.issuer.identifier,
                                issuerIdentifier: preview.issuer.identifier,
                                copies: Binding(get: { copies[credential.configurationID] ?? 1 },
                                                set: { onCopiesChange(credential.configurationID, $0) }),
                                limit: preview.batchSize ?? 1, enabled: isReviewEnabled && !selectionLocked,
                                allowsSelection: !awaitingSigning && preview.credentials.count > 1,
                                largeArt: preview.credentials.count == 1,
                                signingRecordCount: signingRecords[credential.configurationID]?.count)
                            if credential.configurationID != credentials.last?.configurationID { Divider() }
                        }
                    }
                }
                if !awaitingSigning && preview.credentials.count > 1 {
                    Text(selectionSummary).font(.footnote).foregroundStyle(.secondary).padding(.horizontal, 16)
                }
            }

            if preview.grant == .authorizationCode && !awaitingSigning {
                ReviewMetadataSection(
                    title: "Issuer sign-in",
                    titleAccessibilityIdentifier: WalletAccessibilityID.offerAuthorizationSection
                ) {
                    Text("Continuing opens your browser to sign in with the issuer before the credential is issued.")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
            }

            if !awaitingSigning, let requirement = preview.transactionCode {
                ReviewMetadataSection(
                    title: "Transaction code",
                    titleAccessibilityIdentifier: WalletAccessibilityID.offerTransactionCodeSection
                ) {
                    Text(requirement.descriptionText ?? "Enter the transaction code provided by the issuer.")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                    SecureField(
                        "Code",
                        text: Binding(get: { txCode }, set: onTxCodeChange)
                    )
                    .textContentType(.oneTimeCode)
                    .keyboardType(requirement.inputMode?.lowercased() == "numeric" ? .numberPad : .asciiCapable)
                    .textInputAutocapitalization(.never)
                    .disableAutocorrection(true)
                    .padding(8)
                    .frame(minHeight: 52)
                    .background(
                        isReviewEnabled ? Color(.systemBackground) : Color(.secondarySystemFill),
                        in: RoundedRectangle(cornerRadius: 8)
                    )
                    .overlay(RoundedRectangle(cornerRadius: 8).stroke(Color(.separator), lineWidth: 1))
                    .disabled(!isReviewEnabled)
                    .focused(transactionCodeFocus)
                    .accessibilityIdentifier(WalletAccessibilityID.txCodeInput)

                    if let length = requirement.length {
                        Text("\(length) characters")
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                    }
                }
                .id(WalletAccessibilityID.offerTransactionCodeSection)
            }
        }
    }

    private var selectionSummary: String {
        let selected = preview.credentials.map { copies[$0.configurationID] ?? 1 }.filter { $0 > 0 }
        return selected.isEmpty ? String(localized: "Select at least one credential to continue.")
            : String(format: String(localized: "%d of %d credential types selected"), selected.count, preview.credentials.count)
    }
}

struct OfferReviewActions: View {
    let requiresIssuerAuthentication: Bool
    let isAcceptEnabled: Bool
    let isReviewEnabled: Bool
    let onAccept: () -> Void
    let onDecline: () -> Void

    let awaitingSigning: Bool

    var body: some View {
        WalletActions(
            primary: WalletAction(awaitingSigning ? "Approve signing" : (requiresIssuerAuthentication ? "Continue to sign in" : "Accept"),
                enabled: isAcceptEnabled, identifier: WalletAccessibilityID.offerAcceptButton, perform: onAccept),
            secondary: WalletAction("Decline", enabled: isReviewEnabled,
                identifier: WalletAccessibilityID.offerDeclineButton, perform: onDecline)
        )
    }
}
