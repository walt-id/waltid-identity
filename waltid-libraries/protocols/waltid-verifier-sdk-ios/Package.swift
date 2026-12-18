// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "VerifierSDK",
    platforms: [.iOS("15.4")],
    products: [.library(name: "VerifierSDK", targets: ["VerifierSDK"])],
    targets: [
        .binaryTarget(
            name: "VerifierCore",
            path: "../waltid-verifier-mobile/build/XCFrameworks/release/VerifierCore.xcframework"
        ),
        .target(name: "VerifierSDK", dependencies: ["VerifierCore"], linkerSettings: [
            .linkedFramework("CoreBluetooth"), .linkedFramework("CoreNFC")
        ]),
        .testTarget(name: "VerifierSDKTests", dependencies: ["VerifierSDK"])
    ]
)
