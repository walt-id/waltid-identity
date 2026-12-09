# Stage a Swift evaluation package locally

Use an isolated clean export of the exact Identity revision. Record its full commit, Xcode and Swift versions. From its root run the following, replacing the example URL and output path. Use a new directory each time.

```sh
./gradlew --max-workers=2 -PenableIosBuild=true :waltid-libraries:protocols:waltid-openid4vc-wallet-mobile:assembleWalletCoreReleaseXCFramework
python3 scripts/mobile-wallet/swift/stage-swift-package.py https://localhost:48971/WalletCore.zip /tmp/new-wallet-stage
```

The script writes `WalletCore.zip`, prints its SwiftPM checksum and prepares `waltid-wallet-sdk-ios/` with the matching Swift sources, notices and package README. Keep this script beside its README. Use the resulting directory only after the script exits successfully. It compares production targets, products and dependencies with the checkout's package graph, removes test fixtures and documentation tooling, and checks for production arm64 device and simulator slices. Review the notices for the exact shipped dependencies before publishing.

Initialize a local Git repository **inside the package directory**, commit its files and tag that commit `1.4.0-alpha01`. Keep the zip outside Git. Serve only the zip from a separate directory bound to loopback. SwiftPM requires HTTPS in the manifest. For local testing, add this project-only mirror mapping in `App.xcodeproj/project.xcworkspace/xcshareddata/swiftpm/configuration/mirrors.json`.

```json
{"version":1,"object":[{"original":"https://localhost:48971/WalletCore.zip","mirror":"http://127.0.0.1:48971/WalletCore.zip"}]}
```

Resolve the tagged Git URL as an exact package dependency from fresh caches. Check the resolved revisions, the downloaded binary checksum, the Release build and archive, and a real app journey. Test the native demo against that same tag, including its shared support and key-attestation packages. Verify one shared runtime across app and extension. Keep fixture authorization, peer outcomes and remaining hardware checks explicit.

For a real release, use the final immutable HTTPS URL, independently verify the served bytes, and repeat resolution and qualification with no mirror. Preserve the qualified zip bytes if only the URL changes. Repeat checks on the final manifest and tag. Include the evaluation warning in release notes. Never replace a published tag or binary.

Review the minimum OS of the individual native objects and linker warnings before advertising a deployment floor. The first local alpha rehearsal found Signum Supreme 0.16.0 ships an iOS 18.5 object despite the package manifest declaring 15.4. Resolve or explicitly limit that claim and update the staged README before release.

Keep local rehearsal bytes private. The first release libraries contained absolute developer-home paths. Use a neutral build directory and home, inspect the final artifacts for private paths, and repeat qualification when bytes change.
