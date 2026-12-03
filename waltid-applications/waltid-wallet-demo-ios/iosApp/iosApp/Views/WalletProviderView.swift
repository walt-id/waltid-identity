import SwiftUI

struct ProviderDraft {
    var choice: DemoProviderChoice = .none
    var token = ""
    var needsReview = false
}

struct WalletProviderRow: View {
    let store: DemoProviderStore
    @Binding var draft: ProviderDraft

    var body: some View {
        NavigationLink {
            WalletProviderPicker(store: store, initial: draft) { selected in
                try store.edit(selected.choice)
                draft = selected
            }
        } label: {
            VStack(alignment: .leading) {
                Text("Wallet Provider")
                Text(store.provider(for: draft.choice)?.name ?? (draft.choice == .none ? String(localized: "No Wallet Provider") : String(localized: "Choose a Wallet Provider")))
                    .font(.subheadline).foregroundStyle(.secondary)
                if draft.needsReview {
                    Text("Enter your session again or confirm without it.").font(.footnote).foregroundStyle(.red)
                }
            }
        }
        .accessibilityIdentifier("wallet.keySetupEdit.Provider")
    }
}

struct WalletProviderPicker: View {
    let store: DemoProviderStore
    let confirm: (ProviderDraft) throws -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var draft: ProviderDraft
    @State private var editing = false
    @State private var name = ""
    @State private var origin = ""
    @State private var service = ""
    @State private var failed = false

    init(store: DemoProviderStore, initial: ProviderDraft = .init(), editing: Bool = false, confirm: @escaping (ProviderDraft) throws -> Void) {
        self.store = store
        self.confirm = confirm
        _draft = State(initialValue: initial)
        _editing = State(initialValue: editing)
        if case .custom(let provider) = initial.choice {
            _name = State(initialValue: provider.name)
            _origin = State(initialValue: provider.origin)
            _service = State(initialValue: provider.service)
        }
    }

    private var custom: DemoWalletProvider? { DemoWalletProvider(name: name, origin: origin, service: service) }

    private var selection: DemoProviderChoice? {
        if editing { return custom.map(DemoProviderChoice.custom) }
        return draft.choice == .none || store.provider(for: draft.choice) != nil ? draft.choice : nil
    }

    var body: some View {
        Form {
            if editing {
                Section("Provider details") {
                    TextField("Provider display name", text: $name).accessibilityIdentifier("wallet.provider.name")
                    TextField("Provider API origin", text: $origin, prompt: Text("https://provider.example"))
                        .keyboardType(.URL).textInputAutocapitalization(.never).autocorrectionDisabled()
                        .accessibilityIdentifier("wallet.provider.origin")
                    TextField("Service path", text: $service, prompt: Text("organization.tenant.service"))
                        .textInputAutocapitalization(.never).autocorrectionDisabled()
                        .accessibilityIdentifier("wallet.provider.service")
                    if !name.isEmpty && !origin.isEmpty && !service.isEmpty && custom == nil {
                        Text("Check the display name, HTTPS origin and organization.tenant.service path.").foregroundStyle(.red)
                    }
                }
            } else {
                Section {
                    Text("Some issuers require a Wallet Provider to attest your wallet or signing key. Choose a service you trust.")
                    if store.invalidPreset {
                        Text("The configured provider is incomplete or invalid. You can add a provider below.").foregroundStyle(.red)
                    }
                }
                Section {
                    option(.none, id: "wallet.provider.none")
                    if let preset = store.preset { option(.preset(preset.id), id: "wallet.provider.configured") }
                    if let custom { option(.custom(custom), id: "wallet.provider.custom") }
                    Button("Add a Wallet Provider") {
                        if case .custom(let provider) = draft.choice {
                            name = provider.name
                            origin = provider.origin
                            service = provider.service
                        }
                        draft.token = ""
                        editing = true
                    }.accessibilityIdentifier("wallet.provider.add")
                }
            }
            if editing || selection?.id != nil { ProviderSessionField(token: $draft.token) }
            if failed { Text("Could not save the Wallet Provider. Check the settings and try again.").foregroundStyle(.red) }
            Button("Done") {
                do {
                    guard let choice = selection else { return }
                    try confirm(ProviderDraft(choice: choice, token: draft.token))
                    dismiss()
                } catch { failed = true }
            }
            .disabled(selection == nil || !DemoWalletProvider.validSession(draft.token))
            .accessibilityIdentifier(editing ? "wallet.provider.saveCustom" : "wallet.provider.continue")
            if editing { Button("Back") { editing = false; draft.token = "" } }
        }
        .onChange(of: origin) { _ in draft.token = "" }
        .onChange(of: service) { _ in draft.token = "" }
        .navigationTitle(editing ? "Add a Wallet Provider" : "Choose a Wallet Provider")
        .navigationBarTitleDisplayMode(.inline)
    }

    private func option(_ choice: DemoProviderChoice, id: String) -> some View {
        Button {
            if draft.choice != choice { draft = ProviderDraft(choice: choice) }
        } label: {
            HStack {
                if let provider = store.provider(for: choice) { ProviderDescription(provider: provider) }
                else { Text("No Wallet Provider") }
                Spacer()
                if draft.choice == choice { Image(systemName: "checkmark") }
            }
        }
        .accessibilityAddTraits(draft.choice == choice ? .isSelected : [])
        .accessibilityIdentifier(id)
    }
}

private struct ProviderDescription: View {
    let provider: DemoWalletProvider
    var body: some View {
        VStack(alignment: .leading) {
            Text(provider.name)
            Text(provider.origin).font(.footnote).foregroundStyle(.secondary)
            Text(provider.service).font(.footnote).foregroundStyle(.secondary)
        }
    }
}

private struct ProviderSessionField: View {
    @Binding var token: String
    var body: some View {
        Section {
            SecureField("Session token (optional)", text: $token)
                .textInputAutocapitalization(.never).autocorrectionDisabled()
                .accessibilityIdentifier("wallet.provider.session")
            if !DemoWalletProvider.validSession(token) { Text("Enter a valid bearer session token.").foregroundStyle(.red) }
        } footer: {
            Text("If authentication is required, get a short-lived session token from your provider. You can update it in Settings.")
        }
    }
}

struct WalletProviderSettings: View {
    let store: DemoProviderStore
    let onRepair: () -> Void
    @State private var token = ""
    @State private var message: String?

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
                ProviderDescription(provider: provider)
                ProviderSessionField(token: $token)
                Button("Save session") { save(provider, token) }
                    .disabled(token.isEmpty || !DemoWalletProvider.validSession(token))
                    .accessibilityIdentifier("wallet.provider.saveSession")
                Button("Remove session", role: .destructive) { save(provider, "") }
                    .accessibilityIdentifier("wallet.provider.removeSession")
                if let message { Text(message) }
            } else {
                Text("No Wallet Provider")
            }
        }
        .navigationTitle("Wallet Provider")
    }

    private func save(_ provider: DemoWalletProvider, _ value: String) {
        do {
            try store.updateSession(provider, token: value)
            token = ""
            message = String(localized: "Session settings updated.")
        } catch {
            message = String(localized: "Could not save the session. Check the token and try again.")
        }
    }
}
