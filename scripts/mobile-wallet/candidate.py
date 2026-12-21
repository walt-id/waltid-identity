#!/usr/bin/env python3
"""Bind a complete mobile candidate to the manual run that qualified it."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import sys

from check_paths import inputs
from maven import require, require_alpha, sha
from swift_package import DISTRIBUTION

WORKFLOW = ".github/workflows/mobile-wallet-release.yml"
RECORD = "candidate.json"


def require_commit(value):
    require(re.fullmatch("[0-9a-f]{40}", value), "Expected a full commit SHA")


def validate_dispatch(operation, version, revision, run, digest):
    if operation == "prepare":
        require_alpha(version)
        require_commit(revision)
        require(not run and not digest, "Prepare requires only an alpha version and a full reviewed Identity commit")
    else:
        require(operation == "publish" and not version and not revision and re.fullmatch("[1-9][0-9]*", run)
                and re.fullmatch("[0-9a-f]{64}", digest),
                "Publish requires only a successful candidate run ID and the approved SHA-256")


def file_digest(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def inventory(bundle):
    files = {path.relative_to(bundle).as_posix(): file_digest(path)
             for path in inputs(bundle) if path != bundle / RECORD}
    required = {"build.json", "inventory.sha256", "release-indexes.json", "LICENSE", "NOTICE.md",
                "apple/WalletCore.zip", "apple/package.bundle", "apple/package.json", "apple/candidate-tests.json",
                "apple/candidate-linkage.json",
                "THIRD-PARTY-NOTICE.md", "evidence/maven-selection.txt", "evidence/android-candidate/debug-runtime.txt",
                "evidence/android-candidate/release-runtime.txt", "evidence/demo-candidate/previewDebug-runtime.txt",
                "evidence/demo-candidate/previewRelease-runtime.txt"}
    require(required <= files.keys() and any(key.startswith("LICENSES/") for key in files)
            and any(key.startswith("repository/") for key in files),
            f"Incomplete candidate or missing reports: {sorted(required - files.keys())}")
    return files


def seal(bundle, version, revision, workflow_sha, run, attempt):
    validate_dispatch("prepare", version, revision, "", "")
    require(re.fullmatch("[0-9a-f]{40}", workflow_sha) and run > 0 and attempt > 0, "Invalid workflow identity")
    files = inventory(bundle)
    build = json.loads((bundle / "build.json").read_text())
    require(build["revision"] == revision and build["version"] == version and build["scope"] == "full"
            and build["inventory_sha256"] == files["inventory.sha256"], "Build receipt does not match the candidate")
    package = json.loads((bundle / "apple/package.json").read_text())
    require(package["revision"] == revision and package["version"] == version
            and package["repository"] == DISTRIBUTION and package["checksum"] == files["apple/WalletCore.zip"]
            and all(re.fullmatch("[0-9a-f]{40}", package[key]) for key in ("base", "commit"))
            and package["commit"] != package["base"], "Swift package differs from the candidate")
    tests = json.loads((bundle / "apple/candidate-tests.json").read_text())
    require(tests["passedTests"] == 3 and tests["skippedTests"] == 0, "Incomplete Swift qualification")
    require(f"apple/WalletSDK-{version}-static-sites.tar.gz" in files, "Missing versioned references")
    record = dict(version=version, revision=revision, workflow_sha=workflow_sha, run=run, attempt=attempt, files=files,
                  swift_commit=package["commit"], maven=f"id.walt.protocols:waltid-openid4vc-wallet-mobile:{version}",
                  swift_url=f"https://github.com/{DISTRIBUTION}.git",
                  kotlin_api=f"https://sdk.docs.walt.id/{version}/wallet-mobile/",
                  swift_api=f"https://ios-sdk.docs.walt.id/{version}/documentation/walletsdk/")
    payload = (json.dumps(record, sort_keys=True, indent=2) + "\n").encode()
    with (bundle / RECORD).open("xb") as stream:
        stream.write(payload)
    return sha(payload)


def verify(bundle, run_id, approval, run):
    validate_dispatch("publish", "", "", run_id, approval)
    payload = (bundle / RECORD).read_bytes()
    require(sha(payload) == approval, "Candidate digest differs from approval")
    record = json.loads(payload)
    require(run["path"] == WORKFLOW and run["event"] == "workflow_dispatch"
            and run["status"] == "completed" and run["conclusion"] == "success"
            and run["id"] == record["run"] == int(run_id) and run["run_attempt"] == record["attempt"]
            and run["head_sha"] == record["workflow_sha"] and run["head_branch"] == "main",
            "Wrong candidate workflow, commit, run or attempt")
    validate_dispatch("prepare", record["version"], record["revision"], "", "")
    require_commit(record["swift_commit"])
    require(inventory(bundle) == record["files"], "Candidate files differ from approved inventory")
    return record


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("dispatch", "seal", "verify"))
    args = parser.parse_args()
    env = os.environ
    if args.action == "dispatch":
        validate_dispatch(env["OPERATION"], env["VERSION"], env["REVISION"], env["CANDIDATE_RUN"], env["APPROVAL"])
    elif args.action == "seal":
        digest = seal(Path("candidate"), env["VERSION"], env["REVISION"], env["GITHUB_SHA"],
                      int(env["GITHUB_RUN_ID"]), int(env["GITHUB_RUN_ATTEMPT"]))
        with open(env["GITHUB_STEP_SUMMARY"], "a") as summary:
            summary.write(f"Review the complete candidate before authorizing distribution.\n\n"
                          f"    version={env['VERSION']}\n    revision={env['REVISION']}\n"
                          f"    candidate_run={env['GITHUB_RUN_ID']}\n    inventory_sha256={digest}\n")
    else:
        record = verify(Path("candidate"), env["CANDIDATE_RUN"], env["APPROVAL"], json.load(sys.stdin))
        with open(env["GITHUB_OUTPUT"], "a") as output:
            print("version=" + record["version"], file=output)
            print("revision=" + record["revision"], file=output)
            print("swift_commit=" + record["swift_commit"], file=output)
            print("package_digest=" + record["files"]["apple/package.json"], file=output)
            print("maven_digest=" + record["files"]["inventory.sha256"], file=output)


if __name__ == "__main__":
    try:
        main()
    except (ValueError, KeyError, OSError, TypeError) as error:
        sys.exit(f"Stopped: {error}")
