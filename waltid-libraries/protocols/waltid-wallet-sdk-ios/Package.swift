// swift-tools-version: 5.9

import PackageDescription
import Foundation

let physicalFixtures = ProcessInfo.processInfo.environment["WALLET_SDK_PHYSICAL_FIXTURES"] == "1"
let bridgeFixtures = ProcessInfo.processInfo.environment["WALLET_SDK_BRIDGE_FIXTURES"] == "1"
precondition(!(physicalFixtures && bridgeFixtures), "Select only one isolated test fixture framework")

let directory = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
let compiledWallet = FileManager.default.fileExists(atPath: directory.appendingPathComponent("WalletCore.xcframework").path)
    ? "WalletCore.xcframework" : "../waltid-openid4vc-wallet-mobile/build/XCFrameworks/release/WalletCore.xcframework"

let package = Package(
    name: "WalletSDK",
    platforms: [.iOS("15.4")],
    // Optional products share the SDK runtime instead of embedding another copy in their consumers.
    products: [
        .library(name: "WalletSDK", targets: ["WalletSDK"]),
        .library(name: "WalletSDKShared", type: .dynamic, targets: ["WalletSDKShared"]),
        .library(name: "WalletSDKKeychainRecovery", type: .dynamic, targets: ["WalletSDKKeychainRecovery"]),
        .library(name: "WalletSDKKeychainRecoveryStatic", type: .static, targets: ["WalletSDKKeychainRecovery"]),
        .library(name: "WalletSDKEnterpriseCustody", type: .dynamic, targets: ["WalletSDKEnterpriseCustody"]),
        .library(name: "WalletSDKEnterpriseCustodyStatic", type: .static, targets: ["WalletSDKEnterpriseCustody"]),
    ],
    dependencies: [
        .package(url: "https://github.com/swiftlang/swift-docc-plugin", from: "1.5.0"),
        .package(url: "https://github.com/sqlcipher/SQLCipher.swift.git", exact: "4.19.0"),
    ],
    targets: [
        .binaryTarget(
            name: "WalletCore",
            path: physicalFixtures
                ? "../waltid-openid4vc-wallet-mobile/build/physical-fixtures/XCFrameworks/release/WalletCore.xcframework"
                : bridgeFixtures
                ? "../waltid-openid4vc-wallet-mobile/build/bridge-fixtures/XCFrameworks/release/WalletCore.xcframework"
                : compiledWallet
        ),
        .target(
            name: "WalletSDK",
            dependencies: [
                .target(name: "WalletCore", condition: .when(platforms: [.iOS])),
                .product(name: "SQLCipher", package: "SQLCipher.swift", condition: .when(platforms: [.iOS])),
            ],
            resources: [.copy("Notices/SQLCipher.txt")]
        ),
        .target(name: "WalletSDKShared", dependencies: ["WalletSDK"]),
        .target(name: "WalletSDKKeychainRecovery", dependencies: ["WalletSDK"]),
        .target(name: "WalletSDKEnterpriseCustody", dependencies: ["WalletSDK"]),
        .testTarget(
            name: "WalletSDKTests",
            dependencies: ["WalletSDK", "WalletSDKKeychainRecovery", "WalletSDKEnterpriseCustody"],
            swiftSettings: bridgeFixtures ? [.define("WALLET_SDK_BRIDGE_FIXTURES")] : []
        ),
    ]
)
