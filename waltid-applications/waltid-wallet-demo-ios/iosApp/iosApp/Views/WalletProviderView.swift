import SwiftUI
import WalletDemoSharingUI

struct ProviderDraft {
    var choice: DemoProviderChoice = .none
    var token = ""
    var needsReview = false
}

struct WalletProviderRow: View {
    let store: DemoProviderStore
    let draft: ProviderDraft
    let edit: () -> Void

    var body: some View {
        let value = store.provider(for: draft.choice)?.name
            ?? (draft.choice == .none ? String(localized: "No Wallet Provider") : String(localized: "Choose a Wallet Provider"))
        WalletSetupRow(String(localized: "Wallet Provider"), value, onEdit: edit)
            .accessibilityIdentifier("wallet.keySetupEdit.Provider")
        if draft.needsReview {
            Text("Open Wallet Provider to enter your session again or confirm without it.").font(.footnote).foregroundStyle(.red)
        }
    }
}

struct WalletProviderPicker: View {
    let store: DemoProviderStore
    let confirm: (ProviderDraft) throws -> Void
    private let custom: DemoWalletProvider?
    @State private var draft: ProviderDraft

    init(store: DemoProviderStore, initial: ProviderDraft = .init(), confirm: @escaping (ProviderDraft) throws -> Void) {
        self.store = store
        self.confirm = confirm
        _draft = State(initialValue: initial)
        if case .custom(let provider) = initial.choice { custom = provider } else { custom = nil }
    }

    var body: some View {
        let available = draft.choice == .none || store.provider(for: draft.choice) != nil
        ProviderSetupPage(title: "Choose a Wallet Provider", identifier: "wallet.provider.continue",
                          enabled: available && DemoWalletProvider.validSession(draft.token),
                          save: { try confirm(ProviderDraft(choice: draft.choice, token: draft.token)) }) {
            Section {
                Text("Some issuers require a Wallet Provider to attest your wallet or signing key. Choose a service you trust.")
                if store.invalidPreset {
                    Text("The configured provider is incomplete or invalid. You can add a provider below.").foregroundStyle(.red)
                }
            }.listRowBackground(Color.clear)
            Section {
                option(.none, id: "wallet.provider.none")
                if let preset = store.preset { option(.preset(preset.id), id: "wallet.provider.configured") }
                if let custom { option(.custom(custom), id: "wallet.provider.custom") }
            }
            if available && draft.choice != .none { ProviderSessionField(token: $draft.token) }
            if case .custom(let provider) = draft.choice {
                NavigationLink("Edit Wallet Provider") {
                    CustomWalletProviderForm(title: "Edit Wallet Provider", initial: provider, token: draft.token, confirm: confirm)
                }.accessibilityIdentifier("wallet.provider.edit")
            } else {
                NavigationLink("Add a Wallet Provider") {
                    CustomWalletProviderForm(confirm: confirm)
                }.accessibilityIdentifier("wallet.provider.add")
            }
        }
    }

    private func option(_ choice: DemoProviderChoice, id: String) -> some View {
        let selected = draft.choice == choice
        return SetupChoiceButton(selected: selected, action: {
            if !selected { draft = ProviderDraft(choice: choice) }
        }) {
            if let provider = store.provider(for: choice) { ProviderDescription(provider: provider) }
            else { Text("No Wallet Provider").font(.headline) }
        }
        .listRowBackground(selected ? Color.accentColor.opacity(0.08) : Color(uiColor: .secondarySystemGroupedBackground))
        .accessibilityIdentifier(id)
    }
}

struct CustomWalletProviderForm: View {
    let title: LocalizedStringKey
    let confirm: (ProviderDraft) throws -> Void
    @State private var name: String
    @State private var origin: String
    @State private var service: String
    @State private var token = ""

    init(title: LocalizedStringKey = "Add a Wallet Provider", initial: DemoWalletProvider? = nil, token: String = "",
         confirm: @escaping (ProviderDraft) throws -> Void) {
        self.title = title
        self.confirm = confirm
        _token = State(initialValue: token)
        _name = State(initialValue: initial?.name ?? "")
        _origin = State(initialValue: initial?.origin ?? "")
        _service = State(initialValue: initial?.service ?? "")
    }

    var body: some View {
        let provider = DemoWalletProvider(name: name, origin: origin, service: service)
        ProviderSetupPage(title: title, identifier: "wallet.provider.saveCustom",
                          enabled: provider != nil && DemoWalletProvider.validSession(token), save: {
            if let provider { try confirm(ProviderDraft(choice: .custom(provider), token: token)) }
        }) {
            Section {
                field("Provider display name", text: $name, id: "wallet.provider.name", example: "Example Provider")
                field("Provider API origin", text: $origin, id: "wallet.provider.origin", example: "https://provider.example")
                    .keyboardType(.URL).textInputAutocapitalization(.never).autocorrectionDisabled()
                field("Service path", text: $service, id: "wallet.provider.service", example: "organization.tenant.service")
                    .textInputAutocapitalization(.never).autocorrectionDisabled()
                if !name.isEmpty && !origin.isEmpty && !service.isEmpty && provider == nil {
                    Text("Check the display name, HTTPS origin and organization.tenant.service path.").foregroundStyle(.red)
                }
            }
            ProviderSessionField(token: $token)
        }
        .onChange(of: origin) { _ in token = "" }
        .onChange(of: service) { _ in token = "" }
    }

    private func field(_ title: LocalizedStringKey, text: Binding<String>, id: String, example: String) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(title).font(.caption).foregroundStyle(.secondary).accessibilityHidden(true)
            TextField(title, text: text, prompt: Text(verbatim: example)).accessibilityIdentifier(id)
        }
    }
}

private struct ProviderSetupPage<Content: View>: View {
    let title: LocalizedStringKey
    let identifier: String
    let enabled: Bool
    let save: () throws -> Void
    @ViewBuilder let content: () -> Content
    @Environment(\.dismiss) private var dismiss
    @State private var failed = false

    var body: some View {
        List { content() }
            .navigationTitle(title)
            .navigationBarTitleDisplayMode(.inline)
            .safeAreaInset(edge: .bottom, spacing: 0) {
                WalletFooter {
                    if failed { Text("Could not save the Wallet Provider. Check the settings and try again.").foregroundStyle(.red) }
                    WalletActions(
                        primary: WalletAction(String(localized: "Done"), enabled: enabled, identifier: identifier) {
                            do { try save() } catch { failed = true }
                        },
                        secondary: WalletAction(String(localized: "Back"), identifier: "wallet.provider.back") { dismiss() })
                }
            }
    }
}

private struct ProviderDescription: View {
    let provider: DemoWalletProvider

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text(provider.name).font(.headline)
            Text("\(provider.origin) · \(provider.service)").font(.callout).foregroundStyle(.secondary)
                .fixedSize(horizontal: false, vertical: true)
        }
    }
}

private struct ProviderSessionField: View {
    @Binding var token: String
    var help: LocalizedStringKey = "If authentication is required, get a short-lived session token from your provider. You can update it in Settings."

    var body: some View {
        Section {
            SecureField("Session token (optional)", text: $token)
                .textInputAutocapitalization(.never).autocorrectionDisabled()
                .accessibilityIdentifier("wallet.provider.session")
            if !DemoWalletProvider.validSession(token) { Text("Enter a valid bearer session token.").foregroundStyle(.red) }
        } header: {
            Text(help)
                .font(.callout).foregroundStyle(.primary).textCase(nil)
        }
    }
}

struct WalletProviderSettings: View {
    let store: DemoProviderStore
    let onRepair: () -> Void

    var body: some View {
        Form {
            if store.needsRepair {
                Text("The saved provider is unavailable. Confirm a destination before receiving credentials.")
                NavigationLink("Choose a Wallet Provider") {
                    WalletProviderPicker(store: store) { draft in
                        try store.stage(draft.choice, token: draft.token)
                        try store.finishSetup()
                        onRepair()
                    }
                }
            } else if let provider = store.selected {
                WalletProviderSessionSettings(provider: provider) { token in
                    try store.updateSession(provider, token: token)
                }
            } else {
                Text("No Wallet Provider")
            }
        }
        .navigationTitle("Wallet Provider")
        .navigationBarTitleDisplayMode(.inline)
    }
}

struct WalletProviderSessionSettings: View {
    let provider: DemoWalletProvider
    let saveSession: (String) throws -> Void
    @State private var token = ""
    @State private var message: String?

    var body: some View {
        Group {
            ProviderDescription(provider: provider)
            ProviderSessionField(token: $token, help: "Enter a new token to replace the saved session, or remove the session to continue without one.")
            WalletActions(
                primary: WalletAction(String(localized: "Save session"),
                    enabled: !token.isEmpty && DemoWalletProvider.validSession(token),
                    identifier: "wallet.provider.saveSession") { save(token) },
                secondary: WalletAction(String(localized: "Remove session"),
                    identifier: "wallet.provider.removeSession") { save("") })
                .listRowBackground(Color.clear)
            if let message { Text(message) }
        }
        .onChange(of: token) { value in if !value.isEmpty { message = nil } }
    }

    private func save(_ value: String) {
        do {
            try saveSession(value)
            token = ""
            message = String(localized: "Session settings updated.")
        } catch {
            message = String(localized: "Could not save the session. Check the token and try again.")
        }
    }
}
