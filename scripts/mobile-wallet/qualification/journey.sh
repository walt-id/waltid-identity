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
        # A failed or skipped test can still finish with runner code -1.
        # Network failures can lack a Kotlin frame. Keep only known exception names
        # and source locations, never the message, offer or UI text.
        device shell am instrument -w -r -e class "$test" \
            id.walt.wallet.compose.test.test/androidx.test.runner.AndroidJUnitRunner |
            tr -d '\r' | awk '
                /^INSTRUMENTATION_STATUS_CODE: -?[0-9]+$/ { print; if ($2 <= 0) { tests++; status = $2 } }
                /^INSTRUMENTATION_CODE: -?[0-9]+$/ { print; runs++; result = $2 }
                /^INSTRUMENTATION_STATUS: stack=java\.net\.(UnknownHostException|ConnectException|SocketException|SocketTimeoutException)(:|$)/ {
                    split($2, cause, ":"); print cause[1]
                }
                /^[[:space:]]*at id\.walt\.[[:alnum:]_.$-]+\([[:alnum:]_]+\.kt:[0-9]+\)$/ { print }
                END { exit !(tests == 1 && status == 0 && runs == 1 && result == -1) }
            '
        ;;
    *) exit 2 ;;
esac
