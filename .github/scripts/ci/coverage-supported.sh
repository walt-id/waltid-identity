#!/usr/bin/env bash
# Succeeds when the checked-out revisions can measure coverage. Run it from the unified-build root:
#
#   if bash waltid-identity/.github/scripts/ci/coverage-supported.sh; then ... fi
#
# The workflows check out each repository separately and fall back to main, so either side can predate
# coverage. An Identity checkout without this script fails the call, which also means "not supported".
set -euo pipefail

identity="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"

unsupported() {
  echo "Coverage is off: $1"
  exit 1
}

grep -qs 'waltid\.coverage' build.gradle.kts ||
  unsupported "this unified-build revision does not apply waltid.coverage."
for file in build-logic/src/main/kotlin/waltid.coverage.gradle.kts .github/actions/coverage-report/action.yml; do
  [[ -f "$identity/$file" ]] || unsupported "this Identity revision has no $file."
done
