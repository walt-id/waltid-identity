#!/usr/bin/env bash
set -euo pipefail

case "$VARIANT" in
  preview)
    package=id.walt.verifierdemo.compose.test
    app_id=1:548517295104:android:c2e7f23425837fc7e154e5 ;;
  production)
    package=id.walt.verifierdemo.compose
    app_id=1:548517295104:android:874bc341f48858b7e154e5 ;;
  *) exit 1 ;;
esac

tools="$ANDROID_HOME/build-tools/37.0.0"
apk=(waltid-identity/waltid-applications/waltid-verifier-demo-compose/androidApp/build/outputs/apk/release/*-unsigned.apk)
[[ ${#apk[@]} == 1 && -f "${apk[0]}" ]]
actual=$("$tools/aapt2" dump packagename "${apk[0]}")
[[ "$actual" == "$package" ]] || { echo "::error::Expected $package, got $actual"; exit 1; }

umask 077
key=$(mktemp "$RUNNER_TEMP/verifier.XXXXXXXX")
trap 'rm -f "$key"' EXIT
printf '%s' "${STORE:?Missing verifier keystore}" | base64 --decode > "$key"
dest="waltid-verifier-demo-compose-$VERSION.apk"
"$tools/apksigner" sign --ks "$key" --ks-type PKCS12 --ks-pass env:STORE_PASSWORD \
  --ks-key-alias verifier --out "$dest" "${apk[0]}"
"$tools/apksigner" verify "$dest"
echo "path=$dest" >> "$GITHUB_OUTPUT"
echo "app_id=$app_id" >> "$GITHUB_OUTPUT"
