#!/usr/bin/env bash
# Run in a disposable export of the exact Identity revision.
set -euo pipefail
out=${1:?Swift candidate directory}
package=${2:?distribution checkout}
repo=${3:?distribution repository}
mode=${4:-candidate}
simulator_version=$(<.github/ci/ios-simulator-version)
[[ $simulator_version =~ ^[0-9]+\.[0-9]+(\.[0-9]+)?$ ]] || { echo "Invalid iOS simulator version" >&2; exit 1; }
record="$out/package.json"
jq -e --arg repo "$repo" '.repository == $repo' "$record" >/dev/null
commit=$(jq -er .commit "$record")
work=$(mktemp -d /tmp/wallet-consumer.XXXXXX)
server=
cleanup() {
    if [[ -n "$server" ]]; then kill "$server" || true; fi
    rm -rf "$work"
}
trap cleanup EXIT
case "$mode" in
    candidate)
        mkdir "$work/mirror"
        ln -s "$(cd "$out" && pwd)/WalletCore.zip" "$work/mirror/WalletCore.zip"
        python3 -m http.server 48973 --bind 127.0.0.1 --directory "$work/mirror" &
        server=$!
        python3 scripts/mobile-wallet/qualification/swift_consumer.py "$package" "$record" --archive "$out/WalletCore.zip"
        kill -0 "$server"
        ;;
    public)
        version=$(jq -er .version "$record")
        curl --fail --location --silent --show-error \
            "https://github.com/$repo/releases/download/walletcore-$version/WalletCore.zip" -o "$work/WalletCore.zip"
        test "$(swift package compute-checksum "$work/WalletCore.zip")" = "$(jq -er .checksum "$record")"
        python3 scripts/mobile-wallet/qualification/swift_consumer.py "$package" "$record"
        ;;
    *) exit 2 ;;
esac
project=waltid-applications/waltid-wallet-demo-ios/iosApp/iosApp.xcodeproj
args=(-project "$project" -scheme iosApp -derivedDataPath "$work/consumer" -disablePackageRepositoryCache)
xcodebuild "${args[@]}" -configuration Release -destination generic/platform=iOS CODE_SIGNING_ALLOWED=NO build
python3 scripts/mobile-wallet/qualification/swift_linkage.py \
    "$work/consumer/Build/Products/Release-iphoneos/iosApp.app" > "$out/$mode-linkage.json"
xcodebuild "${args[@]}" -configuration Debug -destination "platform=iOS Simulator,name=iPhone 17,OS=$simulator_version" \
    -resultBundlePath "$work/wallet.xcresult" -parallel-testing-enabled NO \
    -only-testing:iosAppTests/WalletIntegrationTests/testManagedEncryptedWalletBootstrapsAcrossRecreation \
    -only-testing:iosAppTests/WalletIntegrationTests/testReceiveAndPresentEudiPidSdJwtAgainstDemoIssuer2AndVerifier2 \
    -only-testing:iosAppTests/WalletIntegrationTests/testReceiveAndPresentEudiPidMdocAgainstDemoIssuer2AndVerifier2 test
xcrun xcresulttool get test-results summary --path "$work/wallet.xcresult" > "$out/$mode-tests.json"
jq -e '.passedTests == 3 and .skippedTests == 0' "$out/$mode-tests.json"
pins="$project/project.xcworkspace/xcshareddata/swiftpm/Package.resolved"
jq -e --arg rev "$commit" '.pins[] | select(.identity == "waltid-wallet-sdk-ios") | .state.revision == $rev' "$pins"
