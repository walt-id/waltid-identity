#!/usr/bin/env python3
"""Build the same Swift app against two real SDKs and upgrade its encrypted wallet in place."""
import argparse
import hashlib
import json
import shutil
import subprocess
import time
import uuid
from pathlib import Path
from urllib.request import urlopen

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--baseline", type=Path, required=True, help="Baseline Identity checkout with its release XCFramework built")
parser.add_argument("--candidate", type=Path, required=True, help="Standard Swift package staged by release-ios.py")
parser.add_argument("--output", type=Path, required=True)
parser.add_argument("--simulator", required=True)
args = parser.parse_args()
root = args.output.resolve()
root.mkdir(parents=True, exist_ok=True)
bundle = "id.walt.persistence.upgrade"
baseline = args.baseline.resolve()
revision = subprocess.check_output(["git", "-C", baseline, "rev-parse", "HEAD"], text=True).strip()
sdk = baseline / "waltid-libraries/protocols/waltid-wallet-sdk-ios"
source = Path(__file__).resolve().parent / "ios/UpgradeWallet.swift"

def xcode(action, **arguments):
    arguments["simulatorId"] = args.simulator
    return ["xcodebuildmcp", "simulator", action, "--json", json.dumps(arguments), "--output", "json"]

def build(phase, package):
    directory = root / phase
    directory.mkdir(exist_ok=True)
    shutil.copy2(source, directory)
    spec = {"name": "Upgrade", "options": {"deploymentTarget": {"iOS": "16.0"}},
            "packages": {"SDK": {"path": str(package)}},
            "targets": {"Upgrade": {"type": "application", "platform": "iOS", "sources": ["UpgradeWallet.swift"],
                "dependencies": [{"package": "SDK", "product": "WalletSDK"}],
                "info": {"path": "Info.plist", "properties": {"UILaunchScreen": {},
                    "NSAppTransportSecurity": {"NSAllowsLocalNetworking": True}}},
                "settings": {"base": {"PRODUCT_BUNDLE_IDENTIFIER": bundle, "SWIFT_VERSION": "5.0",
                    "ENABLE_DEBUG_DYLIB": "NO", "SWIFT_OPTIMIZATION_LEVEL": "-O"}}}}}
    (directory / "project.json").write_text(json.dumps(spec, indent=2))
    subprocess.run(["xcodegen", "generate", "--spec", "project.json"], cwd=directory, check=True)
    with (directory / "build.json").open("w") as log:
        subprocess.run(xcode("build", projectPath=str(directory / "Upgrade.xcodeproj"), scheme="Upgrade",
                       configuration="Release", derivedDataPath=str(directory / "derived"),
                       extraArgs=["-clonedSourcePackagesDirPath", str(directory / "packages"), "ONLY_ACTIVE_ARCH=YES"]),
                       cwd=directory, check=True, stdout=log, stderr=subprocess.STDOUT)
    exe = directory / "derived/Build/Products/Release-iphonesimulator/Upgrade.app/Upgrade"
    if not exe.is_file():
        raise RuntimeError(f"{phase} executable missing; inspect {directory / 'build.json'}")
    return exe

def counts():
    with urlopen("http://localhost:18760/counts", timeout=5) as response:
        return json.load(response)

executables = {"seed": build("seed", sdk), "verify": build("verify", args.candidate.resolve())}
before = counts()
wallet = "upgrade-" + uuid.uuid4().hex
original_container = None
seed_files = {}
changed_container_path = False
for phase, binary in executables.items():
    subprocess.run(xcode("install", appPath=str(binary.parent)), check=True, stdout=subprocess.DEVNULL)
    container = Path(subprocess.check_output(["xcrun", "simctl", "get_app_container", args.simulator, bundle, "data"], text=True).strip())
    # iOS can assign a new sandbox directory UUID while preserving application data on update.
    database = Path("Library/Application Support/databases") / ("wallet_" + wallet + ".db")
    witness = Path("Library/Application Support/upgrade-witness")
    if phase == "verify":
        changed_container_path = container != original_container
        for relative, digest in seed_files.items():
            if hashlib.sha256((container / relative).read_bytes()).hexdigest() != digest:
                raise RuntimeError("The update did not retain the seeded database and protected app witness")
    else:
        original_container = container
    receipt = container / "Library/Caches/upgrade-result"
    receipt.unlink(missing_ok=True)
    subprocess.run(xcode("launch-app", bundleId=bundle, launchArgs=["--upgrade", phase, wallet]), check=True, stdout=subprocess.DEVNULL)
    for attempt in range(120):
        if receipt.is_file():
            if receipt.read_text() != phase:
                raise RuntimeError(f"{phase}: {receipt.read_text()}")
            break
        time.sleep(0.5)
    else:
        raise RuntimeError(f"No completion from {phase}")
    subprocess.run(xcode("stop", bundleId=bundle), check=True, stdout=subprocess.DEVNULL)
    if phase == "seed":
        seed_files = {relative: hashlib.sha256((container / relative).read_bytes()).hexdigest()
                      for relative in (database, witness)}
after = counts()
if after["issued"][len(before["issued"]):] != ["pid"] or after["verified"] != before["verified"] + 1:
    raise RuntimeError("Expected one issuance before upgrade and one accepted holder proof after upgrade")
(root / "upgrade.json").write_text(json.dumps({"seedRevision": revision, "bundleIdentifier": bundle,
    "sameAppRelativeDatabasePath": True, "originalDatabaseBytesPreservedBeforeOpen": True, "protectedWitnessPreserved": True,
    "simulatorReassignedContainerDirectory": changed_container_path, "seedDatabaseSHA256": seed_files[database],
    "executableSHA256": {phase: hashlib.sha256(exe.read_bytes()).hexdigest() for phase, exe in executables.items()},
    "verified": ["DID", "credential ID", "pending session ID", "status maintenance grant", "original holder proof", "erasure"]},
    indent=2) + "\n")
