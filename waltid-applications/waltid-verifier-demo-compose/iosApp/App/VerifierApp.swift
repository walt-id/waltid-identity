import Foundation
import SwiftUI
import VerifierDemoUI

@main
struct VerifierApp: App {
    var body: some Scene { WindowGroup { ProtectedDemo() } }
}

private struct ProtectedDemo: View {
    @Environment(\.scenePhase) private var phase

    var body: some View {
        Demo().ignoresSafeArea()
            .overlay {
                if phase != .active { Color(uiColor: .systemBackground).ignoresSafeArea() }
            }
    }
}

private struct Demo: UIViewControllerRepresentable {
    func makeUIViewController(context: Context) -> UIViewController {
        AppleDemoKt.verifierDemo(host: AppleHost(), demoRoot: demoIssuerRoot())
    }

    func updateUIViewController(_ uiViewController: UIViewController, context: Context) {}
}

private final class AppleHost: DemoAppleHost {
    private let permission = BluetoothPermission()
    func requestBluetooth() { permission.requestIfNeeded() }
    func publicKeyPem() -> String? { try? DemoReaderKey.publicPEM() }

    func sign(payload: KotlinByteArray) -> KotlinByteArray? {
        let message = Data((0..<payload.size).map { UInt8(bitPattern: payload.get(index: $0)) })
        guard let raw = try? DemoReaderKey.sign(message) else { return nil }
        let bytes = KotlinByteArray(size: Int32(raw.count))
        for (index, byte) in raw.enumerated() { bytes.set(index: Int32(index), value: Int8(bitPattern: byte)) }
        return bytes
    }
}
