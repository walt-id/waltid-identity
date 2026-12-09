#!/usr/bin/env python3
"""Stage mobile Maven artifacts locally from an exact Git commit on macOS."""

import argparse
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys

import maven

ROOT = Path(__file__).resolve().parents[2]
# Kotlin serializes absolute source filenames in JS and Native IR.
WORK = Path("/tmp/walt-wallet-stage")
SAMPLE = [
    f":waltid-libraries:credentials:waltid-dcql:publish{target}PublicationToWalletStagingRepository"
    for target in ("Js", "IosArm64")
]


def stage_repository(repo, output, version):
    # Gradle also writes module indexes. Only export the versioned files the publisher accepts.
    files, _, _ = maven.inventory(repo, version)
    for path in files:
        target = output / "repository" / path
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(repo / path, target)
    inventory = maven.manifest(files)
    (output / "inventory.sha256").write_bytes(inventory)
    return maven.sha(inventory)


def build(args):
    home = WORK / "state"
    src = WORK / "waltid-identity"
    tmp = WORK / "tmp"
    repo = WORK / "repository"
    for directory in (home, src, tmp):
        directory.mkdir()
    archive = WORK / "sources.tar"
    subprocess.run(["git", "--no-replace-objects", "archive", "-o", archive, args.revision],
                   cwd=ROOT, check=True)
    subprocess.run(["tar", "-xf", archive, "-C", src], check=True)

    scripts = Path("scripts/mobile-wallet")
    verifier = scripts / "maven.py"
    scanner = scripts / "clean/check_paths.py"
    if not args.sample:
        for script in (scripts / "stage.py", scanner, verifier):
            if (src / script).read_bytes() != (ROOT / script).read_bytes():
                raise ValueError(f"{script} must match the selected release revision")

    # Do not inherit Gradle init scripts, local properties, JVM flags or credentials.
    inputs = ("PATH", "JAVA_HOME", "ANDROID_HOME", "DEVELOPER_DIR", "WALLET_KLIB_SOURCE_ROOT")
    env = {key: os.environ[key] for key in inputs if key in os.environ}
    env.update(HOME=str(home), TMPDIR=str(tmp), LANG="en_US.UTF-8",
               GRADLE_USER_HOME=str(home / ".gradle"), KONAN_DATA_DIR=str(home / ".konan"),
               JAVA_TOOL_OPTIONS=f"-Duser.home={home} -Djava.io.tmpdir={tmp} -XX:ActiveProcessorCount=2")
    tasks = SAMPLE if args.sample else ["stageMobileWallet"]
    subprocess.run([
        "./gradlew", "--no-daemon", "--no-build-cache", "--no-configuration-cache",
        "--console=plain", "--max-workers=2", f"-Dmaven.repo.local={home / '.m2/repository'}",
        "-PenableAndroidBuild=true", "-PenableIosBuild=true",
        f"-Pversion={args.version}", f"-PwalletStagingRepository={repo}", *tasks,
    ], cwd=src, env=env, check=True)
    subprocess.run([sys.executable, (ROOT if args.sample else src) / scanner, repo], check=True)
    toolchain = {
        name: subprocess.check_output(command, cwd=src, env=env, text=True).strip()
        for name, command in (("gradle", ["./gradlew", "--version"]), ("xcode", ["xcodebuild", "-version"]))
    }
    receipt = dict(revision=args.revision, version=args.version,
                   scope="sample" if args.sample else "full", tasks=tasks, toolchain=toolchain)
    if args.sample:
        shutil.copytree(repo, args.output / "repository")
    else:
        receipt["inventory_sha256"] = stage_repository(repo, args.output, args.version)
    (args.output / "build.json").write_text(json.dumps(receipt, indent=2) + "\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--revision", required=True, help="full Git commit SHA to export")
    parser.add_argument("--version", required=True, help="local Maven version")
    parser.add_argument("--output", required=True, type=Path, help="new directory for repository/ and build.json")
    parser.add_argument("--sample", action="store_true", help="only rehearse DCQL JS and iOS arm64")
    args = parser.parse_args()
    if not re.fullmatch(r"[0-9a-f]{40}", args.revision) or subprocess.check_output(
        ["git", "--no-replace-objects", "cat-file", "-t", args.revision], cwd=ROOT, text=True
    ).strip() != "commit":
        parser.error("--revision must identify an exact Git commit")
    if not re.fullmatch(r"[0-9][A-Za-z0-9._-]*", args.version):
        parser.error("invalid Maven version")
    if not args.sample and not re.fullmatch(r"\d+\.\d+\.\d+-alpha\d+", args.version):
        parser.error("full staging requires a mobile alpha version")
    if not all(os.environ.get(key) for key in ("JAVA_HOME", "ANDROID_HOME")):
        parser.error("set JAVA_HOME and ANDROID_HOME")
    args.output = args.output.resolve()
    if args.output == WORK.resolve() or WORK.resolve() in args.output.parents:
        parser.error("--output must be outside the temporary build directory")
    args.output.mkdir(parents=True)
    WORK.mkdir(mode=0o700)  # Exclusive. Never reuse or remove a previous run.
    try:
        build(args)
    finally:
        shutil.rmtree(WORK)


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        sys.exit(f"staging failed: {error}")
