<div align="center">
<h1>walt.id OpenID4VC Wallet Mobile Core</h1>
 <span>by </span><a href="https://walt.id">walt.id</a>
 <p>Kotlin wallet SDK for apps that provide their own durable storage.</p>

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

## Use in a Kotlin app

Select `id.walt.protocols:waltid-openid4vc-wallet-mobile-core` for Android or Kotlin Multiplatform. Pass `WalletPersistence.hostManaged(store)` in the wallet configuration and reopen with the same wallet ID after each restart. The core distribution includes the wallet API and platform signing providers and resolves without SQLCipher. [Compiled Android setup](../waltid-openid4vc-wallet-mobile/src/androidDeviceTest/kotlin/examples/WalletPersistence.kt)

Implement `HostWalletStore` over protected storage. Independent handles must compare record versions and commit a batch atomically. The host also supplies bounded reads, wallet isolation and exclusive erasure. The SDK owns the record formats and recovery rules. [Host storage contract](../waltid-openid4vc-wallet-mobile/src/commonMain/kotlin/id/walt/wallet2/mobile/persistence/HostWalletStore.kt) · [Disk-backed Android example](../../../waltid-applications/mobile-e2e-fixtures/persistence/android/src/host/kotlin/id/walt/persistence/consumer/Storage.kt)

Use the [standard mobile SDK](../waltid-openid4vc-wallet-mobile) for the built-in encrypted database with an SDK-managed or app-provided key. Native Swift apps can select the [core Swift package](../waltid-wallet-sdk-ios-core).
