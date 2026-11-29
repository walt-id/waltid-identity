#!/usr/bin/env python3
"""Assemble a self-contained local Swift package from the selected distribution's release XCFramework."""
import argparse
import shutil
from pathlib import Path

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("mode", choices=["host", "builtin"])
parser.add_argument("destination", type=Path)
args = parser.parse_args()
protocols = Path(__file__).resolve().parents[2]
name = "waltid-wallet-sdk-ios" + ("-core" if args.mode == "host" else "")
mobile = "waltid-openid4vc-wallet-mobile" + ("-core" if args.mode == "host" else "")
package = protocols / name
framework = protocols / mobile / "build/XCFrameworks/release/WalletCore.xcframework"
if not (framework / "Info.plist").is_file():
    parser.error(f"Build :waltid-libraries:protocols:{mobile}:assembleWalletCoreReleaseXCFramework first")
target = args.destination.resolve()
if target.exists() and any(target.iterdir()):
    parser.error("Use an empty package destination")
target.mkdir(parents=True, exist_ok=True)
shutil.copy2(package / "Package.swift", target)
for optional in ("Package.resolved", "Tests"):
    source = package / optional
    if source.is_file():
        shutil.copy2(source, target)
    if source.is_dir():
        shutil.copytree(source, target / optional)
shutil.copytree(package / "Sources", target / "Sources", ignore=shutil.ignore_patterns("Notices") if args.mode == "host" else None)
shutil.copytree(framework, target / framework.name, symlinks=True)
