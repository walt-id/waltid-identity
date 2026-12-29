# iOS CI

The macOS workflow selects Kotlin simulator tests, native consumers, Compose
consumers, Enterprise integration tests and SDK docs independently. A docs-only or
Enterprise-only selection also runs the framework producer; simulator-only runs
do not need it. Linux docs and Kotlin simulator tests can start independently.

The iOS test jobs, shared framework producer and macOS SDK docs use Xcode 27.2 (27B52)
on GitHub's [`xcode-27` arm64 image](https://github.com/actions/runner-images/blob/main/images/macos/xcode-27-arm64-Readme.md).
Demo, bridge, Enterprise, recovery and visual tests use an iPhone 17 on the
[pinned iOS runtime](../../ci/ios-simulator-version). Missing or invalid pins
fail setup. `DEVELOPER_DIR` pins Xcode for the macOS
workflow and for framework verification. Reusable workflows do not inherit the
caller env, so `wallet-core-framework.yml` and `mobile-sdk-docs.yml` set the same
pin themselves. Composite actions inherit the pin from the job that calls them.
Keep the producer and SDK-docs toolchain pins aligned because framework reuse
requires an exact Xcode match.

The [image release](https://github.com/actions/runner-images/releases/tag/xcode-27-arm64/20261104.0337)
includes Xcode 27.2 final. A [main-branch simulator job](https://github.com/walt-id/waltid-identity/actions/runs/42063244489/job/127396832815)
received that image on 5 November 2026; allocations were still mixed during rollout.
Older allocations may resolve `Xcode_27.2.app` to the release candidate. Visual
comparisons require the final build, and framework reuse still requires an exact
Xcode match between producer and consumer.

## Shared release framework

One producer, `.github/workflows/wallet-core-framework.yml`, assembles the full
release `WalletCore.xcframework`, including device and simulator arm64 slices.
Its `--max-workers=1` limit avoids concurrent native links on the small hosted
runner. It records the four resolved repository revisions. With no `checkout-refs`
input it pins Identity to the caller head SHA and resolves the other repositories
from the caller ref, which is the main CI path. A caller that already has exact
revisions, such as the release tag job, passes those SHAs in instead.

`gradle-macos.yml` calls the producer when a native, Compose, Enterprise,
macOS docs, or SwiftUI visual lane is selected. `release-candidate.yml` calls it
after the tag job and passes the producer's `checkout-refs` and `artifact-name`
into `mobile-sdk-docs.yml`. That docs job restores the artifact and skips
`assembleWalletCoreReleaseXCFramework`.
`generate-docc.sh` then documents the Swift package, whose `WalletCore` binary
target is the restored XCFramework path. Downstream consumers check out those
exact revisions and restore the same-run artifact. The manifest verifies the
Identity commit, Xcode version, release configuration, platform coverage and file
hashes before the framework is used. The archive is retained for one day; rerun
the producer if it has expired.

If a caller does not pass an artifact, the docs action still assembles the
framework itself, with `--max-workers=1` and a 75 minute step budget inside the
docs job's 120 minute limit.

Proximity bridge tests verify and reuse that release artifact, then build their
isolated simulator fixture with one Gradle worker. They verify the release again
afterwards to ensure the fixture build did not replace it. Gradle builds the fixture
on each runner; Swift tests and result collection always execute.

## TestFlight archives

Promotion and manual TestFlight runs use the same Xcode 27.2 toolchain and
WalletCore producer as mobile CI. Both apps restore the verified framework from
that run. Keep the TestFlight Xcode pin aligned when updating the producer.

Both archives use the standard `xcode-27` runner. Only the Compose archive
links the Kotlin/Native shared UI. Its Gradle process uses a 12 GiB heap limit
and one worker.

For a signed rehearsal, run **Distribute iOS TestFlight** on the intended ref
with `export_only` checked. Both apps use the normal archive and IPA export steps.
The workflow skips TestFlight upload. The Compose archive log shows the Gradle
daemon arguments, worker leases and `sharedUI:linkReleaseFrameworkIosArm64` result.

If WalletCore succeeded and only an archive failed, use **Re-run failed jobs**
while the one-day WalletCore artifact is available. This reuses that framework.
Once the artifact expires, run **Distribute iOS TestFlight** on the intended
release ref, select only the failed app and supply an unused build number.
Leave `export_only` unchecked to upload. This builds a fresh WalletCore and
avoids uploading the successful app again.

## External TestFlight groups

Fastlane uploads the IPA and its notes. The separate **TestFlight external testing**
workflow targets an existing build by iOS bundle ID, marketing version and build
number. The transfer to external testers is opt-in. Signing rehearsals and
standalone archive uploads never start it.

1. In App Store Connect, configure the external groups, enable their public links
   and complete the beta review information. Use an App Store Connect team key
   with access to the selected apps and permission to manage TestFlight. The workflow
   uses the same three `APP_STORE_CONNECT_*` secrets as the uploader.
2. Set the full public invitation URLs in GitHub Actions repository variables.
   Use `TESTFLIGHT_COMPOSE_PUBLIC_LINK` and `TESTFLIGHT_NATIVE_PUBLIC_LINK` for
   the wallets, and `TESTFLIGHT_VERIFIER_COMPOSE_PUBLIC_LINK` and
   `TESTFLIGHT_VERIFIER_NATIVE_PUBLIC_LINK` for the verifiers. Match the
   [links in the README](../../../README.md). The job verifies each link
   against the corresponding app before making changes.
3. Run **TestFlight external testing** with the exact uploaded version and build.
   Choose a single app, `both` for the wallets or `verifier` for both verifiers.
   Use a pair only when both builds have identical numbers. Leave `distribute`
   unchecked to inspect group membership, auto-notify and Apple's review state.
4. To distribute that build, repeat with `distribute` checked. For future general
   releases, set `TESTFLIGHT_AUTO_DISTRIBUTE` to `true`. Unset it to stop future
   automatic submissions.

Promotion waits for all selected uploads to succeed and reuses the exact app,
marketing version and build number for each archive. Wallets use the promotion
run number. Verifiers share one UTC build number calculated before archiving.
Releases without the verifier apps target only the wallets.

Distribution waits up to five minutes for Apple to process the exact build.
If processing takes longer, inspect it later and rerun distribution for that
build. The job confirms group assignment before enabling automatic notification
and submitting eligible builds. Auto-notify applies to the whole build. If
another external group or individual testers are assigned, manage distribution
in App Store Connect. Internal groups can stay assigned.

Apple decides whether each build needs review. The job uses the selected
build's own approval state. The job summary distinguishes pending review
from active testing. Check again before announcing availability. If Apple
needs export compliance or rejects a submission, resolve it in App Store
Connect. If an approved build still needs **Start Testing**, check its
assigned testers first. A manual notification goes to all assigned testers.

After a partial failure, inspect the same build and rerun only the affected
app. The job rechecks membership and review state without re-uploading the
binary, expiring other builds or cancelling an existing review.

See [Apple's external testing guide](https://developer.apple.com/help/app-store-connect/test-a-beta-version/invite-external-testers/).

## Shared app test products

Two build jobs prepare the selected native and Compose Debug test targets with
`build-for-testing`. Each job retains its app's document-provider signing,
entitlement and embedding checks, then packages an `.xctestproducts` bundle.
Compose's generated framework symlink is materialized inside the bundle so it
does not depend on the producer's build directory. The manifest binds all four
repository revisions, exact Xcode version, configuration, expected test targets,
file hashes and modes. Consumers verify the archive and its contents before use.
Artifacts are named for their producing job's attempt and retained for one day.
Native and Compose publish separate artifact outputs so partial reruns can reuse
the successful sibling's bundle from its original attempt.

Native and Compose functional tests, Enterprise tests and SwiftUI visual comparisons
use those bundles with `test-without-building`. Each suite keeps its own selectors,
simulator, fixture lifetime and result checks. Local action/task callers without
an app artifact retain their build path. The Compose test job needs only its
self-contained app bundle; native visual and bridge consumers also restore the
release framework. The app build jobs have a 45-minute limit;
the existing consumer limits below remain unchanged.

For prebuilt native and Compose demos, CI retries once on a fresh simulator only
when the unit suite passed with permitted skips, the UI bundle contains only the
XCTest startup crash, and the same runner's Accessibility waiter timed out.
The retry uses the same products and selectors within the original deadline.
CI warns and archives both result bundles. Only the complete rerun goes through
normal report verification. Missing or ambiguous evidence leaves the job failed.

The shared iOS fixture client waits for an initial network route within its
60-second resource timeout and logs waits without request data. Only opted-in
GETs can be retried. Offer and verifier session creation POSTs run once.

Functional consumers run in three jobs: native demo, Compose demo and Swift bridge.
Bridge tests run whenever either native or Compose is selected. Matrix failures
do not cancel siblings; every selected job must succeed for the reusable workflow
and `ci-gate` to succeed. Reports and logs have distinct names for each consumer.
Each job's selected functional phases share a 160-minute deadline. Report collection
and native/Compose execution checks run outside that deadline, with 10 minutes of their own.
Only the native job runs the 30-minute SwiftUI comparison. A visual-only selection
runs that native job without functional tests or functional-report requirements.
The 210-minute job budget leaves 10 further minutes for setup and artifact uploads.
These limits bound failures; successful runs finish as soon as their suites complete.

The Enterprise task accepts `-Penterprise.ios.walletCoreArtifact=<directory>` to
verify an already restored artifact. Without that property, it builds the release
framework itself. CI also supplies `-Penterprise.ios.testProductsArtifacts=<directory>`
with the `native/` and `compose/` artifact directories. The task verifies each
selected app bundle before starting its fixture; without that property, it builds
each app itself. In both paths, the fixture starts after build preparation succeeds
and is stopped after XCTest.
The task's `enterprise.ios.destination` property (or `IOS_SIMULATOR_DESTINATION`)
must use `platform=iOS Simulator,name=<device type>,OS=<version>` with the
pinned version in CI. The task validates this format before
running task dependencies. An existing simulator ID or `OS=latest` cannot select
the fresh, runtime-pinned destinations that keep the two demos isolated.
Enterprise runs the native SDK and both native and Compose batch suites.
Report gates require all three suites.

## Unattended coverage

Native app and Swift package tests discover their targets by default. Explicit
exclusions reserve physical signing prompts for attended checks, batch issuance
for the Enterprise fixture phase, and Swift Keychain/persistence snippets for the
entitled native app host. Result checks require nonempty unit and UI targets
separately, require nonempty sharedLogic and Swift SDK results, and retain class
guards for conditional bridge fixtures, platform adapters and app-hosted
Keychain/persistence sources. They reject failures and unexpected skips across
reported cases. The native app permits only its two recovery checks that require
physical hardware or an operator to skip. sharedLogic links
and executes its complete Kotlin iOS test target using
the toolchain's existing SwiftPM dependency linkage.

Recovery creates its own simulator from `IOS_SIMULATOR_DESTINATION`. It uses
the standard runtime identifier because the iPhone Duo runtime can share its
display name. Local runs may omit the destination to let simctl select a
compatible runtime. Signum boots the simulator after linking and signing its
entitled Keychain host. Wallet recovery reuses that simulator. The job
requires the ownership suite and retains per-test JUnit results. It discovers
all tests except the physical Secure Enclave class and rejects skipped or incomplete runs.
The platform result guard also requires X.509 reports on JVM, JS Node, Android host
and iOS Simulator. Only the deferred Ed25519 cases may skip, with exceptions scoped
to the platforms that declare them.

There are no method inventories or fixed test counts to update when adding or
renaming ordinary tests. Missing Android PIN or browser opt-in makes the affected
test skip, which fails the result check even when the rest of its suite passes.
DC API and offline ITB profile checks also require their suites without fixing the
number of methods. Cloud, fixture, physical-device and isolated-process selectors
continue to route tests to the environment they need.

Android wallet device tests exclude the separately orchestrated recovery lifecycle
and the three suites that need an operator for native authorization or live ITB.
Wallet, crypto backend and both Compose instrumentation modules reject every
unexpected skip and require nonempty reports. Suite guards
catch lost targets or critical classes; individual test deletion remains visible
in source review rather than a duplicate method inventory.

The Enterprise phase runs SDK contracts plus native and Compose batch journeys
with its existing issuer/verifier fixture. The fixture URL reaches XCTest through
Xcode's `TEST_RUNNER_` environment forwarding. Native and Compose batch reports
are checked separately and retained on successful runs. App, shared iOS and shared
attestation fixture changes select the Enterprise lane as well as their ordinary
consumer lanes; new test files in these targets need no lane configuration entry.

## Compose URL handoffs

Compose tests create a temporary simulator from the workflow's named device type
and explicit iOS version, wait for boot completion, and delete it after execution.
Only the Compose wallet handles the demos' shared URL schemes there. XCTest's
system URL opener delivers links to the running wallet. Test and cleanup failures
propagate through the existing phase runner.

## Failure handling

Consumer XCTest commands disable verbose system diagnostic collection by default
with `-collect-test-diagnostics never`. This avoids long simulator diagnostic waits
after tests complete; ordinary result bundles, assertions, reports and test
attachments remain enabled. Select `collect-test-diagnostics: on-failure` when
dispatching or calling the workflow to collect verbose diagnostics such as
sysdiagnose. Direct script invocations accept `XCODE_TEST_DIAGNOSTICS=on-failure`.
This setting does not change test selection, timeouts or failure propagation.

Build/test steps and jobs have separate time limits, leaving time to collect
reports after a step fails. A small phase runner retains command output and
start/end/exit metadata; it propagates command failures and terminates the command's
process group on cancellation. Failed or cancelled consumer executions retain raw
result bundles and phase logs for seven days, including when a bundle cannot be
converted to JUnit. Converted consumer reports are also retained on success.
App producers and Enterprise retain phase logs and timings on success too.
There is no periodic resource sampling or unconditional Gradle profiling.
Missing required test reports fail the affected lane and the aggregate CI gate.

Run the local helper checks with:

```sh
python3 -m unittest discover -s .github/scripts/mobile-ci -p 'test_*.py'
.github/scripts/ci/test-macos-lane-predicates.sh
```
