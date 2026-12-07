#!/usr/bin/env bash
set -euo pipefail

mode="${1:---check}"
if [[ $# -gt 1 || ( "$mode" != --check && "$mode" != --update ) ]]; then
  echo "Usage: $0 [--check|--update]" >&2
  exit 2
fi

source "$(dirname "$0")/build-ios-public-module.sh"
baseline="api/WalletSDK.ios.api"
xcrun swift-synthesize-interface -module-name WalletSDK "${swift_args[@]}" -o "$output/WalletSDK.swift"

# DocC checks the documentation. Keep the declarations and availability attributes here.
sed -E '/^[[:space:]]*\/\/\//d; /^[[:space:]]*$/d' "$output/WalletSDK.swift" > "$output/WalletSDK.ios.api"
if [[ "$mode" == --update ]]; then
  mkdir -p api
  cp "$output/WalletSDK.ios.api" "$baseline"
elif ! diff -u "$baseline" "$output/WalletSDK.ios.api"; then
  echo 'Review the change to the public iOS interface. For an intentional change, rerun with --update.' >&2
  exit 1
fi
