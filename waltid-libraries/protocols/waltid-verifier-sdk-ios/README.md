# VerifierSDK

The Swift Package declares an iOS 15.4 deployment target. Runtime compatibility below iOS 18.5 remains unverified due to a linked dependency. Build its local binary from the Identity root.

```sh
./gradlew :waltid-libraries:protocols:waltid-verifier-mobile:assembleVerifierCoreReleaseXCFramework -PenableIosBuild=true
```

Add this directory as a local Swift package in Xcode and link VerifierSDK. Run the VerifierSDK package tests on an Apple Silicon iOS simulator. The tests import only the public Swift package. See the [integration guide](Sources/VerifierSDK/Documentation.docc/VerifierSDK.md).

## Deployment and combined linkage

The package declares iOS 15.4 to match WalletSDK. A standalone arm64 consumer linked at that deployment target, with a linker warning. Signum Supreme 0.16.0 contributes a prebuilt AESwift object whose minimum OS is 18.5. The link map confirms that the standalone executable includes this object. Runtime compatibility below 18.5 remains unqualified. Before advertising that range, obtain a dependency build targeting the lower baseline and exercise it on the oldest supported OS.

A local arm64 link probe compiled both public Swift facades, created both actors in one executable and linked normally against a cached WalletCore release, SQLCipher 4.19.0 and the new VerifierCore release. The link succeeded with the same deployment warning. This checks one linker configuration only. Forcing every archive member into a combined link exposed duplicate AESwift and OpenSSL symbols. Avoid force-loading both archives. Qualify the final executable and its runtime behaviour independently before shipping a combined app. Keep generated Kotlin types private to each facade.
