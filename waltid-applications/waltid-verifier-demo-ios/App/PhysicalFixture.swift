#if DEBUG && VERIFIER_DEVICE_TEST
import CoreBluetooth
import SwiftUI
import VerifierSDK

/// Disposable two-device harness. Only a redacted observation leaves the exchange.
struct PhysicalFixture: View {
    let run: String
    private let environment = ProcessInfo.processInfo.environment
    @StateObject private var model = VerifierModel()

    var body: some View {
        VStack(spacing: 16) {
            Text("walt.id reader · physical test").font(.headline)
            Text(model.state?.phase.rawValue ?? "Starting")
            if let verdict = model.state?.result?.verdict { Text(verdict.rawValue) }
            if let error = model.error { Text(error) }
            Button("Cancel") { model.clear() }
        }
        .task {
            if environment["WAL_READER_EXPORT_KEY"] == "1" {
                do {
                    let pem = try DemoReaderKey.publicPEM()
                    writeReport(["run": run, "phase": "keyReady", "publicKey": pem])
                } catch {
                    write(phase: "keyUnavailable")
                }
                return
            }
            if let chain = environment["WAL_READER_CHAIN"] {
                model.signed = true
                model.chain = chain
            }
            UIApplication.shared.isIdleTimerDisabled = true
            defer { UIApplication.shared.isIdleTimerDisabled = false }
            model.requests = [.licence]
            model.requests[0].fields.removeAll { $0.name == "portrait" }
            model.useBundled = false
            model.roots = environment["WAL_READER_ROOT"] ?? ""
            let role = environment["WAL_READER_ROLE"] ?? "dual"
            let method = environment["WAL_READER_ENGAGEMENT"] ?? "qr"
            let qr = environment["WAL_READER_QR"]
            guard ["central", "peripheral", "dual"].contains(role),
                  !model.roots.isEmpty, method == "nfc" || (method == "qr" && qr != nil) else {
                write(phase: "invalidFixture")
                return
            }
            model.central = role != "peripheral"
            model.peripheral = role != "central"
            write(phase: "starting")
            model.start(method == "nfc" ? .nfc : .qr)
            while !Task.isCancelled && model.busy {
                write(phase: model.state?.phase.rawValue ?? "starting")
                if method == "qr", let qr, model.state?.phase == .awaitingEngagement {
                    _ = await model.scan(qr)
                } else if model.state?.phase == .prerequisitesRequired && CBCentralManager.authorization == .allowedAlways {
                    model.retry()
                }
                try? await Task.sleep(nanoseconds: 250_000_000)
            }
            write(phase: model.state?.phase.rawValue ?? (model.error == nil ? "cancelled" : "configurationFailed"))
        }
        .onDisappear {
            UIApplication.shared.isIdleTimerDisabled = false
            model.clear()
        }
    }

    private func write(phase: String) {
        let result = model.state?.result
        let document = result?.documents.first
        let fields = document?.elements ?? []
        let expected = ["given_name": "Ada", "family_name": "Lovelace"]
        let matched = result?.documents.count == 1 && document?.docType == "org.iso.18013.5.1.mDL" &&
            fields.count == expected.count && expected.allSatisfy { name, value in
                fields.contains {
                    $0.namespace == "org.iso.18013.5.1" && $0.name == name && $0.source == "issuer" && $0.displayText == value
                }
            }
        let report: [String: Any] = [
            "run": run, "phase": phase, "verdict": result?.verdict.rawValue ?? "",
            "failedCheck": result?.failedCheck ?? "", "failure": model.state?.failure?.rawValue ?? "",
            "matched": matched, "trusted": document?.trusted ?? false,
            "authentication": document?.authentication ?? ""
        ]
        writeReport(report)
    }

    private func writeReport(_ report: [String: Any]) {
        let destination = URL.documentsDirectory.appending(path: "verification.json")
        try? JSONSerialization.data(withJSONObject: report).write(to: destination, options: .atomic)
    }
}
#endif
