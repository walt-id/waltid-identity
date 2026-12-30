#!/usr/bin/env python3
"""Summarize a merged Kover XML report for a pull request.

The report is the JaCoCo-format XML written by the root `koverXmlReport` task (see the
`waltid.coverage` convention). This script prints Markdown for the job summary with:

  * line coverage of the lines a pull request adds or changes, against a threshold,
  * total line coverage of each repository, compared with a baseline from main when one is given,
  * line coverage per Gradle module.

Kover reports classes by package and source file name, not by path. Source files are matched to
report entries through their `package` declaration, so every source root that took part in the
build is scanned. Lines that the report does not list (comments, declarations, code for non-JVM
targets) are not counted.

It never fails the build: not for low coverage, and not when the summary itself cannot be made.
It prints GitHub `::warning::` annotations instead. Outputs are written only once everything is
computed, so --json-out exists only if the summary succeeded.

--only-repo NAME is for public repositories. It refuses to write anything when the report contains
classes of another scanned repository.

Usage:
    coverage_report.py --report build/reports/kover/report.xml \\
        --source-root identity=waltid-identity --source-root enterprise=waltid-identity-enterprise \\
        --changed-repo identity --diff pr.diff --threshold 70 \\
        --baseline main/coverage-summary.json --json-out coverage-summary.json --markdown-out summary.md
"""

from __future__ import annotations

import argparse
import json
import os
import re
import sys
import traceback
import xml.etree.ElementTree as ET
from dataclasses import dataclass, field
from pathlib import Path

SOURCE_SUFFIXES = (".kt", ".java")
SKIPPED_DIRS = {"build", ".gradle", ".git", ".kotlin", "node_modules", ".idea"}
PACKAGE_RE = re.compile(r"^\s*package\s+([\w.`]+)", re.MULTILINE)
HUNK_RE = re.compile(r"^@@ -\d+(?:,\d+)? \+(\d+)(?:,(\d+))? @@")
# Source sets that never compile for the JVM. They cannot appear in the report.
NON_JVM_SOURCE_SET_RE = re.compile(r"^(js|wasm|web|native|apple|ios|macos|tvos|watchos|linux|mingw)(?![a-z])")
MAX_LISTED_FILES = 25


@dataclass
class LineCounter:
    covered: int = 0
    missed: int = 0

    @property
    def total(self) -> int:
        return self.covered + self.missed

    def add(self, other: "LineCounter") -> None:
        self.covered += other.covered
        self.missed += other.missed

    def percent(self) -> float | None:
        return None if self.total == 0 else 100.0 * self.covered / self.total


@dataclass
class ReportFile:
    """Coverage of one package/file entry in the Kover report."""

    lines: dict[int, bool] = field(default_factory=dict)  # line number -> covered
    counter: LineCounter = field(default_factory=LineCounter)


@dataclass
class SourceFile:
    repo: str
    path: str  # relative to the repository root
    module: str  # module directory relative to the repository root
    jvm: bool = True  # False for source sets such as jsMain and iosMain


def parse_report(path: Path) -> dict[str, ReportFile]:
    """Maps "package/dir/File.kt" to its line coverage."""
    files: dict[str, ReportFile] = {}
    root = ET.parse(path).getroot()
    for package in root.iter("package"):
        package_dir = package.get("name", "")
        for source in package.iter("sourcefile"):
            key = f"{package_dir}/{source.get('name')}" if package_dir else source.get("name", "")
            entry = files.setdefault(key, ReportFile())
            for line in source.iter("line"):
                number = int(line.get("nr", "0"))
                covered = int(line.get("ci", "0")) > 0
                entry.lines[number] = entry.lines.get(number, False) or covered
            for counter in source.findall("counter"):
                if counter.get("type") == "LINE":
                    entry.counter.add(LineCounter(int(counter.get("covered", "0")), int(counter.get("missed", "0"))))
    return files


def read_package(path: Path) -> str:
    try:
        head = path.read_text(encoding="utf-8", errors="replace")[:20000]
    except OSError:
        return ""
    match = PACKAGE_RE.search(head)
    return match.group(1).replace("`", "") if match else ""


def is_test_source_set(source_set: str) -> bool:
    return "test" in source_set.lower()


def report_key(path: Path, package: str) -> str:
    return f"{package.replace('.', '/')}/{path.name}" if package else path.name


def scan_sources(repo: str, root: Path) -> dict[str, list[SourceFile]]:
    """Maps report keys to the production source files with that package and name."""
    sources: dict[str, list[SourceFile]] = {}
    for directory, subdirs, names in os.walk(root):
        subdirs[:] = [d for d in subdirs if d not in SKIPPED_DIRS and not d.startswith(".")]
        for name in names:
            if not name.endswith(SOURCE_SUFFIXES):
                continue
            path = Path(directory, name)
            relative = path.relative_to(root).as_posix()
            module, separator, rest = relative.rpartition("/src/")
            if not separator and relative.startswith("src/"):
                module, rest = "", relative[len("src/"):]
            elif not separator:
                continue
            source_set = rest.split("/", 1)[0]
            if is_test_source_set(source_set):
                continue
            key = report_key(path, read_package(path))
            sources.setdefault(key, []).append(
                SourceFile(repo, relative, module or ".", jvm=not NON_JVM_SOURCE_SET_RE.match(source_set)))
    return sources


def parse_diff(text: str) -> dict[str, set[int]]:
    """Maps each file of a unified diff to the line numbers it adds or changes."""
    changed: dict[str, set[int]] = {}
    current: set[int] | None = None
    new_line = 0
    # Not splitlines(): it also splits on form feeds and Unicode separators, which would shift line numbers.
    for line in text.split("\n"):
        if line.startswith("+++ "):
            target = line[4:].strip()
            if target == "/dev/null":
                current = None
            else:
                current = changed.setdefault(target[2:] if target.startswith("b/") else target, set())
            continue
        if line.startswith("--- ") or line.startswith("diff --git"):
            continue
        hunk = HUNK_RE.match(line)
        if hunk:
            new_line = int(hunk.group(1))
            continue
        if current is None:
            continue
        if line.startswith("+"):
            current.add(new_line)
            new_line += 1
        elif line.startswith(" ") or line == "":
            # An empty line is a context line whose leading space was stripped in transit.
            new_line += 1
        # Removed lines and "\ No newline at end of file" do not advance the new file.
    return {path: lines for path, lines in changed.items() if lines}


def line_ranges(numbers: list[int]) -> str:
    spans: list[list[int]] = []
    for number in sorted(numbers):
        if spans and number == spans[-1][1] + 1:
            spans[-1][1] = number
        else:
            spans.append([number, number])
    return ", ".join(str(start) if start == end else f"{start}-{end}" for start, end in spans)


def format_percent(value: float | None) -> str:
    return "n/a" if value is None else f"{value:.1f}%"


@dataclass
class ChangedFile:
    path: str
    covered: list[int]
    missed: list[int]


@dataclass
class Analysis:
    repo_totals: dict[str, LineCounter]
    modules: dict[tuple[str, str], LineCounter]
    changed: list[ChangedFile]
    changed_counter: LineCounter
    ambiguous: list[str]
    unmatched_changed: list[str]


def analyse(
    report: dict[str, ReportFile],
    sources: dict[str, list[SourceFile]],
    changed_repo: str | None,
    diff: dict[str, set[int]] | None,
) -> Analysis:
    repo_totals: dict[str, LineCounter] = {}
    modules: dict[tuple[str, str], LineCounter] = {}
    for key, entry in report.items():
        candidates = [candidate for candidate in sources.get(key, []) if candidate.jvm]
        repos = {candidate.repo for candidate in candidates}
        modules_for_key = {(candidate.repo, candidate.module) for candidate in candidates}
        if len(modules_for_key) == 1:
            (repo, module), = modules_for_key
        elif len(repos) == 1:
            repo, module = next(iter(repos)), "(several modules)"
        else:
            # Generated code or a file from a repository that was not scanned.
            repo, module = "(unmatched)", "(unmatched)"
        repo_totals.setdefault(repo, LineCounter()).add(entry.counter)
        modules.setdefault((repo, module), LineCounter()).add(entry.counter)

    changed: list[ChangedFile] = []
    changed_counter = LineCounter()
    ambiguous: list[str] = []
    unmatched_changed: list[str] = []
    if diff is not None and changed_repo is not None:
        by_path = {
            candidate.path: (key, candidate.jvm, sum(other.jvm for other in candidates))
            for key, candidates in sources.items()
            for candidate in candidates
            if candidate.repo == changed_repo
        }
        for path, lines in sorted(diff.items()):
            if not path.endswith(SOURCE_SUFFIXES) or path not in by_path:
                continue
            key, jvm, candidate_count = by_path[path]
            if not jvm:
                unmatched_changed.append(path)
                continue
            if candidate_count > 1:
                # Several source files share this package and name; the report merges them.
                ambiguous.append(path)
                continue
            entry = report.get(key)
            if entry is None:
                unmatched_changed.append(path)
                continue
            covered = [n for n in lines if entry.lines.get(n) is True]
            missed = [n for n in lines if entry.lines.get(n) is False]
            if covered or missed:
                changed.append(ChangedFile(path, sorted(covered), sorted(missed)))
                changed_counter.add(LineCounter(len(covered), len(missed)))
    return Analysis(repo_totals, modules, changed, changed_counter, ambiguous, unmatched_changed)


def render(
    analysis: Analysis,
    changed_repo: str | None,
    diff_state: str,
    threshold: float,
    baseline: dict | None,
) -> tuple[str, list[str]]:
    lines: list[str] = ["## Code coverage (Kover)", ""]
    warnings: list[str] = []

    lines += ["### Changed lines", ""]
    if diff_state != "ok":
        lines.append(f"_{diff_state}_")
    elif analysis.changed_counter.total == 0:
        lines.append("No changed line is executable JVM code measured by Kover.")
    else:
        percent = analysis.changed_counter.percent()
        status = "meets" if percent >= threshold else "is below"
        lines.append(
            f"**{format_percent(percent)}** of changed lines are covered "
            f"({analysis.changed_counter.covered} of {analysis.changed_counter.total}). "
            f"This {status} the {threshold:g}% target."
        )
        if percent < threshold:
            warnings.append(
                f"Changed-line coverage is {format_percent(percent)}, below the {threshold:g}% target."
            )
        files = sorted(analysis.changed, key=lambda f: (-len(f.missed), f.path))
        lines += ["", "| File | Covered | Uncovered lines |", "| --- | ---: | --- |"]
        for item in files[:MAX_LISTED_FILES]:
            total = len(item.covered) + len(item.missed)
            uncovered = line_ranges(item.missed) or "-"
            lines.append(f"| `{item.path}` | {len(item.covered)}/{total} | {uncovered} |")
        if len(files) > MAX_LISTED_FILES:
            lines.append(f"| _{len(files) - MAX_LISTED_FILES} more files_ | | |")
    if analysis.ambiguous:
        lines += ["", "Not measured, because another source file has the same package and name: "
                  + ", ".join(f"`{p}`" for p in analysis.ambiguous)]
    if analysis.unmatched_changed:
        lines += ["", "Not in the report (not compiled for the JVM, or excluded): "
                  + ", ".join(f"`{p}`" for p in analysis.unmatched_changed[:MAX_LISTED_FILES])]

    lines += ["", "### Total line coverage", "", "| Repository | Covered lines | Coverage | main |",
              "| --- | ---: | ---: | ---: |"]
    baseline_totals = (baseline or {}).get("repositories", {})
    for repo in sorted(analysis.repo_totals):
        counter = analysis.repo_totals[repo]
        main = baseline_totals.get(repo, {}).get("percent")
        lines.append(
            f"| {repo} | {counter.covered}/{counter.total} | {format_percent(counter.percent())} | "
            f"{format_percent(main)} |"
        )
        current = counter.percent()
        # Rounded to one decimal so that noise in the last digit does not warn.
        if repo == changed_repo and main is not None and current is not None and round(current, 1) < round(main, 1):
            warnings.append(
                f"Total line coverage of {repo} dropped from {format_percent(main)} on main to "
                f"{format_percent(current)}."
            )
    if baseline is None:
        lines += ["", "_No coverage summary from main was found, so totals are not compared._"]

    lines += ["", "<details><summary>Line coverage per module</summary>", "",
              "| Repository | Module | Covered lines | Coverage |", "| --- | --- | ---: | ---: |"]
    for (repo, module), counter in sorted(analysis.modules.items()):
        lines.append(f"| {repo} | `{module}` | {counter.covered}/{counter.total} | {format_percent(counter.percent())} |")
    lines += ["", "</details>", ""]
    return "\n".join(lines), warnings


def foreign_entries(report: dict[str, ReportFile], sources: dict[str, list[SourceFile]], repo: str) -> list[str]:
    """Report entries whose sources exist only in repositories other than `repo`."""
    return [
        key for key in report
        if (repos := {candidate.repo for candidate in sources.get(key, [])}) and repo not in repos
    ]


def read_baseline(path: Path) -> dict | None:
    """The summary of main, or None when it does not have the shape summary_json() writes."""
    try:
        baseline = json.loads(path.read_text(encoding="utf-8"))
        for counter in baseline["repositories"].values():
            percent = counter["percent"]
            if percent is not None and (isinstance(percent, bool) or not isinstance(percent, (int, float))):
                raise TypeError("percent is not a number")
        return baseline
    except (OSError, ValueError, KeyError, TypeError, AttributeError):
        print("::warning title=Coverage::Ignoring the coverage baseline from main, because it is not readable.")
        return None


def summary_json(analysis: Analysis) -> dict:
    def counter_json(counter: LineCounter) -> dict:
        percent = counter.percent()
        return {
            "covered": counter.covered,
            "missed": counter.missed,
            "percent": None if percent is None else round(percent, 2),
        }

    return {
        "repositories": {repo: counter_json(c) for repo, c in sorted(analysis.repo_totals.items())},
        "modules": [
            {"repository": repo, "module": module, **counter_json(c)}
            for (repo, module), c in sorted(analysis.modules.items())
        ],
        "changedLines": counter_json(analysis.changed_counter),
    }


def summarize(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--report", required=True, type=Path, help="Merged Kover XML report")
    parser.add_argument("--source-root", action="append", default=[], metavar="NAME=DIR",
                        help="Repository checkout to match report entries against; repeatable")
    parser.add_argument("--changed-repo", help="NAME of the --source-root the diff belongs to")
    parser.add_argument("--diff", type=Path, help="Unified diff of the pull request")
    parser.add_argument("--diff-unavailable", help="Reason shown when no diff could be fetched")
    parser.add_argument("--only-repo", help="Write nothing if the report has classes of another --source-root")
    parser.add_argument("--threshold", type=float, default=70.0, help="Changed-line coverage target, in percent")
    parser.add_argument("--baseline", type=Path, help="coverage-summary.json from main")
    parser.add_argument("--json-out", type=Path, help="Write this run's summary for later baselines")
    parser.add_argument("--markdown-out", type=Path, help="Append the Markdown summary here")
    args = parser.parse_args(argv)

    if not args.report.is_file():
        print(f"::warning::No Kover report at {args.report}; coverage was not summarized.")
        return 0

    sources: dict[str, list[SourceFile]] = {}
    for spec in args.source_root:
        name, separator, directory = spec.partition("=")
        if not separator:
            parser.error(f"--source-root needs NAME=DIR, got {spec!r}")
        root = Path(directory)
        if not root.is_dir():
            continue
        for key, files in scan_sources(name, root).items():
            sources.setdefault(key, []).extend(files)

    diff = None
    if args.diff_unavailable:
        diff_state = args.diff_unavailable
    elif args.diff is None:
        diff_state = "Not a pull request, so changed lines were not measured."
    elif not args.diff.is_file():
        diff_state = "The pull request diff could not be read, so changed lines were not measured."
    else:
        diff = parse_diff(args.diff.read_text(encoding="utf-8", errors="replace"))
        diff_state = "ok"

    baseline = read_baseline(args.baseline) if args.baseline else None

    report = parse_report(args.report)
    if args.only_repo:
        foreign = foreign_entries(report, sources, args.only_repo)
        if foreign:
            # Only the count: this log is public as well.
            print(f"::warning title=Coverage::The report has {len(foreign)} source files from outside "
                  f"{args.only_repo}, so nothing was published. Set -Pwaltid.coverage.report-root.")
            return 0

    analysis = analyse(report, sources, args.changed_repo, diff)
    markdown, warnings = render(analysis, args.changed_repo, diff_state, args.threshold, baseline)

    if args.markdown_out:
        with args.markdown_out.open("a", encoding="utf-8") as out:
            out.write(markdown + "\n")
    else:
        print(markdown)
    if args.json_out:
        args.json_out.write_text(json.dumps(summary_json(analysis), indent=2) + "\n", encoding="utf-8")
    for warning in warnings:
        print(f"::warning title=Coverage::{warning}")
    return 0


def main(argv: list[str] | None = None) -> int:
    try:
        return summarize(argv)
    except Exception as error:  # Reporting must not change the result of the build it describes.
        traceback.print_exc()
        print(f"::warning title=Coverage::Coverage was not summarized ({type(error).__name__}).")
        return 0


if __name__ == "__main__":
    sys.exit(main())
