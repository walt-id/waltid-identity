import SwiftUI
import WalletSDK

struct EffectiveSharingInformationView: View {
    let state: ClaimReviewState
    let enabled: Bool
    let readOnly: Bool
    let hasCredentialChoice: Bool
    let onToggle: (PresentationDisclosureSelection) -> Void
    let onRetry: () -> Void

    var body: some View {
        WalletSection("Information to share") {
            VStack(alignment: .leading, spacing: 14) {
                if case .loading = state {
                    Text(state.previous == nil ? "Updating information…" : "Updating information… Previous review shown below.")
                        .padding(16).accessibilityIdentifier("review-claims-loading")
                }
                if case .failed(let message) = state {
                    VStack(alignment: .leading, spacing: 8) {
                        Text("Couldn't update the information to share.").foregroundStyle(.red)
                        Text(message).font(.footnote)
                        Button("Try again", action: onRetry).disabled(!enabled)
                    }.padding(16).accessibilityIdentifier("review-claims-error")
                }
                if let review = state.previous {
                    let allRetentionUnspecified = review.contributions.reduce(into: Set<ClaimRetentionIntent>()) {
                        $0.formUnion($1.retentionIntents)
                    } == [.unspecified]
                    if let identity = review.idTokenSubject {
                        ReviewInformationGroup(title: String(localized: "Self-Issued ID Token", bundle: .module)) {
                            Text("Sharing also sends this identifier and signing key information. The verifier can use them to recognize you across presentations.", bundle: .module)
                                .font(.footnote)
                            switch identity {
                            case let .did(subject, keyID):
                                MetadataDetailList(items: [
                                    .init(label: String(localized: "Holder DID", bundle: .module), value: subject),
                                    .init(label: String(localized: "Signing key ID", bundle: .module), value: keyID),
                                ])
                            case let .jwkThumbprint(subject, publicJWK):
                                MetadataDetailList(items: [
                                    .init(label: String(localized: "Key thumbprint URI", bundle: .module), value: subject),
                                    .init(label: String(localized: "Public signing key (JWK)", bundle: .module), value: publicJWK),
                                ])
                            }
                        }
                        .fixedSize(horizontal: false, vertical: true)
                    }
                    let groups = review.groups
                    ForEach(groups) { group in
                        let showsTitle = hasCredentialChoice || review.idTokenSubject != nil || groups.count > 1 || group.contributions.count > 1
                        ReviewInformationGroup(title: showsTitle ? group.title : nil) {
                            ForEach(Array(group.contributions.enumerated()), id: \.element.id) { index, contribution in
                                if group.contributions.count > 1 { Text("Selected requirement \(index + 1)").font(.subheadline.weight(.semibold)) }
                                contributionBody(contribution, allRetentionUnspecified: allRetentionUnspecified)
                            }
                        }
                    }
                    if allRetentionUnspecified {
                        MetadataDisclosure(title: String(localized: "Retention details", bundle: .module), initiallyExpanded: false) {
                            Text("Retention not specified", bundle: .module).font(.footnote)
                        }
                        .padding(.horizontal, 16)
                    }
                }
            }
        }.accessibilityElement(children: .contain)
            .accessibilityIdentifier("review-information-to-share")
    }
    private var controlsEnabled: Bool { enabled && state.canConfirm }
    @ViewBuilder private func contributionBody(_ contribution: EffectiveClaimContribution, allRetentionUnspecified: Bool) -> some View {
        if contribution.separatesAlwaysShared {
            let ordinary = contribution.nodes.filter { !$0.technical }
            let always = ordinary.sharingSection(always: true)
            let requested = ordinary.sharingSection(always: false)
            if !always.isEmpty {
                MetadataDisclosure(title: "Always shared", initiallyExpanded: true,
                    accessibilityIdentifier: "review-always-shared", indicatorColor: .secondary) {
                    EffectiveClaimChildren(nodes: always, enabled: controlsEnabled, readOnly: readOnly, onToggle: onToggle)
                }
            }
            if !requested.isEmpty || !contribution.detachedChoices.isEmpty {
                let requestedInformation = VStack(alignment: .leading, spacing: 10) {
                    ForEach(contribution.detachedChoices) { choice in
                        EffectiveClaimChoiceView(choice: choice, enabled: controlsEnabled, readOnly: readOnly,
                            showValue: !choice.included, onToggle: onToggle)
                    }
                    EffectiveClaimChildren(nodes: requested, enabled: controlsEnabled, readOnly: readOnly, onToggle: onToggle)
                }
                if always.isEmpty {
                    requestedInformation
                } else {
                    MetadataDisclosure(title: "Requested information", initiallyExpanded: true,
                        accessibilityIdentifier: "review-requested-information", indicatorColor: .secondary) { requestedInformation }
                }
            }
            EffectiveClaimChildren(nodes: contribution.nodes.filter(\.technical), enabled: controlsEnabled,
                readOnly: readOnly, onToggle: onToggle)
        } else {
            let intents = contribution.retentionIntents
            let nodes = contribution.nodes
            let namespace = nodes.first
            let collapsesNamespace = !intents.isEmpty && nodes.count == 1 && namespace?.kind == .object &&
                namespace?.path.count == 1 && namespace?.value == nil && namespace?.reason == nil &&
                namespace?.choice == nil && namespace?.retentionIntent == nil && namespace?.technical == false &&
                namespace?.hasDisplayLabel == false
            if !allRetentionUnspecified, intents.count == 1, let intent = intents.first {
                Text("Verifier retention: \(intent.label)", bundle: .module)
                    .font(.footnote).foregroundStyle(.secondary)
            }
            if contribution.wholeCredential { Text("This credential is shared in full").font(.footnote) }
            ForEach(contribution.detachedChoices) { choice in
                EffectiveClaimChoiceView(choice: choice, enabled: controlsEnabled, readOnly: readOnly,
                    showValue: !choice.included, onToggle: onToggle)
            }
            EffectiveClaimChildren(nodes: collapsesNamespace ? namespace?.children ?? nodes : nodes,
                enabled: controlsEnabled, readOnly: readOnly, onToggle: onToggle,
                showsRetention: intents.count > 1)
            if collapsesNamespace, case let .key(name)? = namespace?.path.first {
                MetadataDisclosure(title: String(localized: "Technical details", bundle: .module), initiallyExpanded: false) {
                    MetadataDetailList(items: [.init(label: String(localized: "Namespace", bundle: .module), value: name)])
                }
            }
        }
    }
}

private struct EffectiveClaimChildren: View {
    let nodes: [EffectiveClaimNode]
    let enabled: Bool
    let readOnly: Bool
    let onToggle: (PresentationDisclosureSelection) -> Void
    var technicalContext = false
    var showsRetention = false
    @State private var count = 25
    private var ordinary: [EffectiveClaimNode] { technicalContext ? nodes : nodes.filter { !$0.technical } }
    private var technical: [EffectiveClaimNode] { technicalContext ? [] : nodes.filter(\.technical) }
    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            ForEach(Array(ordinary.prefix(count))) { node in
                EffectiveClaimNodeView(node: node, enabled: enabled, readOnly: readOnly, onToggle: onToggle,
                    technicalContext: technicalContext, showsRetention: showsRetention)
            }
            if ordinary.count > count { Button("Show more") { count += 25 } }
            if !technical.isEmpty {
                MetadataDisclosure(title: "Technical details", initiallyExpanded: false) {
                    EffectiveClaimChildren(nodes: technical, enabled: enabled, readOnly: readOnly, onToggle: onToggle,
                        technicalContext: true, showsRetention: showsRetention)
                }
            }
        }
    }
}

private struct EffectiveClaimNodeView: View {
    let node: EffectiveClaimNode
    let enabled: Bool
    let readOnly: Bool
    let onToggle: (PresentationDisclosureSelection) -> Void
    var technicalContext = false
    var showsRetention = false
    @State private var count = 25
    private var status: String? {
        let value = node.choice?.status ?? (technicalContext ? nil : node.reason)
        let choiceShowsStatus = node.choice != nil && (node.kind == .scalar || node.label.isEmpty)
        let inclusion = value == "Included" || choiceShowsStatus ? nil : value
        guard showsRetention else { return inclusion }
        let retention = node.retentionIntent?.label ?? (!node.label.isEmpty && node.retentionIntents.contains(.keep)
            ? String(localized: "Includes fields the verifier intends to keep", bundle: .module) : nil)
        let labels = [inclusion, retention].compactMap { $0 }
        return labels.isEmpty ? nil : labels.joined(separator: "\n")
    }
    private var selectionControl: AnyView? {
        guard let choice = node.choice, choice.forcedReason == nil, !readOnly else { return nil }
        return AnyView(EffectiveClaimToggle(choice: choice, enabled: enabled, onToggle: onToggle, label: EmptyView()))
    }
    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            if node.kind == .scalar {
                if let choice = node.choice {
                    EffectiveClaimChoiceView(choice: choice, enabled: enabled, readOnly: readOnly, onToggle: onToggle)
                } else if !node.label.isEmpty { Text(node.label).font(.subheadline.weight(.semibold)) }
                if let value = node.value { ClaimValueView(value: value, path: node.id) }
                if let status { Text(status).font(.footnote).foregroundStyle(.secondary) }
            } else if !node.label.isEmpty {
                MetadataDisclosure(title: node.label, initiallyExpanded: node.initiallyExpanded,
                    accessibilityIdentifier: WalletAccessibilityID.claim(node.id.id), supportingText: status,
                    leadingContent: selectionControl) { containerBody }
            } else {
                if let choice = node.choice {
                    EffectiveClaimChoiceView(choice: choice, enabled: enabled, readOnly: readOnly, onToggle: onToggle)
                }
                if let status { Text(status).font(.footnote).foregroundStyle(.secondary) }
                containerBody
            }
        }.accessibilityElement(children: .contain)
            .accessibilityIdentifier("review-claim-" + node.id.id)
    }
    @ViewBuilder private var containerBody: some View {
        if node.children.isEmpty { Text(node.kind == .object ? "No fields" : "No items").font(.footnote) }
        if node.kind == .object {
            EffectiveClaimChildren(nodes: node.children, enabled: enabled, readOnly: readOnly, onToggle: onToggle,
                technicalContext: technicalContext, showsRetention: showsRetention)
        } else {
            VStack(alignment: .leading, spacing: 10) {
                ForEach(Array(node.children.prefix(count))) { child in
                    if node.usesCards {
                        EffectiveClaimNodeView(node: child, enabled: enabled, readOnly: readOnly, onToggle: onToggle,
                            technicalContext: technicalContext, showsRetention: showsRetention)
                            .padding(12).frame(maxWidth: .infinity, alignment: .leading)
                            .overlay(RoundedRectangle(cornerRadius: 12).stroke(Color.secondary.opacity(0.25)))
                    } else {
                        EffectiveClaimNodeView(node: child, enabled: enabled, readOnly: readOnly, onToggle: onToggle,
                            technicalContext: technicalContext, showsRetention: showsRetention)
                    }
                }
                if node.children.count > count { Button("Show more") { count += 25 } }
            }
        }
    }
}

private extension ClaimRetentionIntent {
    var label: String {
        switch self {
        case .keep: String(localized: "Intends to keep", bundle: .module)
        case .doNotKeep: String(localized: "Does not intend to keep", bundle: .module)
        case .unspecified: String(localized: "Not specified", bundle: .module)
        }
    }
}

private struct EffectiveClaimChoiceView: View {
    let choice: EffectiveClaimChoice
    let enabled: Bool
    let readOnly: Bool
    var showValue = false
    let onToggle: (PresentationDisclosureSelection) -> Void
    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            if choice.forcedReason == nil && !readOnly {
                EffectiveClaimToggle(choice: choice, enabled: enabled, onToggle: onToggle, label: label)
            } else { label }
            if showValue && !choice.selected { ClaimValueView(value: choice.item.value, path: choice.item.path) }
        }
    }
    private var label: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(choice.item.label).font(.subheadline.weight(.semibold))
            if choice.status != "Included" { Text(choice.status).font(.footnote).foregroundStyle(.secondary) }
        }
    }
}

/// Selection is a sibling of the disclosure button, so expanding never changes the SDK choice.
private struct EffectiveClaimToggle<Label: View>: View {
    let choice: EffectiveClaimChoice
    let enabled: Bool
    let onToggle: (PresentationDisclosureSelection) -> Void
    let label: Label

    var body: some View {
        Toggle(isOn: Binding(get: { choice.selected }, set: { _ in onToggle(choice.selection) })) { label }
            .toggleStyle(ReviewCheckboxToggleStyle()).disabled(!enabled)
            .accessibilityLabel(choice.item.label)
            .accessibilityIdentifier(WalletAccessibilityID.presentationDisclosureToggle(choice.id))
            .accessibilityValue(choice.status)
    }
}
