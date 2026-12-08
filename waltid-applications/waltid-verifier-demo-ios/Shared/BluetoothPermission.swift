import CoreBluetooth

/// The SDK's preflight never presents permission UI. Keep the manager alive while iOS prompts.
/// If preflight races the prompt, the user can retry in the same session after granting access.
final class BluetoothPermission: NSObject, CBCentralManagerDelegate {
    private var manager: CBCentralManager?

    func requestIfNeeded() {
        guard CBCentralManager.authorization == .notDetermined, manager == nil else { return }
        manager = CBCentralManager(delegate: self, queue: .main,
                                   options: [CBCentralManagerOptionShowPowerAlertKey: false])
    }

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        if CBCentralManager.authorization != .notDetermined { manager = nil }
    }
}
