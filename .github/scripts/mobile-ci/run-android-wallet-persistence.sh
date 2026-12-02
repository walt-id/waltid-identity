#!/usr/bin/env bash
# Qualify the two shipped Maven products on the wallet-mobile emulator.
set -euo pipefail
output="${1:?Supply an empty output directory}"
mkdir -p "$output"
output="$(cd "$output" && pwd)"
repo="$(cd "$(dirname "$0")/../../.." && pwd)"
qa="$repo/waltid-applications/mobile-e2e-fixtures/persistence"
python="${MIGRATION_PYTHON:-python3}"
serial="${ANDROID_SERIAL:-$(adb get-serialno)}"
[[ "$serial" == emulator-* ]] || { echo "Select a disposable Android emulator" >&2; exit 1; }

"$python" "$qa/stage-android.py" "$output/maven"
gradle="$(cat "$output/maven/gradle-executable.txt")"
version="$(cat "$output/maven/wallet-version.txt")"
jar="$output/bundletool-all-1.18.3.jar"
curl --fail --location --silent --show-error --retry 2 -o "$jar" \
  https://github.com/google/bundletool/releases/download/1.18.3/bundletool-all-1.18.3.jar
printf '%s  %s\n' a099cfa1543f55593bc2ed16a70a7c67fe54b1747bb7301f37fdfd6d91028e29 "$jar" | shasum -a 256 -c
bundletool="$output/bundletool-classpath.txt"
printf '%s\n' "$jar" > "$bundletool"
failed=()
for mode in host builtin; do
  product="$output/$mode"
  if ! "$python" "$qa/release-android.py" "$mode" --repository "$output/maven" --output "$product" \
    --version "$version" --gradle "$gradle" --bundletool-classpath "$bundletool" \
    --aapt2 "${ANDROID_HOME:?}/build-tools/37.0.0/aapt2"; then
    failed+=("$mode packaging")
    continue
  fi
  if ! "$python" "$qa/../migration/with-issuer.py" --port 18760 --serial "$serial" -- \
    "$python" "$qa/exercise-android.py" --apks "$product/delivered.apks" \
    --bundletool-classpath "$bundletool" --device "$serial" --output "$product/journey.json"; then
    failed+=("$mode journey")
  fi
done
if ((${#failed[@]})); then
  printf 'Failed wallet release check: %s\n' "${failed[@]}" >&2
  exit 1
fi
