#!/usr/bin/env python3
"""Drive a release Swift app across real process restarts on a disposable iOS simulator."""
import argparse
import hashlib
import json
import subprocess
import time
from pathlib import Path
from urllib.request import urlopen

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("mode", choices=["host", "builtin"])
parser.add_argument("--simulator", required=True)
parser.add_argument("--release", type=Path, required=True, help="Output of release-ios.py")
parser.add_argument("--system-xcode", action="store_true", help="Drive the hosted runner through simctl")
parser.add_argument("--interop", action="store_true", help="Also resume the Android producer's selected import across three process restarts")
parser.add_argument("--history", action="store_true", help="Reopen, independently verify and purge the presented transaction across process restarts")
parser.add_argument("--wrpac-anchor", type=Path, help="Public CA file written by this run's disposable verifier")
args = parser.parse_args()
if args.history and not args.wrpac_anchor:
    parser.error("--history requires --wrpac-anchor from the fixture launcher")
bundle = "id.walt.persistence.consumer"
app = args.release / "sim-derived/Build/Products/Release-iphonesimulator/PersistenceConsumer.app"


def simulator(action, **options):
    if args.system_xcode:
        if action == "install":
            parameters = ["install", args.simulator, options["appPath"]]
        elif action == "launch-app":
            parameters = ["launch", args.simulator, options["bundleId"], *options["launchArgs"]]
        else:
            parameters = ["terminate", args.simulator, options["bundleId"]]
        command = ["xcrun", "simctl", *parameters]
    else:
        options["simulatorId"] = args.simulator
        command = ["xcodebuildmcp", "simulator", action, "--json", json.dumps(options)]
    subprocess.run(command, check=True, stdout=subprocess.DEVNULL)


def counts():
    with urlopen("http://localhost:18760/counts", timeout=5) as response:
        return json.load(response)


simulator("install", appPath=str(app.resolve()))
data = subprocess.check_output(["xcrun", "simctl", "get_app_container", args.simulator, bundle, "data"],
                               text=True).strip()
receipt = Path(data) / "Library/Caches/persistence-result"
steps = [("Erase", "Erased"), ("Receive", "Received 1"), ("Count", "Stored 1"), ("Present", "Presented"),
         ("Erase", "Erased"), ("Count", "Stored 0")]
if args.history:
    steps[4:4] = [("HistoryReview", "Disclosure checked"), ("HistorySign", "Receipt verified"),
                  ("HistoryPurge", "Presentation purged"), ("HistoryPurged", "Erasure survived restart"),
                  ("HistoryRejected", "Unauthenticated requester recorded")]
if args.mode == "host":
    steps.append(("Conformance", "Conformance passed"))
if args.interop:
    steps.extend([("ImportVisit", "Import awaiting issuer"), ("ImportOffer", "Import offer linked"),
                  ("ImportFinish", "Import completed once"), ("ImportCheck", "Two credentials and selected history"),
                  ("Erase", "Erased")])
operations = []
before = counts()
for operation, expected in steps:
    receipt.unlink(missing_ok=True)
    launch_args = ["--wallet-operation", operation]
    if args.history:
        launch_args.extend(["--wallet-test-ca-pem", args.wrpac_anchor.read_text()])
    simulator("launch-app", bundleId=bundle, launchArgs=launch_args)
    for attempt in range(120):
        if receipt.is_file():
            observed = receipt.read_text().strip()
            if observed != expected:
                raise RuntimeError(f"{operation}: {observed}")
            break
        time.sleep(0.5)
    else:
        raise RuntimeError(f"No completion from {operation}")
    simulator("stop", bundleId=bundle)
    operations.append({"operation": operation, "result": observed})
after = counts()
issued = 2 if args.interop else 1
if after["issued"][len(before["issued"]):] != ["pid"] * issued or after["verified"] != before["verified"] + 1:
    raise RuntimeError("Unexpected issuance or verifier acceptance count")
(args.release / "journey.json").write_text(json.dumps({
    "simulator": args.simulator, "simulatorExecutableSHA256": hashlib.sha256((app / "PersistenceConsumer").read_bytes()).hexdigest(),
    "operations": operations, "issued": issued, "acceptedByVerifier": 1, "importResumed": args.interop,
    "transactionHistoryChecked": args.history
}, indent=2) + "\n")
