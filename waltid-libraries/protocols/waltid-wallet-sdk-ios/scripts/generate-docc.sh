#!/usr/bin/env bash
set -euo pipefail

scripts="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
archive="${1:-$scripts/../build/docc/WalletSDK.doccarchive}"
[[ "$archive" = /* ]] || archive="$PWD/$archive"

source "$scripts/build-ios-public-module.sh"
python3 "$scripts/wallet_docc.py" "$archive" "${modules[@]}" -- "${swift_args[@]}"
