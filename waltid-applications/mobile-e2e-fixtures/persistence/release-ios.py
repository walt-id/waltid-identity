#!/usr/bin/env python3
"""Resolve a staged Swift package in clean directories, archive a real app and build its simulator twin."""
import argparse
import json
import os
import shutil
import subprocess
import sys
from pathlib import Path

here = Path(__file__).resolve().parent
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("mode", choices=["host", "builtin"])
parser.add_argument("--output", type=Path, required=True)
parser.add_argument("--simulator", required=True)
args = parser.parse_args()
out = args.output.resolve()
out.mkdir(parents=True, exist_ok=True)
for dirname in ("packages", "swiftpm-cache", "derived", "package"):
    if (out / dirname).exists() and any((out / dirname).iterdir()):
        parser.error("Use an initially empty SwiftPM and build directory")
stage = here.parents[2] / "waltid-libraries/protocols/waltid-wallet-sdk-ios/scripts/stage-wallet-package.py"
package = out / "package"
subprocess.run([sys.executable, str(stage), args.mode, str(package)], check=True)
src = out / "App"
src.mkdir(exist_ok=True)
shutil.copy2(here / "ios/WalletApp.swift", src)
if args.mode == "host":
    shutil.copy2(here / "ios/HostDiskStore.swift", src)
spec = {
    "name": "PersistenceConsumer",
    "options": {"deploymentTarget": {"iOS": "16.0"}},
    "packages": {"SDK": {"path": str(package)}},
    "targets": {"PersistenceConsumer": {"type": "application", "platform": "iOS", "sources": ["App"],
        "dependencies": [{"package": "SDK", "product": "WalletSDK"}],
        "info": {"path": "Info.plist", "properties": {"CFBundleShortVersionString": "1.0", "CFBundleVersion": "1",
            "UILaunchScreen": {}, "NSAppTransportSecurity": {"NSAllowsLocalNetworking": True}}},
        "settings": {"base": {"PRODUCT_BUNDLE_IDENTIFIER": "id.walt.persistence.consumer", "SWIFT_VERSION": "5.0",
            "SWIFT_ACTIVE_COMPILATION_CONDITIONS": "HOST_STORAGE" if args.mode == "host" else "",
            "LD_GENERATE_MAP_FILE": "YES", "SWIFT_OPTIMIZATION_LEVEL": "-O", "DEAD_CODE_STRIPPING": "YES",
            "ENABLE_DEBUG_DYLIB": "NO", "CODE_SIGNING_ALLOWED[sdk=iphoneos*]": "NO", "TARGETED_DEVICE_FAMILY": "1,2"}}}}}
(out / "project.json").write_text(json.dumps(spec, indent=2))
def run(cmd, filename):
    with (out / filename).open("w") as log:
        subprocess.run(cmd, cwd=out, stdout=log, stderr=subprocess.STDOUT, check=True)
run(["xcodegen", "generate", "--spec", "project.json"], "xcodegen.log")
project = out / "PersistenceConsumer.xcodeproj"
shared = ["-project", str(project), "-scheme", "PersistenceConsumer", "-configuration", "Release"]
isolated = ["-clonedSourcePackagesDirPath", str(out / "packages"), "-packageCachePath", str(out / "swiftpm-cache"),
            "-disablePackageRepositoryCache"]
run(["xcodebuild", *shared, "-resolvePackageDependencies", *isolated], "resolution.log")
checkouts = out / "packages/checkouts"
resolved_file = project / "project.xcworkspace/xcshareddata/swiftpm/Package.resolved"
downloads = {name: sorted(p.name for p in (out / "packages" / name).iterdir()) if (out / "packages" / name).is_dir() else []
             for name in ("checkouts", "repositories", "artifacts")}
(out / "downloaded-packages.json").write_text(json.dumps(downloads, indent=2))
dd = out / "derived"
archive = out / "Consumer.xcarchive"
run(["xcodebuild", *shared, *isolated, "-disableAutomaticPackageResolution", "-destination", "generic/platform=iOS",
     "-derivedDataPath", str(dd), "-archivePath", str(archive), "archive", "CODE_SIGNING_ALLOWED=NO"], "archive.log")
simargs = {"projectPath": str(project), "scheme": "PersistenceConsumer", "simulatorId": args.simulator,
           "configuration": "Release", "derivedDataPath": str(out / "sim-derived"), "extraArgs": [*isolated, "-disableAutomaticPackageResolution"]}
run(["xcodebuildmcp", "simulator", "build", "--json", json.dumps(simargs), "--output", "json"], "simulator-build.log")
maps = sorted(dd.rglob("*LinkMap*arm64*"))
inspect = here.parents[2] / ".github/scripts/mobile-ci/inspect-wallet-persistence.py"
run([sys.executable, str(inspect), args.mode, "ios", "--framework", str(package / "WalletCore.xcframework"),
     "--archive", str(archive), "--resolved", str(resolved_file), "--packages", str(out / "packages"),
     "--resolution-log", str(out / "resolution.log"), "--link-maps", *map(str, maps)], "inspection.json")
