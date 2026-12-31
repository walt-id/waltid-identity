import CoreBluetooth

protocol BluetoothPermissionManager: AnyObject {
    var delegate: CBCentralManagerDelegate? { get set }
}

extension CBCentralManager: BluetoothPermissionManager {}

/// Wait only for authorization. The SDK checks the radio and handles denied access.
@MainActor
final class BluetoothPermission: NSObject, @preconcurrency CBCentralManagerDelegate {
    private let authorization: () -> CBManagerAuthorization
    private let makeManager: (CBCentralManagerDelegate) -> BluetoothPermissionManager
    private var manager: BluetoothPermissionManager?
    private var onDecision: (() -> Void)?

    init(
        authorization: @escaping () -> CBManagerAuthorization = { CBCentralManager.authorization },
        makeManager: @escaping (CBCentralManagerDelegate) -> BluetoothPermissionManager = {
            CBCentralManager(delegate: $0, queue: .main, options: [CBCentralManagerOptionShowPowerAlertKey: false])
        }
    ) {
        self.authorization = authorization
        self.makeManager = makeManager
    }

    func requestIfNeeded(onDecision: @escaping () -> Void) {
        cancel()
        guard authorization() == .notDetermined else {
            onDecision()
            return
        }
        self.onDecision = onDecision
        manager = makeManager(self)
    }

    func cancel() {
        manager?.delegate = nil
        manager = nil
        onDecision = nil
    }

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        authorizationDidChange(central)
    }

    func authorizationDidChange(_ source: BluetoothPermissionManager) {
        guard source === manager, authorization() != .notDetermined else { return }
        let completion = onDecision
        cancel()
        completion?()
    }
}
