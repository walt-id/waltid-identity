#!/usr/bin/env bash
# Run only against an exact, clean export. No publication credentials are needed.
set -euo pipefail

version=${1:?alpha version}
revision=${2:?reviewed Identity SHA}
out=${3:?new absolute output directory}
repository=${4:?SwiftPM repository}
[[ "$out" == /* && ! -e "$out" && "$revision" =~ ^[0-9a-f]{40}$ ]]
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+-alpha[0-9]+$ ]]
[[ "$repository" == walt-id/waltid-wallet-sdk-ios ]]
[[ "$(git rev-parse HEAD)" == "$revision" ]]
work=$(mktemp -d /tmp/wallet-swift.XXXXXX)
trap 'rm -rf "$work"' EXIT
mkdir "$work/identity" "$work/home" "$work/tmp"
git archive "$revision" | tar -xf - -C "$work/identity"
cd "$work/identity"
export HOME="$work/home" TMPDIR="$work/tmp"
export GRADLE_USER_HOME="$HOME/.gradle" KONAN_DATA_DIR="$HOME/.konan"
export JAVA_TOOL_OPTIONS="-Duser.home=$HOME -Djava.io.tmpdir=$TMPDIR -XX:ActiveProcessorCount=2"
export WALLET_SDK_PHYSICAL_FIXTURES=0 WALLET_SDK_BRIDGE_FIXTURES=0
./gradlew --no-daemon --no-build-cache --no-configuration-cache --max-workers=1 \
    -PenableIosBuild=true -PenableAndroidBuild=true "-Pversion=$version" \
    :waltid-libraries:protocols:waltid-openid4vc-wallet-mobile:assembleWalletCoreReleaseXCFramework \
    :waltid-libraries:protocols:dokkaGeneratePublicationHtml
python3 scripts/mobile-wallet/swift_package.py --version "$version" --revision "$revision" \
    --repository "$repository" --output "$out"
bash scripts/mobile-wallet/references.sh "$version" "$out"
bash scripts/mobile-wallet/qualification/swift.sh "$out" "$work/waltid-wallet-sdk-ios" "$repository"
