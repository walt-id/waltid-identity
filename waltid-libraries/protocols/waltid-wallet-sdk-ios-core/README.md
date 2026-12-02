<div align="center">
<h1>walt.id Swift Wallet SDK Core</h1>
 <span>by </span><a href="https://walt.id">walt.id</a>
 <p>Native Swift wallet API for apps that provide their own protected storage.</p>

<a href="https://walt.id/community">
<img src="https://img.shields.io/badge/Join-The Community-blue.svg?style=flat" alt="Join community!" />
</a>
<a href="https://www.linkedin.com/company/walt-id/">
<img src="https://img.shields.io/badge/-LinkedIn-0072b1?style=flat&logo=linkedin" alt="Follow walt_id" />
</a>

  <h2>Status</h2>
  <p align="center">
    <img src="https://img.shields.io/badge/🟢%20Actively%20Maintained-success?style=for-the-badge&logo=check-circle" alt="Status: Actively Maintained" />
    <br/>
    <em>This project is being actively maintained by the development team at walt.id.<br />Regular updates, bug fixes, and new features are being added.</em>
  </p>
</div>

## Add the package

From the Identity repository root, build the core XCFramework and stage it with this package manifest. Choose an empty output directory.

```sh
./gradlew -PenableIosBuild=true :waltid-libraries:protocols:waltid-openid4vc-wallet-mobile-core:assembleWalletCoreReleaseXCFramework
python3 waltid-libraries/protocols/waltid-wallet-sdk-ios/scripts/stage-wallet-package.py host ./build/WalletSDKCore
```

Add the staged directory as a local package in Xcode. For a single app executable, link and import `WalletSDK`. Open the wallet with `.hostManaged(store)` and the same wallet ID on every launch. The package resolves without SQLCipher. [Compiled Swift setup](../waltid-wallet-sdk-ios/Tests/WalletSDKTests/WalletJourney.swift) · [Disk-backed Swift example](../../../waltid-applications/mobile-e2e-fixtures/persistence/ios/HostDiskStore.swift)

For an app and extension, both targets use the same staged package and link `WalletSDKShared`. The app embeds the shared runtime. For the built-in encrypted database, select the [standard Swift package](../waltid-wallet-sdk-ios). [Swift package products and extension setup](../waltid-wallet-sdk-ios/README.md#choosing-swift-package-products)
