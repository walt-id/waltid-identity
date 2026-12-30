import contextlib
import io
import json
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import coverage_report  # noqa: E402

REPORT = """<?xml version="1.0" encoding="UTF-8"?>
<report name="Kover">
  <package name="id/walt/sample">
    <sourcefile name="Greeter.kt">
      <line nr="3" mi="0" ci="2" mb="0" cb="0"/>
      <line nr="4" mi="1" ci="0" mb="0" cb="0"/>
      <line nr="5" mi="0" ci="1" mb="0" cb="0"/>
      <counter type="LINE" missed="1" covered="2"/>
    </sourcefile>
    <sourcefile name="Shared.kt">
      <line nr="3" mi="1" ci="0" mb="0" cb="0"/>
      <counter type="LINE" missed="1" covered="0"/>
    </sourcefile>
  </package>
  <package name="id/walt/other">
    <sourcefile name="Other.kt">
      <line nr="2" mi="0" ci="1" mb="0" cb="0"/>
      <counter type="LINE" missed="0" covered="1"/>
    </sourcefile>
  </package>
  <counter type="LINE" missed="2" covered="3"/>
</report>
"""

DIFF = """diff --git a/lib/src/main/kotlin/Greeter.kt b/lib/src/main/kotlin/Greeter.kt
--- a/lib/src/main/kotlin/Greeter.kt
+++ b/lib/src/main/kotlin/Greeter.kt
@@ -2,2 +2,4 @@ package id.walt.sample

+fun hello() = "hi"
+fun bye() = "bye"
 fun unchanged() = 1
@@ -9,0 +11,1 @@
+// not executable
diff --git a/lib/src/main/kotlin/Shared.kt b/lib/src/main/kotlin/Shared.kt
--- a/lib/src/main/kotlin/Shared.kt
+++ b/lib/src/main/kotlin/Shared.kt
@@ -2,0 +3,1 @@
+val x = 1
diff --git a/README.md b/README.md
--- a/README.md
+++ b/README.md
@@ -1,0 +1,1 @@
+text
diff --git a/lib/src/main/kotlin/Gone.kt b/lib/src/main/kotlin/Gone.kt
--- a/lib/src/main/kotlin/Gone.kt
+++ /dev/null
@@ -1,1 +0,0 @@
-package id.walt.sample
"""


def write(root: Path, relative: str, text: str) -> None:
    path = root / relative
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")


class CoverageReportTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        self.repo = self.root / "repo"
        write(self.repo, "lib/src/main/kotlin/Greeter.kt", "package id.walt.sample\n")
        write(self.repo, "lib/src/main/kotlin/Shared.kt", "package id.walt.sample\n")
        # Same package and name in another module: the report cannot tell them apart.
        write(self.repo, "other/src/jvmMain/kotlin/Shared.kt", "package id.walt.sample\n")
        write(self.repo, "other/src/commonMain/kotlin/id/walt/other/Other.kt", "package id.walt.other\n")
        # Test sources never appear in the report and must not cause collisions.
        write(self.repo, "lib/src/test/kotlin/Greeter.kt", "package id.walt.sample\n")
        write(self.repo, "lib/build/generated/Greeter.kt", "package id.walt.sample\n")
        (self.root / "report.xml").write_text(REPORT, encoding="utf-8")
        (self.root / "pr.diff").write_text(DIFF, encoding="utf-8")

    def tearDown(self):
        self.temp.cleanup()

    def run_report(self, *extra: str) -> tuple[str, dict]:
        markdown = self.root / "summary.md"
        summary = self.root / "summary.json"
        # Captured so that the fixture's ::warning:: lines do not annotate the CI run.
        with contextlib.redirect_stdout(io.StringIO()):
            coverage_report.main([
                "--report", str(self.root / "report.xml"),
                "--source-root", f"identity={self.repo}",
                "--changed-repo", "identity",
                "--diff", str(self.root / "pr.diff"),
                "--markdown-out", str(markdown),
                "--json-out", str(summary),
                *extra,
            ])
        return markdown.read_text(encoding="utf-8"), json.loads(summary.read_text(encoding="utf-8"))

    def test_parse_diff_keeps_added_lines_of_the_new_file(self):
        changed = coverage_report.parse_diff(DIFF)
        self.assertEqual(changed["lib/src/main/kotlin/Greeter.kt"], {3, 4, 11})
        self.assertNotIn("lib/src/main/kotlin/Gone.kt", changed)

    def test_changed_lines_count_only_measured_lines(self):
        markdown, summary = self.run_report()
        # Lines 3 (covered) and 4 (missed) are measured; line 11 is not in the report.
        self.assertEqual(summary["changedLines"], {"covered": 1, "missed": 1, "percent": 50.0})
        self.assertIn("**50.0%** of changed lines are covered (1 of 2)", markdown)
        self.assertIn("| `lib/src/main/kotlin/Greeter.kt` | 1/2 | 4 |", markdown)

    def test_ambiguous_files_are_reported_not_measured(self):
        markdown, _ = self.run_report()
        self.assertIn("same package and name: `lib/src/main/kotlin/Shared.kt`", markdown)

    def test_non_jvm_variants_do_not_hide_the_jvm_file(self):
        # An iOS actual with the same package and name is not in the report, so Greeter.kt stays measurable.
        ios = "lib/src/iosMain/kotlin/Greeter.kt"
        write(self.repo, ios, "package id.walt.sample\n")
        diff = DIFF + f"diff --git a/{ios} b/{ios}\n--- a/{ios}\n+++ b/{ios}\n@@ -2,0 +3,1 @@\n+fun hello() = 1\n"
        (self.root / "pr.diff").write_text(diff, encoding="utf-8")
        markdown, summary = self.run_report()
        self.assertEqual(summary["changedLines"], {"covered": 1, "missed": 1, "percent": 50.0})
        self.assertIn(f"Not in the report (not compiled for the JVM, or excluded): `{ios}`", markdown)

    def test_parse_diff_does_not_split_on_unicode_separators(self):
        diff = "+++ b/A.kt\n@@ -1,0 +1,2 @@\n+val a = \"x\u2028y\"\n+val b = 1\n"
        self.assertEqual(coverage_report.parse_diff(diff), {"A.kt": {1, 2}})

    def test_modules_and_repository_totals(self):
        _, summary = self.run_report()
        self.assertEqual(summary["repositories"]["identity"], {"covered": 3, "missed": 2, "percent": 60.0})
        modules = {(m["repository"], m["module"]): m["covered"] for m in summary["modules"]}
        self.assertEqual(modules[("identity", "lib")], 2)
        self.assertEqual(modules[("identity", "other")], 1)
        self.assertEqual(modules[("identity", "(several modules)")], 0)

    def test_warns_below_threshold_and_on_total_drop(self):
        baseline = self.root / "main.json"
        baseline.write_text(json.dumps({"repositories": {"identity": {"percent": 75.0}}}), encoding="utf-8")
        analysis = coverage_report.analyse(
            coverage_report.parse_report(self.root / "report.xml"),
            coverage_report.scan_sources("identity", self.repo),
            "identity",
            coverage_report.parse_diff(DIFF),
        )
        markdown, warnings = coverage_report.render(
            analysis, "identity", "ok", 70.0, json.loads(baseline.read_text(encoding="utf-8")))
        self.assertEqual(len(warnings), 2)
        self.assertIn("below the 70% target", warnings[0])
        self.assertIn("dropped from 75.0% on main to 60.0%", warnings[1])
        self.assertIn("| identity | 3/5 | 60.0% | 75.0% |", markdown)

    def test_without_a_diff_the_totals_are_still_reported(self):
        markdown = self.root / "summary.md"
        coverage_report.main([
            "--report", str(self.root / "report.xml"),
            "--source-root", f"identity={self.repo}",
            "--markdown-out", str(markdown),
        ])
        text = markdown.read_text(encoding="utf-8")
        self.assertIn("Not a pull request", text)
        self.assertIn("| identity | 3/5 | 60.0% | n/a |", text)

    def test_unusable_baselines_are_ignored(self):
        baseline = self.root / "main.json"
        for text in ("", "[]", "null", '{"repositories": null}', '{"repositories": {"identity": null}}',
                     '{"repositories": {"identity": {}}}', '{"repositories": {"identity": {"percent": "75"}}}'):
            with self.subTest(text):
                baseline.write_text(text, encoding="utf-8")
                markdown, _ = self.run_report("--baseline", str(baseline))
                self.assertIn("| identity | 3/5 | 60.0% | n/a |", markdown)
                (self.root / "summary.md").unlink()

    def test_unreadable_report_warns_and_writes_nothing(self):
        (self.root / "report.xml").write_text(REPORT[:200], encoding="utf-8")
        output = io.StringIO()
        with contextlib.redirect_stdout(output), contextlib.redirect_stderr(io.StringIO()):
            code = coverage_report.main([
                "--report", str(self.root / "report.xml"), "--source-root", f"identity={self.repo}",
                "--markdown-out", str(self.root / "summary.md"), "--json-out", str(self.root / "summary.json"),
            ])
        self.assertEqual(code, 0)
        self.assertIn("::warning title=Coverage::Coverage was not summarized", output.getvalue())
        self.assertFalse((self.root / "summary.md").exists())
        self.assertFalse((self.root / "summary.json").exists())

    def test_line_ranges(self):
        self.assertEqual(coverage_report.line_ranges([7, 1, 2, 3, 9, 10]), "1-3, 7, 9-10")


if __name__ == "__main__":
    unittest.main()
