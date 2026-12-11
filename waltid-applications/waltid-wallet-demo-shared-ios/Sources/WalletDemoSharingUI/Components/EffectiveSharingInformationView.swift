import SwiftUI
import WalletSDK

struct EffectiveSharingInformationView: View {
    let state: ClaimReviewState
    let enabled: Bool
    let readOnly: Bool
    let onToggle: (PresentationDisclosureSelection) -> Void
    let onRetry: () -> Void

    var body: some View {
        let contributions = state.previous?.contributions ?? []
        let intents = contributions.reduce(into: Set<ClaimRetentionIntent>()) { $0.formUnion($1.retentionIntents) }
        WalletSection("Information to share", subtitle: ClaimRetentionIntent.summary(intents, reader: false,
            mixedFormats: contributions.contains { !$0.isMdoc })) {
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
                    let groups = review.groups
                    ForEach(groups) { group in
                        let showsTitle = groups.count > 1
                        ReviewInformationGroup(title: showsTitle ? group.title : nil) {
                            ForEach(Array(group.contributions.enumerated()), id: \.element.id) { index, contribution in
                                if group.contributions.count > 1 { Text("Selected requirement \(index + 1)").font(.subheadline.weight(.semibold)) }
                                contributionBody(contribution, showsRetention: intents.count > 1)
                            }
                        }
                    }
                    if let identity = review.idTokenSubject {
                        SignInIdentifierRow(identity: identity)
                    }
                }
            }
        }.accessibilityElement(children: .contain)
            .accessibilityIdentifier("review-information-to-share")
    }
    private var controlsEnabled: Bool { enabled && state.canConfirm }
    @ViewBuilder private func contributionBody(_ contribution: EffectiveClaimContribution, showsRetention: Bool) -> some View {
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
            let nodes = contribution.nodes
            let namespace = nodes.first
            let collapsesNamespace = contribution.isMdoc && nodes.count == 1 && namespace?.kind == .object
            if contribution.wholeCredential { Text("This credential is shared in full").font(.footnote) }
            ForEach(contribution.detachedChoices) { choice in
                EffectiveClaimChoiceView(choice: choice, enabled: controlsEnabled, readOnly: readOnly,
                    showValue: !choice.included, onToggle: onToggle)
            }
            EffectiveClaimChildren(nodes: collapsesNamespace ? namespace?.children ?? nodes : nodes,
                enabled: controlsEnabled, readOnly: readOnly, onToggle: onToggle,
                showsRetention: showsRetention)
        }
    }
}

private struct SignInIdentifierRow: View {
    let identity: SelfIssuedIDTokenSubject

    var body: some View {
        let subject: String
        let key: MetadataDetailItem
        switch identity {
        case .did(let identifier, let keyID):
            subject = identifier
            key = .init(label: "Signing key ID", value: keyID)
        case .jwkThumbprint(let identifier, let publicKey):
            subject = identifier
            key = .init(label: "Public signing key (JWK)", value: publicKey)
        }
        return MetadataDisclosure(title: String(localized: "Sign-in identifier", bundle: .module),
            initiallyExpanded: false, accessibilityIdentifier: "review-sign-in-identifier",
            supportingText: subject + "\n" + String(localized: "The verifier can use this identifier to recognize you again.", bundle: .module)) {
            MetadataDetailList(items: [key])
        }.padding(16)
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
        if node.choice != nil && (node.kind == .scalar || node.label.isEmpty) { return nil }
        let inclusion = node.choice?.status ?? (technicalContext ? nil : node.reason)
        let intent = showsRetention ? node.retentionIntent : nil
        guard let inclusion else { return intent.map { $0.adding(to: "Shared") } }
        return intent?.adding(to: inclusion) ?? inclusion
    }
    private var selectionControl: AnyView? {
        guard let choice = node.choice, choice.forcedReason == nil, !readOnly else { return nil }
        return AnyView(EffectiveClaimToggle(choice: choice, enabled: enabled, onToggle: onToggle, status: status ?? choice.status, label: EmptyView()))
    }
    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            if node.kind == .scalar {
                if let choice = node.choice {
                    EffectiveClaimChoiceView(choice: choice, enabled: enabled, readOnly: readOnly,
                        retention: showsRetention ? node.retentionIntent : nil, onToggle: onToggle)
                } else if !node.label.isEmpty { Text(node.label).font(.subheadline.weight(.semibold)) }
                if let value = node.value { ClaimValueView(value: value, path: node.id) }
                if let status { Text(status).font(.footnote).foregroundStyle(.secondary) }
            } else if !node.label.isEmpty {
                MetadataDisclosure(title: node.label, initiallyExpanded: node.initiallyExpanded,
                    accessibilityIdentifier: WalletAccessibilityID.claim(node.id.id), supportingText: status,
                    leadingContent: selectionControl) { containerBody }
            } else {
                if let choice = node.choice {
                    EffectiveClaimChoiceView(choice: choice, enabled: enabled, readOnly: readOnly,
                        retention: showsRetention ? node.retentionIntent : nil, onToggle: onToggle)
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

public extension ClaimRetentionIntent {
    func adding(to selection: String) -> String {
        guard selection != "Not shared" else { return selection }
        let suffix = switch self {
        case .keep: String(localized: "intends to keep", bundle: .module)
        case .doNotKeep: String(localized: "does not intend to keep", bundle: .module)
        case .unspecified: String(localized: "retention not specified", bundle: .module)
        }
        return selection + " · " + suffix
    }

    static func summary(_ intents: Set<Self>, reader: Bool, mixedFormats: Bool = false) -> String? {
        guard let intent = intents.first else { return nil }
        let text: String
        if intents.count > 1 {
            text = reader ? String(localized: "The reader’s retention intent varies by field.", bundle: .module)
                : String(localized: "The verifier’s retention intent varies by field.", bundle: .module)
        } else {
            switch intent {
            case .unspecified: text = String(localized: "Retention not specified", bundle: .module)
            case .keep: text = reader ? String(localized: "The reader intends to keep these fields.", bundle: .module)
                : String(localized: "The verifier intends to keep these fields.", bundle: .module)
            case .doNotKeep: text = reader ? String(localized: "The reader does not intend to keep these fields.", bundle: .module)
                : String(localized: "The verifier does not intend to keep these fields.", bundle: .module)
            }
        }
        return mixedFormats ? String(localized: "Mobile document fields: \(text)", bundle: .module) : text
    }
}

private struct EffectiveClaimChoiceView: View {
    let choice: EffectiveClaimChoice
    let enabled: Bool
    let readOnly: Bool
    var showValue = false
    var retention: ClaimRetentionIntent? = nil
    let onToggle: (PresentationDisclosureSelection) -> Void
    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            if choice.forcedReason == nil && !readOnly {
                EffectiveClaimToggle(choice: choice, enabled: enabled, onToggle: onToggle, status: status, label: label)
            } else { label }
            if showValue && !choice.selected { ClaimValueView(value: choice.item.value, path: choice.item.path) }
        }
    }
    private var status: String { retention?.adding(to: choice.status) ?? choice.status }
    private var label: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(choice.item.label).font(.subheadline.weight(.semibold))
            Text(status).font(.footnote).foregroundStyle(.secondary)
        }
    }
}

/// Selection is a sibling of the disclosure button, so expanding never changes the SDK choice.
private struct EffectiveClaimToggle<Label: View>: View {
    let choice: EffectiveClaimChoice
    let enabled: Bool
    let onToggle: (PresentationDisclosureSelection) -> Void
    let status: String
    let label: Label

    var body: some View {
        Toggle(isOn: Binding(get: { choice.selected }, set: { _ in onToggle(choice.selection) })) { label }
            .toggleStyle(ReviewCheckboxToggleStyle()).disabled(!enabled)
            .accessibilityLabel(choice.item.label)
            .accessibilityIdentifier(WalletAccessibilityID.presentationDisclosureToggle(choice.id))
            .accessibilityValue(status)
    }
}
