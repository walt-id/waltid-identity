import SwiftUI
import WalletDemoSharingUI
import WalletSDK
import WalletDemoIdentityDocumentSupport

extension ProximityReaderAuthentication {
    var suppliedReaderName: String? {
        guard case .valid(let decision) = outcome else { return nil }
        return decision.displayName
    }
}

extension ProximityReview {
    var readerLabel: String {
        let signed = readerAuthentication.filter { $0.validity != .absent }
        let names = Set(signed.compactMap(\.suppliedReaderName))
        if names.count > 1 || Set(signed.compactMap(\.readerIndex)).count > 1 {
            return String(localized: "Multiple reader identities")
        }
        return names.first ?? String(localized: "Reader identity unavailable")
    }
}

struct ProximityReaderMetadataCard: View {
    let review: ProximityReview
    let credentialDetailsByID: [String: CredentialDetails]
    @State var isExpanded = false

    private var suppliedAuthentications: [ProximityReaderAuthentication] {
        review.readerAuthentication.filter { $0.validity != .absent }
    }

    private var authenticationSummary: String {
        switch review.readerAuthenticationSummary {
        case .absent: String(localized: "Reader not authenticated")
        case .malformed: ProximityReaderAuthenticationValidity.malformed.label
        case .invalid: ProximityReaderAuthenticationValidity.invalid.label
        case .revoked: ProximityReaderTrustState.revoked.label
        case .partial: String(localized: "Authentication missing for part of the request")
        case .validButUntrusted: ProximityReaderTrustState.validButUntrusted.label
        case .trusted:
            suppliedAuthentications.contains { $0.trust != .trusted }
                ? String(localized: "Some signatures are untrusted")
                : ProximityReaderTrustState.trusted.label
        }
    }

    var body: some View {
        ExpandableMetadataCard(
            title: "Verifier",
            titleAccessibilityIdentifier: WalletAccessibilityID.proximityReaderSection,
            toggleAccessibilityIdentifier: WalletAccessibilityID.proximityReaderDetailsToggle,
            hasWarning: review.readerAuthenticationSummary != .trusted || suppliedAuthentications.contains { $0.trust != .trusted },
            isExpanded: $isExpanded
        ) {
            VStack(alignment: .leading, spacing: 2) {
                Text(review.readerLabel)
                    .font(.headline)
                Text(authenticationSummary)
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
        } details: {
            VStack(alignment: .leading, spacing: 8) {
                if suppliedAuthentications.isEmpty {
                    Text("This request was not signed by the reader.")
                }
                ForEach(Array(review.readerAuthentication.enumerated()), id: \.offset) { index, authentication in
                    if index > 0 { Divider() }
                    Text(authentication.suppliedReaderName ?? String(localized: "Reader identity unavailable"))
                        .font(.headline)
                    if let authority = authentication.authorityName {
                        Text("Reader authority: \(authority)")
                    }
                    if let signer = authentication.readerIndex,
                       Set(suppliedAuthentications.compactMap(\.readerIndex)).count > 1 {
                        Text("Signing certificate \(signer + 1) in this request")
                    }
                    MetadataDetailList(
                        items: [
                            MetadataDetailItem(
                                label: String(localized: "Applies to"),
                                value: scopeDescription(authentication)
                            ),
                            MetadataDetailItem(
                                label: String(localized: "Signature"),
                                value: authentication.validity.label
                            ),
                            MetadataDetailItem(
                                label: String(localized: "Certificate path"),
                                value: authentication.certificatePath.label
                            ),
                            MetadataDetailItem(
                                label: String(localized: "Revocation"),
                                value: authentication.revocation.label
                            ),
                            MetadataDetailItem(
                                label: String(localized: "RICAL evidence"),
                                value: authentication.rical.label
                            ),
                            MetadataDetailItem(
                                label: String(localized: "Trust"),
                                value: authentication.trust.label
                            ),
                        ]
                    )
                    if let reason = authentication.reason {
                        Text(reason).font(.caption)
                    }
                }
            }
            .accessibilityIdentifier(WalletAccessibilityID.proximityReaderDetails)
        }
    }

    private func scopeDescription(_ authentication: ProximityReaderAuthentication) -> String {
        switch authentication.scope {
        case .wholeRequest:
            return String(localized: "Whole request")
        case .document(let index):
            let requestIndex = index.value
            if let document = review.documents.first(where: { $0.requestIndex == requestIndex }) {
                let displayName = document.credentialOptions.compactMap { option in
                    credentialDetailsByID[option.credentialID]?.cardSummary.title
                }.first ?? document.documentType
                return String(localized: "Document: \(displayName)")
            }
            return String(localized: "Document request \(requestIndex + 1)")
        }
    }
}

extension ProximityRemediationAction {
    var label: String {
        switch self {
        case .requestBluetoothPermission: String(localized: "Allow Bluetooth")
        case .requestNearbyWifiPermission: String(localized: "Allow nearby Wi-Fi")
        case .requestLocalNetworkPermission: String(localized: "Allow local network")
        case .openApplicationSettings: String(localized: "Open app settings")
        case .enableBluetooth: String(localized: "Enable Bluetooth")
        case .enableWifi: String(localized: "Open Wi-Fi settings")
        case .enableNFC: String(localized: "Enable NFC")
        case .useSupportedDevice: String(localized: "Use a supported device")
        case .retry: String(localized: "Check again")
        }
    }
}

private extension ProximityReaderAuthenticationValidity {
    var label: String {
        switch self {
        case .absent: String(localized: "Absent")
        case .malformed: String(localized: "Malformed")
        case .invalid: String(localized: "Invalid")
        case .valid: String(localized: "Valid")
        }
    }
}

private extension ProximityReaderTrustState {
    var label: String {
        switch self {
        case .notEvaluated: String(localized: "Not evaluated")
        case .validButUntrusted: String(localized: "Valid but untrusted")
        case .revoked: String(localized: "Revoked")
        case .trusted: String(localized: "Trusted")
        }
    }
}

private extension ProximityReaderCertificatePathState {
    var label: String {
        switch self {
        case .notEvaluated: String(localized: "Not evaluated")
        case .unknownAuthority: String(localized: "Unknown authority")
        case .invalid: String(localized: "Invalid")
        case .valid: String(localized: "Valid")
        }
    }
}

private extension ProximityReaderRevocationState {
    var label: String {
        switch self {
        case .notChecked: String(localized: "Not checked")
        case .good: String(localized: "Good")
        case .revoked: String(localized: "Revoked")
        case .indeterminate: String(localized: "Indeterminate")
        }
    }
}

private extension ProximityRICALState {
    var label: String {
        switch self {
        case .notEvaluated: String(localized: "Not evaluated")
        case .unavailable: String(localized: "Unavailable")
        case .invalid: String(localized: "Invalid")
        case .noMatchingAuthority: String(localized: "No matching authority")
        case .matched: String(localized: "Matched authority")
        }
    }
}

extension ProximityDeviceAuthenticationMethod {
    var label: String {
        switch self {
        case .signature: String(localized: "Device signature")
        case .mac: String(localized: "Device MAC")
        }
    }
}
