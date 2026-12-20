import SwiftUI
import WalletDemoSharingUI
import WalletSDK
import WalletDemoIdentityDocumentSupport

struct ProximityInformationGroup: View {
    let document: ProximityDocumentReview
    let credential: ProximityCredentialOption
    let selection: ProximityDocumentSelection
    let details: CredentialDetails?
    let onToggleElement: (Int, ProximityElementReference) -> Void
    let showsRetention: Bool
    let showsCredentialTitle: Bool
    var enabled: Bool = true

    var body: some View {
        ReviewInformationGroup(title: showsCredentialTitle ? details?.cardSummary.title ?? credential.label ?? String(localized: "Wallet credential") : nil) {
            if !document.requiredElements.allSatisfy({ required in
                credential.requestedElements.contains { $0.namespace == required.namespace && $0.elementIdentifier == required.elementIdentifier }
            }) {
                Text("This credential cannot provide all the required data. Choose another credential or decline sharing.")
                    .font(.footnote).foregroundStyle(.red)
            }
            let namespaces = credential.requestedElements.reduce(into: [String]()) { if !$0.contains($1.namespace) { $0.append($1.namespace) } }
            ForEach(namespaces, id: \.self) { namespace in
                if namespaces.count > 1 { Text(namespace).font(.subheadline.weight(.semibold)).accessibilityAddTraits(.isHeader) }
                ForEach(Array(credential.requestedElements.filter { $0.namespace == namespace }.enumerated()), id: \.offset) { index, element in
                    if index > 0 { Divider() }
                    if let reference = try? ProximityElementReference(namespace: element.namespace, elementIdentifier: element.elementIdentifier) {
                        let included = selection.disclosedElements.contains(reference)
                        let required = document.requiredElements.contains(reference)
                        if required { fieldContent(element, included: included, required: true) }
                        else {
                            Toggle(isOn: Binding(get: { included }, set: { _ in onToggleElement(document.requestIndex, reference) })) {
                                fieldContent(element, included: included, required: false)
                            }.toggleStyle(ReviewCheckboxToggleStyle()).disabled(!enabled)
                                .accessibilityIdentifier(WalletAccessibilityID.proximityElement(
                                    requestIndex: document.requestIndex, namespace: element.namespace, elementIdentifier: element.elementIdentifier))
                        }
                    } else { Text("This requested field cannot be shared.").foregroundStyle(.red) }
                }
            }
            MetadataDisclosure(title: "Technical details", initiallyExpanded: false) {
                MetadataDetailList(items: [
                    MetadataDetailItem(label: "Document type", value: document.documentType),
                    MetadataDetailItem(label: "Device authentication", value: credential.deviceAuthentication.label),
                ] + credential.requestedElements.map {
                    MetadataDetailItem(label: "Requested element", value: "\($0.namespace) / \($0.elementIdentifier)")
                })
            }
        }
    }

    private func fieldContent(_ element: ProximityRequestedElement, included: Bool, required: Bool) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            let claims = details?.mdocClaims(namespace: element.namespace, elementIdentifier: element.elementIdentifier) ?? []
            if claims.isEmpty {
                Text(CredentialDisplayVocabulary.humanizedLabel(element.elementIdentifier)).font(.caption.weight(.semibold))
                Text("Value preview unavailable").font(.footnote).foregroundStyle(.red)
            } else { ForEach(claims) { ClaimValueRow(item: $0) } }
            let status = !included ? "Not shared" : required ? "Required" : "Shared"
            Text(showsRetention ? ClaimRetentionIntent(element.intentToRetain).adding(to: status) : status)
                .font(.footnote).foregroundStyle(.secondary)
        }
    }
}
