#!/usr/bin/env bash
# Collects the inputs of coverage_report.py: the pull request diff and the summary of main.
# Called by the coverage-report action, from the unified-build root. Problems become warnings,
# because reporting must not change the result of the build.
#
# Sets the step output `publish=true` only when the summary succeeded and may be uploaded.
set -uo pipefail

out="$RUNNER_TEMP/coverage"
rm -rf "$out"
mkdir -p "$out"

case "$CHANGED_REPO" in
  identity) checkout=waltid-identity ;;
  enterprise) checkout=waltid-identity-enterprise ;;
  license) checkout=waltid-identity-enterprise-license ;;
  *) echo "::warning title=Coverage::Unknown repository '$CHANGED_REPO'; coverage was not summarized."; exit 0 ;;
esac

args=(--report "$REPORT" --changed-repo "$CHANGED_REPO" --threshold "$THRESHOLD"
  --source-root identity=waltid-identity
  --source-root enterprise=waltid-identity-enterprise
  --source-root license=waltid-identity-enterprise-license
  --json-out "$out/coverage-summary.json" --markdown-out "$GITHUB_STEP_SUMMARY")

# Identity is public: its summary and artifacts must not describe the private repositories.
if [[ "$CHANGED_REPO" == identity ]]; then
  args+=(--only-repo identity)
fi

if [[ -n "${PR_HEAD_SHA:-}" ]]; then
  # The event's commits, not the pull request's current state: a rerun builds an older revision, and
  # a push during the build moves the pull request on. The report only fits the revision it ran on.
  built="$(git -C "$checkout" rev-parse HEAD 2>/dev/null)"
  if [[ "$built" != "$PR_HEAD_SHA" ]]; then
    args+=(--diff-unavailable "The build used ${built:0:9} instead of the pull request commit ${PR_HEAD_SHA:0:9}, so changed lines were not measured.")
  # Three dots: the diff against the merge base. The API refuses very large diffs.
  elif gh api -H "Accept: application/vnd.github.diff" \
      "repos/$GITHUB_REPOSITORY/compare/$PR_BASE_SHA...$PR_HEAD_SHA" > "$out/pr.diff"; then
    args+=(--diff "$out/pr.diff")
  else
    args+=(--diff-unavailable "GitHub did not return the pull request diff, so changed lines were not measured.")
  fi

  if [[ "$COMPARE_WITH_MAIN" == true ]]; then
    # Newest first. Pull request runs upload the same artifact, so main's may not be on the first
    # page. A fork's branch can also be called main; only this repository's own runs count.
    run_id=""
    for page in 1 2 3 4 5; do
      found="$(gh api "repos/$GITHUB_REPOSITORY/actions/artifacts?name=coverage-summary&per_page=100&page=$page" \
        --jq '"\(.artifacts | length) \([.artifacts[] | select((.expired | not) and .workflow_run.head_branch == "main"
          and .workflow_run.head_repository_id == .workflow_run.repository_id)][0].workflow_run.id // "")"')" || break
      run_id="${found#* }"
      if [[ -n "$run_id" || "${found%% *}" -lt 100 ]]; then break; fi
    done
    if [[ -n "$run_id" ]] && gh run download "$run_id" --repo "$GITHUB_REPOSITORY" \
        --name coverage-summary --dir "$out/main"; then
      args+=(--baseline "$out/main/coverage-summary.json")
    else
      echo "No coverage summary from main was found."
    fi
  fi
fi

python3 "$(dirname "${BASH_SOURCE[0]}")/coverage_report.py" "${args[@]}" ||
  echo "::warning title=Coverage::Coverage was not summarized."
if [[ -s "$out/coverage-summary.json" ]]; then
  echo "publish=true" >> "$GITHUB_OUTPUT"
fi
exit 0
