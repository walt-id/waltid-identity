#!/usr/bin/env bash
set -euo pipefail

version=${1:?version}
commit=${2:?approved SwiftPM commit}
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+-alpha[0-9]+$ && "$commit" =~ ^[0-9a-f]{40}$ ]]
work=$(mktemp -d /tmp/wallet-resolve.XXXXXX)
trap 'rm -rf "$work"' EXIT
cd "$work"
mkdir -p Sources/Consumer
echo 'import WalletSDK' > Sources/Consumer/Consumer.swift
cat > Package.swift <<EOF
// swift-tools-version: 5.9
import PackageDescription
let package = Package(
    name: "Consumer",
    platforms: [.iOS("18.5")],
    dependencies: [.package(url: "https://github.com/walt-id/waltid-wallet-sdk-ios.git", exact: "$version")],
    targets: [.target(name: "Consumer", dependencies: [.product(name: "WalletSDK", package: "waltid-wallet-sdk-ios")])]
)
EOF
swift package --disable-dependency-cache --cache-path "$work/cache" resolve
jq -e --arg version "$version" --arg commit "$commit" \
    '.pins[] | select(.identity == "waltid-wallet-sdk-ios") |
        .state.version == $version and .state.revision == $commit' Package.resolved
