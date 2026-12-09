#!/usr/bin/env bash
set -euo pipefail

if [[ $# != 2 || ! $2 =~ ^emulator-[0-9]+$ ]]; then
    echo "Usage: $0 ANDROID_CHECK_OUTPUT DISPOSABLE_EMULATOR_SERIAL" >&2
    exit 2
fi
here=$(cd "$(dirname "$0")" && pwd)
cd "$1"
serial=$2
app=example.wallet.alpha
device() { adb -s "$serial" "$@"; }
if [[ $(device shell getprop ro.kernel.qemu) != 1 || $(device shell getprop sys.boot_completed) != 1 ]]; then
    echo "Select a booted, disposable emulator" >&2
    exit 1
fi
packages=$(device shell pm list packages "$app")
if grep -Fxq "package:$app" <<<"$packages"; then
    echo "Use a fresh emulator without $app" >&2
    exit 1
fi

for variant in debug release; do
    apk=(project/build/outputs/apk/"$variant"/*-"$variant".apk)
    if [[ ! -s "$variant-runtime.txt" || ${#apk[@]} != 1 || ! -f ${apk[0]} ]]; then
        echo "Missing or ambiguous $variant build. Run check.sh android first." >&2
        exit 1
    fi
done

logs=$(mktemp -d "$PWD/journey.XXXXXX")
echo "Writing evidence to $logs"
node "$here/peer.mjs" >"$logs/peer.log" 2>&1 &
peer=$!
forwarded=false
installed=false
cleanup() {
    kill "$peer" 2>/dev/null || true
    if $forwarded; then device reverse --remove tcp:39348; fi
    if $installed; then device uninstall "$app"; fi
}
trap cleanup EXIT
for _ in {1..50}; do
    kill -0 "$peer"
    if grep -q '^ready$' "$logs/peer.log"; then break; fi
    sleep 0.1
done
grep -q '^ready$' "$logs/peer.log"
device reverse --no-rebind tcp:39348 tcp:39348
forwarded=true

run_step() {
    local account=$1 step=$2 line
    device shell am force-stop "$app"
    [[ -z $(device shell pidof "$app" || true) ]]
    device shell am start -W -n "$app/example.wallet.Smoke" --es account "$account" --es step "$step" >/dev/null
    for _ in {1..70}; do
        kill -0 "$peer"
        line=$(device logcat -d -s WalletAlpha:I | grep -F "$account $step" | tail -1 || true)
        if [[ -n $line ]]; then
            echo "$line"
            [[ $line == *"PASS $account $step" ]]
            return
        fi
        sleep 1
    done
    echo "Timed out at $step" >&2
    return 1
}

run_flow() {
    local account step
    account="w$variant$(date +%s)$RANDOM"
    for step in "$@"; do run_step "$account" "$step"; done
}

{
    echo "$serial API $(device shell getprop ro.build.version.sdk) $(device shell getprop ro.product.cpu.abi)"
    for variant in debug release; do
        apk=(project/build/outputs/apk/"$variant"/*-"$variant".apk)
        shasum -a 256 "${apk[0]}"
        device install -r "${apk[0]}"
        installed=true
        run_flow offer wrong accept dismiss refuse share
        run_flow authorize complete share
        run_flow partial lose reconcile
    done
} > >(tee "$logs/app.log") 2>&1
