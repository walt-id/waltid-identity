#!/usr/bin/env bash
# Run in the release export that produced WalletCore.zip and the Dokka output.
set -euo pipefail

version=${1:?version}
out=${2:?absolute output directory}
[[ "$out" == /* && "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+-alpha[0-9]+$ ]]
sdk=waltid-libraries/protocols/waltid-wallet-sdk-ios
dokka=waltid-libraries/protocols/build/dokka/html
sites=$(mktemp -d /tmp/wallet-references.XXXXXX)
trap 'rm -rf "$sites"' EXIT
python3 docs/mobile-sdk-api/prepare-kotlin.py "$dokka"
mkdir -p "$sites/html/$version" "$sites/ios-html"
cp -R "$dokka" "$sites/html/$version/wallet-mobile"
WALLET_DOCS_IOS_MINIMUM=18.5 "$sdk/scripts/generate-docc.sh"
xcrun docc process-archive transform-for-static-hosting \
    "$sdk/build/docc/WalletSDK.doccarchive" --hosting-base-path "$version" \
    --output-path "$sites/ios-html/$version"
python3 scripts/mobile-wallet/references.py "$sites" "$version"
COPYFILE_DISABLE=1 tar -czf "$out/WalletSDK-$version-static-sites.tar.gz" -C "$sites" html ios-html
