#!/usr/bin/env python3
"""Stage the published Android KMP coordinates needed by each downstream release app."""
import argparse
import subprocess
from pathlib import Path

here = Path(__file__).resolve().parent
root = here.parents[2]
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("repository", type=Path)
parser.add_argument("--offline", action="store_true", help="Use an already populated producer cache")
args = parser.parse_args()
repository = args.repository.resolve()
repository.mkdir(parents=True, exist_ok=True)
base = [str(root / "gradlew"), "--no-configuration-cache", "--max-workers=3", "--console=plain",
        "-I", str(here / "stage.init.gradle"), "-PenableAndroidBuild=true", "-PenableIosBuild=false",
        f"-PwalletStagingRepository={repository}"]
if args.offline:
    base.append("--offline")
tasks = set()
for suffix in ("", "-core"):
    module = "waltid-openid4vc-wallet-mobile" + suffix
    subprocess.run([*base, f"-PwalletModule={module}", f":waltid-libraries:protocols:{module}:walletAndroidStagingTasks"],
                   cwd=root, check=True)
    tasks.update((repository / "staging-tasks.txt").read_text().splitlines())
if not tasks or not all(t.startswith(":waltid-libraries:") and t.endswith("PublicationToWalletStagingRepository") for t in tasks):
    raise ValueError("Unexpected staging task")
subprocess.run([*base, *sorted(tasks)], cwd=root, check=True)
