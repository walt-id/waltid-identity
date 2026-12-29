"""Reconcile local HAIP issuer reports and retain the evidence for unfinished runs."""
import json
import sys
from pathlib import Path

OUTCOMES = ("passed", "failed", "blocked", "skipped", "warning", "review")


def summarize(directory):
    provenance = directory / "provenance.json"
    sources = []
    if provenance.exists():
        sources = ["## Source revisions", ""]
        for name, state in json.loads(provenance.read_text()).items():
            status = f"dirty, changes SHA-256 `{state['changesSha256']}`" if state["dirty"] else "clean"
            sources.append(f"* {name} `{state['commit']}` — {status}")
        sources.append("")
    rows = []
    issues = []
    coverage = []
    for fmt in ("sd_jwt_vc", "mdoc"):
        for flow in ("wallet_initiated", "issuer_initiated"):
            counts = dict.fromkeys(OUTCOMES, 0)
            inventories = 0
            for proof in ("jwt", "attestation"):
                file = directory / f"{fmt}-{flow}-{proof}.json"
                report = json.loads(file.read_text()) if file.exists() else {}
                if not report.get("planId"):
                    issues.append(f"* {fmt} / {flow} / {proof} — {report.get('error', 'Plan inventory unavailable')}")
                    continue
                inventories += 1
                for problem in report.get("coverageProblems", []):
                    coverage.append(f"* {fmt} / {flow} / [{proof}]({file.name}) — {problem}")
                for index, case in enumerate(report["cases"]):
                    verdict = case["outcome"]
                    counts[verdict] += 1
                    if verdict == "passed" and not case["findings"]:
                        continue
                    evidence = f"[{proof}, case {index + 1}]({file.name})"
                    issues.append(f"* {fmt} / {flow} / {case['module']} — {verdict}, {evidence}, "
                                  f"test `{case['testId'] or 'unstarted'}`")
                    if case.get("detail"):
                        issues.append(f"  * {case['detail']}")
                    if case.get("evidenceError"):
                        issues.append(f"  * Evidence unavailable — {case['evidenceError']}")
                    for finding in case["findings"]:
                        issues.append(f"  * {finding['level']} · {finding['condition']} · {finding['message']}")
            offered = str(sum(counts.values())) if inventories == 2 else f"unknown ({inventories}/2 plans)"
            rows.append("| " + " | ".join([fmt, flow, offered, *map(str, counts.values())]) + " |")
    table = ["| Format | Flow | Offered | Passed | Failed | Blocked | Skipped | Warning | Review |",
             "|---|---|---:|---:|---:|---:|---:|---:|---:|", *rows]
    if coverage:
        coverage = ["## Missing certification coverage", "", *coverage, ""]
    (directory / "summary.md").write_text("\n".join(["# Local HAIP issuer conformance evidence", "",
        "Counts use one outcome per suite-offered module and variant in each proof plan. "
        "Log findings are listed separately below.", "", *table, "", *coverage, *sources, "## Module evidence", "", *issues, ""]))


if __name__ == "__main__":
    summarize(Path(sys.argv[1]))
