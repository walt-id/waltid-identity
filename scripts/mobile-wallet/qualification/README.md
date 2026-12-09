# Qualify the Maven consumers

Use the clean Identity revision that produced the [staged repository](../README.md). Set `JAVA_HOME` to JDK 21 and `ANDROID_HOME` to an SDK with API 37. Use macOS with the [Apple toolchain](../../../docs/mobile-wallet-development.md) for KMP and the demo. Allow network access for the Gradle wrapper, toolchains and third-party dependencies. Keep output outside the checkout.

```sh
q=scripts/mobile-wallet/qualification
repo=/absolute/path/to/repository
version=1.4.0-alpha01
out=$(mktemp -d)

"$q/check.sh" android "$repo" "$version" "$out/android"
"$q/check.sh" kmp     "$repo" "$version" "$out/kmp"
"$q/check.sh" demo    "$repo" "$version" "$out/demo"
```

Each command needs a new output directory. It creates a separate project and Gradle home, disables the build cache and restricts walt.id dependencies to the supplied repository. Keep the revision, version and `build.log` from each successful run.

| Check | Evidence |
| --- | --- |
| Android | The standalone app depends only on the mobile SDK root. Both debug and R8-optimized, resource-shrunk APKs use a local debug signature. Never distribute them. |
| KMP | The standalone library compiles the account example for Android and both arm64 Apple targets, resolves custody and the platform recovery adapters, and links two static Release frameworks. Exercise optional services separately. |
| Demo | An export of committed `HEAD` builds Compose preview debug, its instrumentation APK and unsigned preview release. Gradle substitutes external SDK modules. Demo code and test helpers can still build from source. |

For both Android apps, retain the two `*-runtime.txt` reports. They list resolved artifacts, including the timestamped COSE build and SHA-256. A library project on the app runtime classpath, a wrong walt.id version, different staged bytes or a change to the accepted COSE build fails the check. Review differences before proceeding.

After publication, repeat all three commands with new output paths and a final `--public` argument. Keep the same local repository as the comparison baseline. Gradle then fetches walt.id modules exclusively from `https://maven.waltid.dev/releases`. Compare the runtime reports and repeat the journeys with the newly built apps. These commands never upload.

## Run the standalone app

Start a fresh disposable emulator, for example API 37. Install Node.js 20 or later, `adb` and `shasum` on the host. Pass the exact serial.

```sh
"$q/journey.sh" "$out/android" emulator-5554
```

The runner uses loopback port 39348, refuses an existing test package and removes its forwarding rule and app on exit. Discard the emulator afterwards. The app allows HTTP to loopback, uses synthetic data, disables key prompts and handles an unauthenticated request programmatically. Keep these settings confined to the fixture.

Expect 12 passing steps per APK in `journey.*/app.log`, with APK hashes and emulator details. The runner stops the process between steps. Keep `peer.log` alongside the app log.

- Reject the first transaction code, retry the same grant, reopen the saved SD-JWT VC, dismiss a request and refuse another. The peer checks the refusal contains no presentation.
- Share the reviewed name. The peer verifies the issuer and holder signatures, disclosure, state, nonce, audience and binding hash. Repeat after authorization-code issuance with a simulated browser return and S256.
- Drop the second credential response after issuance. Expect uncertain delivery without automatic retry, then recover the first stored ID after reopening.

## Exercise the Compose demo

On a separate disposable emulator with Google Play services and Credential Manager support, install the two preview debug APKs from the export. These optional tests include external demo services and can replace test wallet state. Use only disposable data. Follow the [demo setup](../../../waltid-applications/waltid-wallet-demo-compose/README.md) for provider selection and device prerequisites.

```sh
serial=emulator-5554
apk="$out/demo/project/waltid-applications/waltid-wallet-demo-compose/androidApp/build/outputs/apk"
adb -s "$serial" install "$apk/preview/debug/androidApp-preview-debug.apk"
adb -s "$serial" install "$apk/androidTest/preview/debug/androidApp-preview-debug-androidTest.apk"
pkg=id.walt.walletdemo.compose.android
cases="$pkg.PinPersistenceTest#relaunchShowsLoginAndAcceptsOriginalPin"
cases="$cases,$pkg.WalletExternalFlowE2ETest#warmExternalIssuanceKeepsReceiptUntilDoneAndReturnsToWallet"
cases="$cases,$pkg.DigitalCredentialSharingE2ETest#sharesMdocThroughClearOpenId4VpDcApi"
adb -s "$serial" shell am instrument -w -r -e class "$cases" \
    id.walt.wallet.compose.test.test/androidx.test.runner.AndroidJUnitRunner > "$out/demo/instrumentation.log"
```

Check each named case ran and ended with status code 0. Require final instrumentation code -1. Record mdoc receipt and system sharing as separate scenarios. An APK build alone leaves these checks open.

## Physical smoke checklist

Use a normal host built against the same packages on dedicated test phones. Keep existing wallets separate. Record the OS, host build and package hashes, peer, format, grant, outcome and any skipped steps. Omit credentials, callback URLs, codes and personal identifiers.

1. Open a fresh test wallet with device key protection enabled. Confirm the expected prompt and cancel once. Check cancellation leaves the wallet usable.
2. Receive synthetic data through a real offer link and browser callback. Check the return reaches the intended account. Terminate and reopen the app, then inspect the stored credential.
3. Check the displayed recipient, trust result and requested fields. Dismiss and refuse separate requests. Check the peer receives no presentation.
4. Approve a fresh request with the device prompt. Check the peer accepts the bound presentation and receives only the reviewed fields. Record any system picker or optional adapter checks separately.
