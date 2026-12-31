import AVFoundation
import CodeScanner
import SwiftUI
import VerifierSDK

@main
struct VerifierApp: App {
    var body: some Scene {
        WindowGroup {
            #if DEBUG && VERIFIER_DEVICE_TEST
            if let run = ProcessInfo.processInfo.environment["WAL_READER_RUN"] {
                PhysicalFixture(run: run)
            } else {
                ReaderView()
            }
            #else
            ReaderView()
            #endif
        }
    }
}

private struct ReaderView: View {
    @StateObject private var model = VerifierModel()
    @Environment(\.scenePhase) private var scenePhase

    var body: some View {
        NavigationStack {
            Group {
                if model.busy || model.state != nil {
                    Exchange(model: model, qr: model.qrPrompt)
                        .toolbar {
                            ToolbarItem(placement: .navigationBarLeading) {
                                Button { model.clear() } label: { Label("Back", systemImage: "chevron.backward") }
                            }
                        }
                } else {
                    Home(model: model)
                }
            }
            .navigationTitle("walt.id Verifier")
            .navigationBarTitleDisplayMode(.inline)
            .textInputAutocapitalization(.never)
            .autocorrectionDisabled()
        }
        .tint(brandBlue)
        .privacySensitive()
        .accessibilityHidden(scenePhase != .active)
        .overlay {
            // Hide disclosures in task snapshots without dismissing system sheets.
            if scenePhase != .active {
                Color(uiColor: .systemBackground).ignoresSafeArea()
            }
        }
        #if DEBUG && VERIFIER_DEVICE_TEST
        .onAppear {
            if ProcessInfo.processInfo.environment["WAL_READER_PREFLIGHT"] == "1" {
                model.requestBluetooth()
            }
        }
        #endif
        .onChange(of: scenePhase) { if $0 == .background { model.clear() } }
        .onDisappear { model.clear() }
    }
}

private struct Home: View {
    @ObservedObject var model: VerifierModel
    @Environment(\.dynamicTypeSize) private var typeSize
    @Environment(\.verticalSizeClass) private var height

    private var inlineActions: Bool { typeSize.isAccessibilitySize || height == .compact }

    var body: some View {
        ScrollView {
            VStack(spacing: 16) {
                ForEach(Preset.allCases, id: \.self) { preset in
                    let selected = model.preset == preset
                    PresetCard(preset: preset, selected: selected,
                               custom: selected ? model.customSummary : nil) {
                        model.select(preset)
                    }
                }
                if model.customSummary != nil {
                    Text("Choosing a preset replaces your custom fields.").font(.footnote)
                }
                if let error = model.requestIssue ?? model.error {
                    Text(error).foregroundStyle(.red).frame(maxWidth: .infinity, alignment: .leading)
                }
                if inlineActions { actions }
            }
            .frame(maxWidth: 360)
            .padding(.horizontal, 16)
            .padding(.top, 8)
            .padding(.bottom)
            .frame(maxWidth: .infinity)
        }
        .safeAreaInset(edge: .bottom, spacing: 0) {
            if !inlineActions {
                actions.frame(maxWidth: 360).padding(16).frame(maxWidth: .infinity)
                    .background(.regularMaterial)
            }
        }
        .background(Color(uiColor: .systemGroupedBackground))
        .toolbar {
            ToolbarItem(placement: .navigationBarTrailing) {
                NavigationLink {
                    SettingsView(model: model)
                } label: {
                    Image(systemName: "gearshape").font(.system(size: 18, weight: .medium))
                        .frame(width: 22, height: 22)
                }
                .accessibilityLabel("Settings")
                .accessibilityIdentifier("verifier.settings")
            }
        }
    }

    private var actions: some View {
        VStack(spacing: 12) {
            Button { model.start(.qr) } label: {
                Label("Scan wallet QR", systemImage: "qrcode.viewfinder")
                    .padding(.horizontal, 16).padding(.vertical, 12)
                    .frame(maxWidth: .infinity, minHeight: 52)
                    .foregroundStyle(.white).background(brandBlue, in: Capsule())
            }
            Button { model.start(.nfc) } label: {
                Label("Tap wallet with NFC", systemImage: "wave.3.right")
                    .padding(.horizontal, 16).padding(.vertical, 12)
                    .frame(maxWidth: .infinity, minHeight: 52)
                    .overlay(Capsule().strokeBorder(Color.accentColor, lineWidth: 1.5))
                    .contentShape(Capsule())
            }
        }
        .font(.body.weight(.semibold))
        .disabled(model.requestIssue != nil)
        .opacity(model.requestIssue == nil ? 1 : 0.45)
    }
}

// Match WalletDemoBranding without importing the wallet or its storage dependencies.
private let brandBlue = Color(red: 5 / 255, green: 115 / 255, blue: 240 / 255)

private struct PresetCard: View {
    let preset: Preset
    let selected: Bool
    let custom: String?
    let select: () -> Void
    @Environment(\.dynamicTypeSize) private var typeSize

    private var icon: String {
        switch preset {
        case .age: return "checkmark.shield.fill"
        case .licence: return "car.fill"
        case .euPid: return "person.text.rectangle"
        }
    }

    var body: some View {
        let shape = RoundedRectangle(cornerRadius: 14, style: .continuous)
        Button(action: select) {
            HStack(spacing: 14) {
                if !typeSize.isAccessibilitySize {
                    Image(systemName: icon).font(.title2)
                        .foregroundStyle(Color(red: 0, green: 46 / 255, blue: 105 / 255))
                        .frame(width: 48, height: 48)
                        .background(Color(red: 216 / 255, green: 226 / 255, blue: 1),
                                    in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                }
                VStack(alignment: .leading, spacing: 5) {
                    Text(preset.rawValue).font(.headline)
                    Text(custom ?? preset.summary).font(.subheadline).foregroundStyle(.secondary)
                }
                .multilineTextAlignment(.leading)
                .fixedSize(horizontal: false, vertical: true)
                .frame(maxWidth: .infinity, alignment: .leading)
                Image(systemName: selected ? "checkmark.circle.fill" : "circle")
                    .font(.title2).foregroundStyle(selected ? brandBlue : Color.secondary)
            }
            .padding(16)
            .frame(minHeight: 96)
            .background(Color(uiColor: .secondarySystemGroupedBackground), in: shape)
            .overlay(shape.strokeBorder(selected ? brandBlue : .clear, lineWidth: 2))
            .contentShape(shape)
        }
        .buttonStyle(.plain)
        .accessibilityLabel(preset.rawValue)
        .accessibilityValue(custom ?? preset.summary)
        .accessibilityAddTraits(selected ? .isSelected : [])
        .accessibilityRemoveTraits(selected ? [] : .isSelected)
        .accessibilityHint(custom == nil ? "Select this request" : "Restore the original fields for this request")
    }
}

private struct SettingsView: View {
    @ObservedObject var model: VerifierModel
    @State private var publicKey = ""

    var body: some View {
        Form {
            Section {
                Toggle("Use bundled test issuers", isOn: $model.useBundled)
                    .accessibilityIdentifier("verifier.bundledTrust")
                TextField("Custom issuer roots (PEM)", text: $model.roots, axis: .vertical).lineLimit(1...5)
            } header: {
                Text("Issuer trust")
            } footer: {
                Text("Use bundled issuers only with synthetic documents. Custom roots add to the selected trust anchors. With no roots, issuers remain untrusted.")
            }
            Section {
                ForEach(VerificationPolicy.allCases, id: \.self) { policy in
                    Toggle(policy.title, isOn: Binding(
                        get: { model.policies.contains(policy) },
                        set: { if $0 { model.policies.insert(policy) } else { model.policies.remove(policy) } }
                    ))
                    .accessibilityIdentifier("verifier.policy.\(policy.rawValue)")
                }
            } header: {
                Text("Verification policies")
            } footer: {
                Text("Turn a policy off for interoperability testing only. Signature, data integrity and device checks always run. Credential status checks whether the issuer has revoked the document and needs a network connection.")
            }
            Section("Reader authentication") {
                Toggle("Sign the request", isOn: $model.signed)
                if model.signed {
                    Text("Have your test reader CA certify this app’s public key. Paste the reader chain, leaf first.")
                    Text(publicKey).font(.caption.monospaced()).textSelection(.enabled)
                        .onAppear { publicKey = (try? DemoReaderKey.publicPEM()) ?? "Signing key unavailable" }
                    TextField("Reader chain (PEM)", text: $model.chain, axis: .vertical).lineLimit(1...5)
                }
            }
            Section {
                Toggle("Central", isOn: $model.central)
                Toggle("Peripheral", isOn: $model.peripheral)
                Toggle("Prefer L2CAP", isOn: $model.preferL2cap)
                    .accessibilityIdentifier("verifier.preferL2cap")
            } header: {
                Text("Bluetooth reader roles")
            } footer: {
                Text("Turn off Prefer L2CAP to use GATT for the next exchange. Both QR and NFC use Bluetooth to receive the document.")
            }
            Section {
                NavigationLink("Advanced request") { RequestEditor(model: model) }
            } footer: {
                Text("Edit documents, required fields and retention intent. Selecting a preset replaces your edits.")
            }
        }
        .navigationTitle("Settings")
        .textInputAutocapitalization(.never)
        .autocorrectionDisabled()
    }
}

private struct RequestEditor: View {
    @ObservedObject var model: VerifierModel

    var body: some View {
        Form {
            ForEach($model.requests) { $request in
                Section("Requested document") {
                    TextField("Document type", text: $request.type)
                    if model.requests.count > 1 {
                        Button("Remove document", role: .destructive) {
                            let id = request.id
                            model.requests.removeAll { $0.id == id }
                        }
                    }
                }
                ForEach($request.fields) { $field in
                    Section("Requested field") {
                        TextField("Namespace", text: $field.namespace)
                        TextField("Element name", text: $field.name)
                        Toggle("Required", isOn: $field.required)
                        Toggle("Declare intent to retain", isOn: $field.retain)
                        Button("Remove field", role: .destructive) {
                            let id = field.id
                            request.fields.removeAll { $0.id == id }
                        }
                    }
                }
                Button("Add field") { request.fields.append(Field(name: "")) }
            }
            Button("Add document") {
                model.requests.append(Request(type: "", fields: [Field(namespace: "", name: "")]))
            }
        }
        .navigationTitle("Advanced request")
        .textInputAutocapitalization(.never)
        .autocorrectionDisabled()
    }
}

struct Exchange: View {
    @ObservedObject var model: VerifierModel
    let qr: QRPrompt?
    @State private var showTiming = false
    @Environment(\.openURL) private var openURL

    var body: some View {
        if let qr {
            WalletQRInput(prompt: qr, cancel: model.clear).id(qr.id)
        } else {
            status
        }
    }

    private var status: some View {
        List {
            Section {
                Text(title).font(.title2.bold()).accessibilityAddTraits(.isHeader)
                if let message = model.state?.message { Text(message) }
                if let step = model.timing.current {
                    TimelineView(.periodic(from: .now, by: 1)) { _ in
                        HStack {
                            ProgressView()
                            Text(step.since.duration(to: .now).formatted(.units(allowed: [.minutes, .seconds])))
                                .monospacedDigit().foregroundStyle(.secondary)
                        }
                        .accessibilityElement(children: .combine)
                    }
                }
                if model.state?.phase == .prerequisitesRequired {
                    Button("Open system settings") { if let url = URL(string: UIApplication.openSettingsURLString) { openURL(url) } }
                    Button("Check again") { model.retry() }
                }
            }
            if !model.timing.steps.isEmpty {
                Section {
                    DisclosureGroup("Exchange timing", isExpanded: $showTiming) {
                        ForEach(Array(model.timing.steps.enumerated()), id: \.offset) { _, step in
                            LabeledContent(step.label) {
                                Text(step.duration.formatted(.units(allowed: [.seconds], fractionalPart: .show(length: 2))))
                                    .monospacedDigit()
                            }
                        }
                    }
                }
            }
            if let result = model.state?.result {
                if model.useBundled {
                    Label("Test issuers enabled. Use synthetic documents only.", systemImage: "info.circle")
                }
                ResultDetails(result: result)
            }
            if model.state?.phase == .failed && !model.busy {
                Button("Try again") { model.start(model.engagement) }
            }
            Button(model.busy ? "Cancel" : "Clear and start again") { model.clear() }
        }
    }

    private var title: String {
        switch model.state?.phase {
        case nil, .checkingPrerequisites: return "Checking this device"
        case .prerequisitesRequired: return "Check permissions and radios"
        case .awaitingEngagement: return "Hold the devices together"
        case .connecting: return "Connecting over Bluetooth"
        case .sendingRequest: return "Sending the request"
        case .awaitingResponse: return "Waiting for the wallet to send"
        case .receivingResponse: return "Receiving data over Bluetooth"
        case .decodingResponse: return "Opening the encrypted response"
        case .verifying: return "Checking signatures and issuer trust"
        case .checkingStatus: return "Checking credential status"
        case .closing: return "Closing the connection"
        case .completed:
            switch model.state?.result?.verdict {
            case .verified: return "Presentation verified"
            case .untrusted: return "Issuer not trusted"
            case .incomplete: return "Required fields missing"
            case .declined: return "Sharing declined"
            case .indeterminate: return "Couldn’t complete the checks"
            default: return "Verification failed"
            }
        case .failed: return "Exchange failed"
        case .cancelled: return "Cancelled"
        }
    }
}

// A List can cache the one-shot scanner's controller after its row disappears.
// Keep it in a non-lazy view owned by just this engagement prompt.
private struct WalletQRInput: View {
    private enum Mode {
        case camera(UUID)
        case manual
        case submitting(String)
    }

    let prompt: QRPrompt
    let cancel: () -> Void
    @Environment(\.openURL) private var openURL
    @Environment(\.scenePhase) private var scenePhase
    @State private var mode = Mode.camera(UUID())
    @State private var input = ""

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                Text("Scan the wallet QR").font(.title2.bold()).accessibilityAddTraits(.isHeader)
                switch mode {
                case .camera(let id):
                    if scenePhase == .active {
                        CodeScannerView(codeTypes: [.qr], scanMode: .once, showViewfinder: true, requiresPhotoOutput: false) { result in
                            guard case .camera(let current) = mode, current == id else { return }
                            switch result {
                            case .success(let code): mode = .submitting(code.string)
                            case .failure: mode = .manual
                            }
                        }
                        .frame(height: 320).clipped()
                        .onDisappear {
                            // Ignore queued callbacks from a camera removed while inactive.
                            if case .camera(let current) = mode, current == id { mode = .camera(UUID()) }
                        }
                    }
                    Button("Enter manually") { mode = .manual }
                case .manual:
                    TextField("Wallet QR payload", text: $input).textFieldStyle(.roundedBorder)
                    Button("Connect") { mode = .submitting(input) }.disabled(input.isEmpty)
                    if AVCaptureDevice.authorizationStatus(for: .video) == .denied {
                        Button("Open camera settings") { if let url = URL(string: UIApplication.openSettingsURLString) { openURL(url) } }
                    }
                    Button("Use camera") { mode = .camera(UUID()) }
                case .submitting(let value):
                    ProgressView().task {
                        guard !Task.isCancelled else { return }
                        let accepted = await prompt.submit(value)
                        if !accepted && !Task.isCancelled { mode = .manual }
                    }
                }
                Button("Cancel", action: cancel)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding()
        }
    }
}

private extension VerificationPolicy {
    var title: String {
        switch self {
        case .certificateProfile: "Certificate profile"
        case .documentValidity: "Document validity"
        case .issuerJurisdiction: "Issuer country match"
        case .credentialStatus: "Credential status"
        }
    }
}

private extension PolicyOutcome {
    var title: String {
        switch self {
        case .passed: "Passed"
        case .failed: "Failed"
        case .skipped: "Skipped"
        case .notApplicable: "Not applicable"
        case .unavailable: "Couldn’t check"
        }
    }
}

private struct ResultDetails: View {
    let result: VerificationResult

    var body: some View {
        if let check = result.failedCheck {
            Text("Failed check · " + check.replacingOccurrences(of: "_", with: " ")).foregroundStyle(.red)
        }
        ForEach(result.policies.indices, id: \.self) { index in
            let item = result.policies[index]
            VStack(alignment: .leading) {
                Text("\(item.policy.title) · \(item.outcome.title)")
                    .foregroundStyle(item.outcome == .failed || item.outcome == .unavailable ? Color.red : Color.primary)
                if let detail = item.detail { Text(detail).font(.caption) }
                if Set(result.policies.map(\.docType)).count > 1 { Text(item.docType).font(.caption) }
            }
        }
        Text((result.revocationChecked ? "" : "Revocation was not checked. ") + "Read the disclosed values before acting.")
        if result.documents.contains(where: { doc in
            doc.elements.contains { $0.ageOver == false }
        }) {
            Text("Age check failed.").foregroundStyle(.red)
        }
        ForEach(result.documents.indices, id: \.self) { index in
            let doc = result.documents[index]
            Section(doc.docType) {
                Text(doc.trusted ? "Trusted issuer" : "Issuer trust not established")
                if !doc.authentication.isEmpty { Text("Device authentication · \(doc.authentication)") }
                ForEach(doc.elements.indices, id: \.self) { position in
                    let field = doc.elements[position]
                    if let signedName = field.signedName, signedName != field.name { Text("Signed field · \(signedName)") }
                    VStack(alignment: .leading, spacing: 6) {
                        Text(field.name).font(.headline)
                        Text("\(field.namespace) · \(field.source)").font(.caption)
                        if field.name == "portrait", let bytes = field.binaryValue, let image = UIImage(data: bytes) {
                            Image(uiImage: image).resizable().scaledToFit().frame(maxHeight: 160)
                                .accessibilityLabel("Disclosed portrait")
                        }
                        Text(field.displayText ?? field.binaryValue.map { "\($0.count) bytes" }
                            ?? (field.valueCbor == nil ? "Not disclosed" : "Structured value"))
                    }
                }
            }
        }
    }
}
