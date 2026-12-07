<div align="center">
<h1>walt.id OpenID4VC Wallet Mobile</h1>
 <span>by </span><a href="https://walt.id">walt.id</a>
 <p>Kotlin wallet SDK for Android and iOS.</p>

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

Use the Kotlin SDK in an Android or Kotlin Multiplatform app to receive and present credentials. Native Swift apps can start with the [Swift WalletSDK](../waltid-wallet-sdk-ios/README.md).

## Add the SDK

Build from the Identity checkout with the Android SDK for Android (minimum API 30), or with macOS and Xcode for iOS. Enable the targets you use with `-PenableAndroidBuild=true` or `-PenableIosBuild=true`. Add the dependency to the Android module or the source set shared by your Android and iOS targets.

```kotlin
implementation(project(":waltid-libraries:protocols:waltid-openid4vc-wallet-mobile"))
```

## Open a wallet

This first read lists credential cards (an empty list for a new wallet). Call it from a coroutine.

<!-- doc-snippet:start kotlin-open-wallet -->
```kotlin
import android.content.Context
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.credentials.CredentialSummary
import id.walt.wallet2.mobile.open
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

suspend fun storedCards(context: Context): List<CredentialSummary> {
    val wallet = Wallet.open(context)
    try {
        return wallet.credentialSummaries()
    } finally {
        withContext(NonCancellable) { wallet.close() }
    }
}
```
<!-- doc-snippet:end kotlin-open-wallet -->

For details, call `wallet.credentialWithStatus(id)` while the wallet is open. A removed card returns `null`. [Choose a read for lists, details or full exports](https://docs.walt.id/community-stack/mobile-wallet/integrate-the-sdk#list-credentials-and-open-a-detail).

For a signing session, keep the wallet open and pass a callback that returns the currently resumed `FragmentActivity`, e.g. `Wallet.open(context) { resumedActivity }`. Kotlin on iOS uses `Wallet.open()`. Pass the resulting handle into shared code. [Configure a wallet and initialize its signing identity](https://docs.walt.id/community-stack/mobile-wallet/integrate-the-sdk).

1. [Receive a credential](https://docs.walt.id/community-stack/mobile-wallet/receive-credentials). Call `startIssuance`, show the offer and accept the selected grant. The outcome carries stored credential IDs and any deferred work. Keep the session ID. If `retry` permits signing, use `pendingIssuanceSigning` to show the remaining requests and ask for fresh approval.
2. [Present a credential](https://docs.walt.id/community-stack/mobile-wallet/present-credentials). Call `previewPresentation`, review the holder’s selection and pass the confirmed review to `submitPresentation`. Deliver any prepared response.

The [compiled Kotlin journey](src/commonTest/kotlin/examples/WalletJourney.kt) connects both flows, including browser callbacks, consent and cleanup. Browse the [hosted Kotlin API reference](https://sdk.docs.walt.id/wallet-mobile/) or [generate Dokka for this checkout](../../../docs/mobile-wallet-development.md#api-documentation-checks).

For the contracts in this checkout, see the platform open functions ([Android](src/androidMain/kotlin/id/walt/wallet2/mobile/OpenWallet.kt) and [iOS](src/iosMain/kotlin/id/walt/wallet2/mobile/OpenWallet.kt)), [issuance grants](src/commonMain/kotlin/id/walt/wallet2/mobile/issuance/IssuanceSession.kt) and [Wallet presentation methods](src/commonMain/kotlin/id/walt/wallet2/mobile/Wallet.kt).

For an in-person mdoc exchange, see the [paired proximity examples](https://docs.walt.id/community-stack/mobile-wallet/proximity-sharing#integrate-the-session) and [Kotlin transport configuration](docs/proximity.md).

## Contributing

[Build, test and qualify the SDK](../../../docs/mobile-wallet-development.md). The [Compose demo](../../../waltid-applications/waltid-wallet-demo-compose/README.md) shows the Kotlin API in an app.

[Apache License 2.0](../../../LICENSE)
