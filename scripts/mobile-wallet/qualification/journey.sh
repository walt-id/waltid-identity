#!/usr/bin/env bash
set -euo pipefail

# Use a fresh, disposable emulator for each job.
target=$1
project=$2/project
serial=$3
[[ $serial == emulator-* ]]
device() { adb -s "$serial" "$@"; }

case "$target" in
    android)
        device install "$project"/build/outputs/apk/release/*.apk
        device shell am instrument -w example.wallet.alpha/example.wallet.Smoke |
            tr -d '\r' | grep -Fx 'INSTRUMENTATION_CODE: -1'
        ;;
    demo)
        apk="$project/waltid-applications/waltid-wallet-demo-compose/androidApp/build/outputs/apk"
        device install "$apk"/preview/debug/*.apk
        device install "$apk"/androidTest/preview/debug/*.apk
        test=id.walt.walletdemo.compose.android.PublicDemoBackendE2ETest#receiveAndPresentAgainstPublicDemoIssuer2Verifier2
        result=$(device shell am instrument -w -r -e class "$test" \
            id.walt.wallet.compose.test.test/androidx.test.runner.AndroidJUnitRunner |
            tr -d '\r' | grep -E '^INSTRUMENTATION_(STATUS_CODE|CODE):')
        echo "$result"
        grep -Fxq 'INSTRUMENTATION_STATUS_CODE: 0' <<< "$result"
        grep -Fxq 'INSTRUMENTATION_CODE: -1' <<< "$result"
        ;;
    *) exit 2 ;;
esac
