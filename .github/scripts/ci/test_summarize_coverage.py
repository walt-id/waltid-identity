"""Runs the shell scripts around coverage_report.py against real checkouts and a stub `gh`."""

from __future__ import annotations

import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

CI = Path(__file__).resolve().parent
IDENTITY = CI.parents[2]

GH = """#!/usr/bin/env bash
echo "$*" >> "$GH_LOG"
case "$*" in
  *compare/*) if [[ -n "${GH_NO_DIFF:-}" ]]; then exit 1; fi; cat "$GH_DIFF" ;;
  *artifacts*) echo "0 " ;;
  *) exit 1 ;;
esac
"""


def package(name: str, file: str) -> str:
    return (f'<package name="{name}"><sourcefile name="{file}"><line nr="3" mi="0" ci="1" mb="0" cb="0"/>'
            f'<line nr="4" mi="1" ci="0" mb="0" cb="0"/><counter type="LINE" missed="1" covered="1"/>'
            f"</sourcefile></package>")


def write(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")


class SummarizeCoverageTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.heads = {}
        for repo, name in (("waltid-identity", "Public"), ("waltid-identity-enterprise", "Secret"),
                           ("waltid-identity-enterprise-license", "License")):
            write(self.root / repo / f"lib/src/main/kotlin/{name}.kt", f"package id.walt.{name.lower()}\n")
            self.git(repo, "init", "-q")
            self.heads[repo] = self.commit(repo)
        write(self.root / "bin/gh", GH)
        (self.root / "bin/gh").chmod(0o755)
        self.report(package("id/walt/public", "Public.kt"))
        self.diff("Public")

    def git(self, repo: str, *args: str) -> str:
        return subprocess.run(
            ["git", "-c", "user.name=t", "-c", "user.email=t@example.com", "-c", "commit.gpgsign=false", *args],
            cwd=self.root / repo, check=True, capture_output=True, text=True).stdout.strip()

    def commit(self, repo: str) -> str:
        self.git(repo, "add", "-A")
        self.git(repo, "commit", "-q", "--allow-empty", "-m", "c")
        return self.git(repo, "rev-parse", "HEAD")

    def report(self, *packages: str) -> None:
        write(self.root / "report.xml", f'<report name="Kover">{"".join(packages)}</report>')

    def diff(self, name: str, line: int = 3) -> None:
        path = f"lib/src/main/kotlin/{name}.kt"
        write(self.root / "pr.diff", f"--- a/{path}\n+++ b/{path}\n@@ -2,0 +{line},1 @@\n+x\n")

    def summarize(self, repo: str = "identity", head: str | None = None, **env: str):
        """Returns the job summary, the JSON summary or None, whether to upload, and the log."""
        checkout = {"identity": "waltid-identity", "enterprise": "waltid-identity-enterprise",
                    "license": "waltid-identity-enterprise-license"}[repo]
        for name in ("summary.md", "output", "gh.log"):
            write(self.root / name, "")
        result = subprocess.run(
            ["bash", str(CI / "summarize-coverage.sh")], cwd=self.root, capture_output=True, text=True,
            env={**os.environ, "PATH": f"{self.root / 'bin'}:{os.environ['PATH']}", "RUNNER_TEMP": str(self.root / "tmp"),
                 "GITHUB_STEP_SUMMARY": str(self.root / "summary.md"), "GITHUB_OUTPUT": str(self.root / "output"),
                 "GITHUB_REPOSITORY": "walt-id/fixture", "GH_LOG": str(self.root / "gh.log"),
                 "GH_DIFF": str(self.root / "pr.diff"), "CHANGED_REPO": repo, "COMPARE_WITH_MAIN": "true",
                 "THRESHOLD": "70", "REPORT": "report.xml", "PR_BASE_SHA": "b" * 40,
                 "PR_HEAD_SHA": self.heads[checkout] if head is None else head, **env})
        self.assertEqual(result.returncode, 0, result.stderr)
        summary = self.root / "tmp/coverage/coverage-summary.json"
        return ((self.root / "summary.md").read_text(encoding="utf-8"),
                json.loads(summary.read_text(encoding="utf-8")) if summary.exists() else None,
                "publish=true" in (self.root / "output").read_text(encoding="utf-8"),
                result.stdout)

    def test_changed_lines_use_the_commits_of_the_event(self):
        markdown, summary, publish, _ = self.summarize()
        self.assertIn("**100.0%** of changed lines are covered (1 of 1)", markdown)
        self.assertEqual(list(summary["repositories"]), ["identity"])
        self.assertTrue(publish)
        head = self.heads["waltid-identity"]
        self.assertIn(f"compare/{'b' * 40}...{head}", (self.root / "gh.log").read_text(encoding="utf-8"))

    def test_a_changed_pull_request_head_is_not_measured(self):
        built = self.heads["waltid-identity"]
        self.diff("Public", line=4)  # What the moved pull request would show: an uncovered line.
        markdown, summary, publish, _ = self.summarize(head="a" * 40)
        self.assertIn(f"The build used {built[:9]} instead of the pull request commit aaaaaaaaa", markdown)
        self.assertEqual(summary["changedLines"]["covered"] + summary["changedLines"]["missed"], 0)
        self.assertNotIn("compare/", (self.root / "gh.log").read_text(encoding="utf-8"))
        self.assertTrue(publish)

    def test_a_missing_diff_is_not_measured(self):
        markdown, _, publish, _ = self.summarize(GH_NO_DIFF="1")
        self.assertIn("GitHub did not return the pull request diff", markdown)
        self.assertTrue(publish)

    def test_private_code_blocks_all_public_output(self):
        self.report(package("id/walt/public", "Public.kt"), package("id/walt/secret", "Secret.kt"))
        markdown, summary, publish, log = self.summarize()
        self.assertEqual(markdown, "")
        self.assertIsNone(summary)
        self.assertFalse(publish)
        self.assertIn("::warning", log)
        self.assertNotIn("secret", log.lower())

    def test_private_repositories_may_report_every_repository(self):
        self.report(package("id/walt/public", "Public.kt"), package("id/walt/secret", "Secret.kt"))
        self.diff("Secret")
        markdown, summary, publish, _ = self.summarize("enterprise")
        self.assertIn("(1 of 1)", markdown)
        self.assertEqual(sorted(summary["repositories"]), ["enterprise", "identity"])
        self.assertTrue(publish)

    def test_pull_request_diff_without_a_comparison_with_main(self):
        self.report(package("id/walt/license", "License.kt"))
        self.diff("License", line=4)
        markdown, _, publish, log = self.summarize("license", COMPARE_WITH_MAIN="false")
        self.assertIn("**0.0%** of changed lines are covered (0 of 1)", markdown)
        self.assertIn("below the 70% target", log)
        self.assertNotIn("artifacts", (self.root / "gh.log").read_text(encoding="utf-8"))
        self.assertTrue(publish)

    def test_a_failed_summary_leaves_the_build_successful(self):
        write(self.root / "report.xml", "<report><package")
        markdown, summary, publish, log = self.summarize()
        self.assertEqual((markdown, summary, publish), ("", None, False))
        self.assertIn("::warning", log)

    def test_a_push_reports_totals_only(self):
        markdown, _, publish, _ = self.summarize(head="")
        self.assertIn("Not a pull request", markdown)
        self.assertTrue(publish)


class CoverageSupportedTest(unittest.TestCase):
    CONVENTION = "build-logic/src/main/kotlin/waltid.coverage.gradle.kts"
    ACTION = ".github/actions/coverage-report/action.yml"
    SCRIPT = ".github/scripts/ci/coverage-supported.sh"

    def supported(self, root_applies: bool = True, missing: tuple[str, ...] = ()) -> bool:
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            write(root / "build.gradle.kts", 'apply(plugin = "waltid.coverage")\n' if root_applies else "plugins {}\n")
            for file in (self.CONVENTION, self.ACTION, self.SCRIPT):
                if file not in missing:
                    write(root / "waltid-identity" / file, (IDENTITY / file).read_text(encoding="utf-8"))
            # The way the workflows call it.
            check = f"if bash waltid-identity/{self.SCRIPT}; then echo on; else echo off; fi"
            result = subprocess.run(["bash", "-eo", "pipefail", "-c", check], cwd=root, check=True,
                                    capture_output=True, text=True)
            return result.stdout.splitlines()[-1] == "on"

    def test_needs_support_in_both_checkouts(self):
        self.assertTrue(self.supported())
        self.assertFalse(self.supported(root_applies=False))

    def test_an_identity_checkout_that_predates_coverage(self):
        self.assertFalse(self.supported(missing=(self.CONVENTION, self.ACTION, self.SCRIPT)))
        self.assertFalse(self.supported(missing=(self.CONVENTION,)))
        self.assertFalse(self.supported(missing=(self.ACTION,)))


if __name__ == "__main__":
    unittest.main()
