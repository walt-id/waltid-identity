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
                    Exchange(model: model)
                } else {
                    Builder(model: model)
                }
            }
            .navigationTitle("walt.id Verifier")
            .textInputAutocapitalization(.never)
            .autocorrectionDisabled()
        }
        .tint(Color(red: 0.02, green: 0.42, blue: 0.85))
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

private struct Builder: View {
    @ObservedObject var model: VerifierModel
    @State private var publicKey = ""

    var body: some View {
        Form {
            Section("Verify in person") {
                Text("Choose what the wallet should share. This demo checks the response offline and keeps it in memory.")
                Button("Age 18+") { model.requests = [Request()] }
                Button("Driving licence") { model.requests = [.licence] }
                Button("EU PID") { model.requests = [.euPid] }
            }
            Section("This request") {
                ForEach(model.requests) { request in
                    Text(request.type).font(.headline)
                    Text(request.fields.map(\.name).joined(separator: ", "))
                }
                Text(model.roots.isEmpty ? "No trusted issuers. Add a test root below for a trusted result."
                                        : "Using the configured issuer roots.")
                Text(model.signed ? "Signed reader request" : "Anonymous reader request")
            }
            if let error = model.error { Text(error).foregroundStyle(.red) }
            Section {
                Button("Scan wallet QR") { model.start(.qr) }
                Button("Tap wallet with NFC") { model.start(.nfc) }
            }.disabled(model.requests.contains { $0.fields.isEmpty } || !(model.central || model.peripheral))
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
            Section("Demo trust and reader identity") {
                Text("Paste trusted test IACA roots. With no roots, a presentation cannot be verified. Revocation is unchecked.")
                if let root = demoIssuerRoot() {
                    if model.roots.trimmingCharacters(in: .whitespacesAndNewlines) == root.trimmingCharacters(in: .whitespacesAndNewlines) {
                        Text("Using the public walt.id OSS test issuer. Only use synthetic documents.")
                        Button("Clear test root") { model.roots = "" }
                    } else {
                        Button("Use walt.id OSS test issuer only") { model.roots = root }
                    }
                }
                TextField("Issuer roots (PEM)", text: $model.roots, axis: .vertical).lineLimit(1...5)
                Toggle("Sign the request", isOn: $model.signed)
                if model.signed {
                    Text("Have your test reader CA certify this app’s public key. Paste the reader chain, leaf first.")
                    Text(publicKey).font(.caption.monospaced()).textSelection(.enabled)
                        .onAppear { publicKey = (try? DemoReaderKey.publicPEM()) ?? "Signing key unavailable" }
                    TextField("Reader chain (PEM)", text: $model.chain, axis: .vertical).lineLimit(1...5)
                }
            }
            Section("Bluetooth reader roles") {
                Toggle("Central", isOn: $model.central)
                Toggle("Peripheral", isOn: $model.peripheral)
            }
        }
    }
}

private struct Exchange: View {
    @ObservedObject var model: VerifierModel
    @State private var manual = false
    @State private var input = ""
    @State private var pending = false

    var body: some View {
        List {
            Section {
                Text(title).font(.title2.bold()).accessibilityAddTraits(.isHeader)
                if let message = model.state?.message { Text(message) }
                if model.state?.phase == .prerequisitesRequired {
                    Button("Check again") { model.retry() }
                }
                if model.state?.phase == .awaitingEngagement && model.engagement == .qr {
                    let scan = model.scan
                    if manual {
                        TextField("Wallet QR payload", text: $input)
                        Button("Connect") { submit(input, using: scan) }.disabled(pending || input.isEmpty)
                    } else {
                        CodeScannerView(codeTypes: [.qr], scanMode: .once, showViewfinder: true, requiresPhotoOutput: false) { result in
                            switch result {
                            case .success(let code): submit(code.string, using: scan)
                            case .failure: manual = true
                            }
                        }.frame(height: 320).clipped()
                    }
                    Button(manual ? "Use camera" : "Enter manually") { manual.toggle() }
                }
            }
            if let result = model.state?.result { ResultDetails(result: result) }
            Button(model.busy ? "Cancel" : "Clear and start again") { model.clear() }
        }
    }

    private func submit(_ value: String, using scan: @escaping (String) async -> Bool) {
        guard !pending else { return }
        pending = true
        Task {
            if !(await scan(value)) { pending = false; manual = true }
        }
    }

    private var title: String {
        switch model.state?.phase {
        case nil, .checkingPrerequisites: return "Checking this device"
        case .prerequisitesRequired: return "Check permissions and radios"
        case .awaitingEngagement: return model.engagement == .qr ? "Scan the wallet QR" : "Hold the devices together"
        case .connecting: return "Connecting over Bluetooth"
        case .sendingRequest: return "Sending the request"
        case .awaitingResponse: return "Waiting for the holder"
        case .verifying: return "Checking the documents"
        case .closing: return "Closing the connection"
        case .completed:
            switch model.state?.result?.verdict {
            case .verified: return "Presentation verified"
            case .untrusted: return "Issuer not trusted"
            case .incomplete: return "Required fields missing"
            case .declined: return "Sharing declined"
            default: return "Verification failed"
            }
        case .failed: return "Exchange failed"
        case .cancelled: return "Cancelled"
        }
    }
}

private struct ResultDetails: View {
    let result: VerificationResult

    var body: some View {
        if let check = result.failedCheck {
            Text("Failed check · " + check.replacingOccurrences(of: "_", with: " ")).foregroundStyle(.red)
        }
        Text("Revocation was not checked. Read the disclosed values before acting.")
        if result.documents.contains(where: { doc in
            doc.elements.contains { $0.namespace == "org.iso.18013.5.1" && $0.name == "age_over_18" && $0.displayText == "false" }
        }) {
            Text("The disclosed age check is false.").foregroundStyle(.red)
        }
        ForEach(result.documents.indices, id: \.self) { index in
            let doc = result.documents[index]
            Section(doc.docType) {
                Text(doc.trusted ? "Trusted issuer" : "Issuer trust not established")
                if !doc.authentication.isEmpty { Text("Device authentication · \(doc.authentication)") }
                ForEach(doc.elements.indices, id: \.self) { position in
                    let field = doc.elements[position]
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
