#!/usr/bin/env bash
set -euo pipefail

mode="${1:---check}"
if [[ $# -gt 1 || ( "$mode" != --check && "$mode" != --update ) ]]; then
  echo "Usage: $0 [--check|--update]" >&2
  exit 2
fi

source "$(dirname "$0")/build-ios-public-module.sh"
for module in "${modules[@]}"; do
  baseline="api/$module.ios.api"
  xcrun swift-synthesize-interface -module-name "$module" "${swift_args[@]}" -o "$output/$module.swift"

  # DocC checks the documentation. Keep declarations and availability attributes here.
  sed -E '/^[[:space:]]*\/\/\//d; /^[[:space:]]*$/d' "$output/$module.swift" > "$output/$module.ios.api"
  if [[ "$mode" == --update ]]; then
    mkdir -p api
    cp "$output/$module.ios.api" "$baseline"
  elif ! diff -u "$baseline" "$output/$module.ios.api"; then
    echo 'Review the change to the public iOS interface. For an intentional change, rerun with --update.' >&2
    exit 1
  fi
done
