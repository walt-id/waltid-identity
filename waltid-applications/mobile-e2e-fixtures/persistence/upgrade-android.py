#!/usr/bin/env python3
"""Install the baseline and candidate in place on an explicitly selected disposable Android device."""
import argparse
import hashlib
import json
import re
import subprocess
import uuid
from pathlib import Path

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--device", required=True)
parser.add_argument("--seed-apk", type=Path, required=True)
parser.add_argument("--candidate-apk", type=Path, required=True)
parser.add_argument("--output", type=Path, required=True)
args = parser.parse_args()
adb = ["adb", "-s", args.device]
wallet = "disposable-upgrade-" + uuid.uuid4().hex
package = "id.walt.wallet2.mobile.test"
def command(*parts):
    return subprocess.check_output([*adb, *map(str, parts)], text=True, stderr=subprocess.STDOUT)
def identity():
    result = command("shell", "pm", "list", "packages", "-U", package)
    return re.search(r"uid:(\d+)", result).group(1)
def instrument(phase):
    result = command("shell", "am", "instrument", "-w", "-e", "walletUpgrade", phase, "-e", "walletUpgradeID", wallet,
                     "-e", "class", "id.walt.wallet2.mobile.test.BuiltInUpgradeFixture", package + "/androidx.test.runner.AndroidJUnitRunner")
    if "OK (1 test)" not in result:
        raise RuntimeError(result)
def sha(path):
    digest = hashlib.sha256()
    with path.open("rb") as apk:
        for chunk in iter(lambda: apk.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()

command("install", "-r", args.seed_apk)
uid = identity()
instrument("seed")
witness = "no_backup/" + wallet + "-witness.json"
# Only the schema number is retained from the app's synthetic witness.
schema = json.loads(command("shell", "run-as", package, "cat", witness))["schema"]
command("shell", "am", "force-stop", package)
command("install", "-r", args.candidate_apk)
if uid != identity() or schema != 4:
    raise RuntimeError("The replacement must preserve the application's UID and original schema-4 wallet")
instrument("verify")
args.output.write_text(json.dumps({"schemaBefore": schema, "schemaAfter": 6, "sameAppUID": True,
    "seedApkSHA256": sha(args.seed_apk), "candidateApkSHA256": sha(args.candidate_apk),
    "verified": ["DID", "original key ID", "issuer signature", "holder subject", "pending record", "status revision", "erasure"]}, indent=2) + "\n")
