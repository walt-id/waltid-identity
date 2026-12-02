#!/usr/bin/env bash
# Exercise both shipped Swift products in the WalletCore bridge-consumer job.
set -euo pipefail
IFS=, read -r platform device os extra <<< "${1:?Supply the CI simulator destination}"
[[ "$platform" == 'platform=iOS Simulator' && "$device" == name=?* && "$os" == OS=[0-9]* && -z "$extra" ]]
output="${RUNNER_TEMP:?}/wallet-persistence"
mkdir -p "$output"
qa="$PWD/waltid-applications/mobile-e2e-fixtures/persistence"
python3 -m venv "$output/fixture-env"
python="$output/fixture-env/bin/python"
"$python" -m pip install --disable-pip-version-check cryptography Pillow
command -v xcodegen >/dev/null || brew install xcodegen
# The standard release XCFramework was restored and verified by the producing CI job.
./gradlew -PenableIosBuild=true --max-workers=1 \
  :waltid-libraries:protocols:waltid-openid4vc-wallet-mobile-core:assembleWalletCoreReleaseXCFramework
simulator=$(xcrun simctl create 'Wallet persistence CI' "${device#name=}" "iOS ${os#OS=}")
trap 'xcrun simctl delete "$simulator"' EXIT
xcrun simctl bootstatus "$simulator" -b
for mode in host builtin; do
  "$python" "$qa/release-ios.py" "$mode" --system-xcode --output "$output/$mode" --simulator "$simulator"
  "$python" "$qa/../migration/with-issuer.py" --loopback --port 18760 -- \
    "$python" "$qa/exercise-ios.py" "$mode" --system-xcode --release "$output/$mode" --simulator "$simulator"
  "$python" "$qa/release-ios.py" "$mode" --with-adapters --output "$output/$mode-adapters"
done
