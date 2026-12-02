#!/usr/bin/env bash
set -euo pipefail

mode="${1:---check}"
if [[ "$mode" == --products && $# == 2 ]]; then
  # Release-consumer archives already contain the compiled device module.
  products="$(cd "$2" && pwd)"
  output="$(mktemp -d)"
  trap 'rm -rf "$output"' EXIT
elif [[ $# -gt 1 || ( "$mode" != --check && "$mode" != --update ) ]]; then
  echo "Usage: $0 [--check|--update|--products <Release-iphoneos directory>]" >&2
  exit 2
fi

cd "$(dirname "$0")/.."
baseline="api/WalletSDK.ios.api"
if [[ "$mode" != --products ]]; then
  output="$PWD/build/public-api"
  derived="$output/DerivedData"
  products="$derived/Build/Products/Release-iphoneos"
  mkdir -p "$output"
  WALLET_SDK_BRIDGE_FIXTURES=0 WALLET_SDK_PHYSICAL_FIXTURES=0 xcrun xcodebuild \
    -scheme WalletSDK -configuration Release -destination 'generic/platform=iOS' \
    -derivedDataPath "$derived" -onlyUsePackageVersionsFromResolvedFile ARCHS=arm64 CODE_SIGNING_ALLOWED=NO -quiet build
fi
xcrun swift-synthesize-interface -module-name WalletSDK \
  -target "arm64-apple-ios$(xcrun --sdk iphoneos --show-sdk-version)" \
  -sdk "$(xcrun --sdk iphoneos --show-sdk-path)" -I "$products" -F "$products" \
  -module-cache-path "$output/module-cache" -o "$output/WalletSDK.swift"

# SwiftPM's resource accessor adds three scoped imports to the standard package.
# Both products already import Foundation. Keep the public declarations and availability attributes.
sed -E '/^[[:space:]]*\/\/\//d; /^[[:space:]]*$/d; /^import (class Foundation\.(Bundle|ProcessInfo)|struct Foundation\.URL)$/d' \
  "$output/WalletSDK.swift" > "$output/WalletSDK.ios.api"
if [[ "$mode" == --update ]]; then
  mkdir -p api
  cp "$output/WalletSDK.ios.api" "$baseline"
elif ! diff -u "$baseline" "$output/WalletSDK.ios.api"; then
  echo 'Review the change to the public iOS interface. For an intentional change, rerun with --update.' >&2
  exit 1
else
  echo "Public arm64 iOS WalletSDK interface matches $baseline."
fi
