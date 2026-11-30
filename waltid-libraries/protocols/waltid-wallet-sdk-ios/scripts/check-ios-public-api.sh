#!/usr/bin/env bash
set -euo pipefail

mode="${1:---check}"
if [[ $# -gt 1 || ( "$mode" != --check && "$mode" != --update ) ]]; then
  echo "Usage: $0 [--check|--update]" >&2
  exit 2
fi

cd "$(dirname "$0")/.."
output="$PWD/build/public-api"
derived="$output/DerivedData"
products="$derived/Build/Products/Release-iphoneos"
baseline="api/WalletSDK.ios.api"
mkdir -p "$output"

# Inspect the shipping Swift package with the release WalletCore dependency.
WALLET_SDK_BRIDGE_FIXTURES=0 WALLET_SDK_PHYSICAL_FIXTURES=0 xcrun xcodebuild \
  -scheme WalletSDK -configuration Release -destination 'generic/platform=iOS' \
  -derivedDataPath "$derived" -onlyUsePackageVersionsFromResolvedFile ARCHS=arm64 CODE_SIGNING_ALLOWED=NO -quiet build
xcrun swift-synthesize-interface -module-name WalletSDK \
  -target "arm64-apple-ios$(xcrun --sdk iphoneos --show-sdk-version)" \
  -sdk "$(xcrun --sdk iphoneos --show-sdk-path)" -I "$products" -F "$products" \
  -module-cache-path "$output/module-cache" -o "$output/WalletSDK.swift"

# DocC checks the documentation. Keep the declarations and availability attributes here.
sed -E '/^[[:space:]]*\/\/\//d; /^[[:space:]]*$/d' "$output/WalletSDK.swift" > "$output/WalletSDK.ios.api"
if [[ "$mode" == --update ]]; then
  mkdir -p api
  cp "$output/WalletSDK.ios.api" "$baseline"
elif ! diff -u "$baseline" "$output/WalletSDK.ios.api"; then
  echo 'Review the change to the public iOS interface. For an intentional change, rerun with --update.' >&2
  exit 1
fi
