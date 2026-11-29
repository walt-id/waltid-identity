// swift-tools-version: 5.9
import PackageDescription
import Foundation

// Independent resolution root. The shared Swift facade is compiled against the host-only KMP framework.
let directory = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
let compiledWallet = FileManager.default.fileExists(atPath: directory.appendingPathComponent("WalletCore.xcframework").path)
    ? "WalletCore.xcframework" : "../waltid-openid4vc-wallet-mobile-core/build/XCFrameworks/release/WalletCore.xcframework"

let package = Package(
    name: "WalletSDKCore",
    platforms: [.iOS("15.4")],
    products: [
        .library(name: "WalletSDK", targets: ["WalletSDK"]),
        .library(name: "WalletSDKShared", type: .dynamic, targets: ["WalletSDKShared"]),
        .library(name: "WalletSDKKeychainRecovery", type: .dynamic, targets: ["WalletSDKKeychainRecovery"]),
        .library(name: "WalletSDKKeychainRecoveryStatic", type: .static, targets: ["WalletSDKKeychainRecovery"]),
        .library(name: "WalletSDKEnterpriseCustody", type: .dynamic, targets: ["WalletSDKEnterpriseCustody"]),
        .library(name: "WalletSDKEnterpriseCustodyStatic", type: .static, targets: ["WalletSDKEnterpriseCustody"]),
    ],
    targets: [
        .binaryTarget(name: "WalletCore", path: compiledWallet),
        .target(name: "WalletSDK", dependencies: [.target(name: "WalletCore", condition: .when(platforms: [.iOS]))], exclude: FileManager.default.fileExists(atPath: directory.appendingPathComponent("Sources/WalletSDK/Notices").path) ? ["Notices"] : []),
        .target(name: "WalletSDKShared", dependencies: ["WalletSDK"]),
        .target(name: "WalletSDKKeychainRecovery", dependencies: ["WalletSDK"]),
        .target(name: "WalletSDKEnterpriseCustody", dependencies: ["WalletSDK"]),
    ]
)
