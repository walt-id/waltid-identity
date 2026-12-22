#!/usr/bin/env bash
set -euo pipefail

usage() {
    echo "Usage: $0 android|kmp|demo STAGED_REPOSITORY VERSION NEW_OUTPUT_DIR [--public]" >&2
    exit 2
}
[[ $# == 4 || ( $# == 5 && $5 == --public ) ]] || usage
[[ $3 =~ ^[0-9][A-Za-z0-9._-]*$ ]] || usage
case "$1" in android|kmp|demo) ;; *) usage ;; esac

here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/../../.." && pwd)
export WALLET_STAGE
WALLET_STAGE=$(cd "$2" && pwd)
export WALLET_VERSION=$3
test -f "$WALLET_STAGE/id/walt/protocols/waltid-openid4vc-wallet-mobile/$3/waltid-openid4vc-wallet-mobile-$3.module" ||
    { echo "Missing mobile SDK $3 in $WALLET_STAGE" >&2; exit 1; }
revision=$(git -C "$root" rev-parse HEAD)
mkdir "$4"
export WALLET_REPORT
WALLET_REPORT=$(cd "$4" && pwd)
python3 "$here/../maven.py" consumer "$WALLET_STAGE/.." --version "$3" --revision "$revision" \
    > "$WALLET_REPORT/snapshot.json"
export WALLET_SOURCE="${5:-local}"
unset GRADLE_RO_DEP_CACHE
export GRADLE_USER_HOME="$WALLET_REPORT/gradle"
export JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS:-} -XX:ActiveProcessorCount=2"

mkdir "$WALLET_REPORT/project"
cd "$WALLET_REPORT/project"
if [[ $1 == demo ]]; then
    git -C "$root" archive "$revision" | tar -xf -
    app=:waltid-applications:waltid-wallet-demo-compose:androidApp
    tasks=(-PenableAndroidBuild=true -PenableIosBuild=false "-Pversion=$3"
        "$app:assemblePreviewDebug" "$app:assemblePreviewDebugAndroidTest"
        "$app:assemblePreviewRelease" "$app:checkWalletRuntime")
else
    mkdir gradle
    cp "$root/gradle/libs.versions.toml" gradle/
    cp "$here/settings.gradle.kts" "$here/$1/build.gradle.kts" .
    printf 'android.useAndroidX=true\nsdkVersion=%s\n' "$3" >gradle.properties
    if [[ $1 == android ]]; then
        cp -R "$here/android/src" .
        tasks=(assembleDebug assembleRelease checkWalletRuntime)
    else
        mkdir -p src/commonMain/kotlin
        cp "$root/waltid-libraries/protocols/waltid-openid4vc-wallet-mobile/src/commonTest/kotlin/examples/AccountScreen.kt" src/commonMain/kotlin/
        tasks=(compileAndroidMain compileKotlinIosArm64 compileKotlinIosSimulatorArm64
            linkReleaseFrameworkIosArm64 linkReleaseFrameworkIosSimulatorArm64)
    fi
fi

{
    echo "Identity $revision"
    echo "$1 $WALLET_VERSION $WALLET_SOURCE compared with $WALLET_STAGE"
    "$root/gradlew" --no-daemon --no-configuration-cache --no-build-cache --max-workers=2 --console=plain \
        -Dorg.gradle.jvmargs=-Xmx6g -Dmaven.repo.local="$WALLET_REPORT/empty-m2" \
        -I "$here/runtime.gradle" "${tasks[@]}"
} 2>&1 | tee "$WALLET_REPORT/build.log"
