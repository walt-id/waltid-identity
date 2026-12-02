#!/usr/bin/env python3
"""Resolve a staged Swift package in clean directories, archive a real app and build its simulator twin."""
import argparse
import json
import shutil
import subprocess
import sys
from pathlib import Path

here = Path(__file__).resolve().parent
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("mode", choices=["host", "builtin"])
parser.add_argument("--output", type=Path, required=True)
parser.add_argument("--simulator", help="Also build the release simulator app for this UDID")
parser.add_argument("--system-xcode", action="store_true", help="Use Xcode directly on hosted runners")
parser.add_argument("--with-adapters", action="store_true", help="Also link and validate the optional recovery and custody products")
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
shutil.copy2(here / "ios/MigrationRestart.swift", src)
shared_src = out / "Shared"
shared_src.mkdir(exist_ok=True)
shutil.copy2(here / "ios/SharedWallet.swift", shared_src)
shutil.copy2(here / "ios/Extension.swift", out)
shutil.copy2(here / "ios/SharingUITests.swift", out)
if args.mode == "host":
    shutil.copy2(here / "ios/HostDiskStore.swift", shared_src)
    shutil.copy2(here / "ios/HostStoreConformance.swift", src)
shared_settings = {"SWIFT_VERSION": "5.0", "SWIFT_OPTIMIZATION_LEVEL": "-O", "LD_GENERATE_MAP_FILE": "YES",
                   "DEAD_CODE_STRIPPING": "YES", "ENABLE_DEBUG_DYLIB": "NO", "CODE_SIGNING_ALLOWED[sdk=iphoneos*]": "NO",
                   "TARGETED_DEVICE_FAMILY": "1,2", "SWIFT_ACTIVE_COMPILATION_CONDITIONS": "HOST_STORAGE" if args.mode == "host" else ""}
group = "group.id.walt.persistence.consumer"
keychain = "$(AppIdentifierPrefix)id.walt.persistence.consumer.shared"
entitlements = {"com.apple.security.application-groups": [group], "keychain-access-groups": [keychain]}
info = {"CFBundleShortVersionString": "1.0", "CFBundleVersion": "1", "WalletKeychainAccessGroup": keychain}
spec = {
    "name": "PersistenceConsumer",
    "options": {"deploymentTarget": {"iOS": "16.0"}},
    "packages": {"SDK": {"path": str(package)}},
    "settings": {"base": shared_settings},
    "targets": {
        "PersistenceAction": {"type": "app-extension", "platform": "iOS", "sources": ["Extension.swift", "Shared"],
            "dependencies": [{"package": "SDK", "product": "WalletSDKShared", "embed": False}],
            "entitlements": {"path": "Action.entitlements", "properties": entitlements},
            "info": {"path": "ActionInfo.plist", "properties": {**info, "CFBundleDisplayName": "Wallet storage check",
                "NSExtension": {"NSExtensionPointIdentifier": "com.apple.ui-services", "NSExtensionPrincipalClass": "PersistenceAction",
                                "NSExtensionAttributes": {"NSExtensionActivationRule": {"NSExtensionActivationSupportsText": True}}}}},
            "settings": {"base": {"PRODUCT_BUNDLE_IDENTIFIER": "id.walt.persistence.consumer.action", "SKIP_INSTALL": "YES",
                                  "LD_RUNPATH_SEARCH_PATHS": "$(inherited) @executable_path/../../Frameworks"}}},
        "SharingUITests": {"type": "bundle.ui-testing", "platform": "iOS", "sources": ["SharingUITests.swift"],
            "dependencies": [{"target": "PersistenceConsumer"}], "settings": {"base": {
                "PRODUCT_BUNDLE_IDENTIFIER": "id.walt.persistence.sharing-tests", "GENERATE_INFOPLIST_FILE": "YES"}}},
        "PersistenceConsumer": {"type": "application", "platform": "iOS", "sources": ["App", "Shared"],
            "dependencies": [{"package": "SDK", "product": "WalletSDKShared", "embed": True},
                             {"target": "PersistenceAction", "embed": True}],
            "entitlements": {"path": "Host.entitlements", "properties": entitlements},
            "info": {"path": "Info.plist", "properties": {**info, "UILaunchScreen": {},
                "NSAppTransportSecurity": {"NSAllowsLocalNetworking": True}}},
            "settings": {"base": {"PRODUCT_BUNDLE_IDENTIFIER": "id.walt.persistence.consumer"}}}},
    "schemes": {"PersistenceConsumer": {"build": {"targets": {"PersistenceConsumer": "all"}},
        "test": {"targets": ["SharingUITests"]}, "archive": {"config": "Release"}}}
}
if args.with_adapters:
    shutil.copy2(here / "ios/OptionalAdapters.swift", src)
    shared_settings["SWIFT_ACTIVE_COMPILATION_CONDITIONS"] += " OPTIONAL_ADAPTERS"
    for product in ("WalletSDKKeychainRecovery", "WalletSDKEnterpriseCustody"):
        spec["targets"]["PersistenceConsumer"]["dependencies"].append({"package": "SDK", "product": product, "embed": True})
(out / "project.json").write_text(json.dumps(spec, indent=2))
def run(cmd, filename, diagnostics=None):
    with (out / filename).open("w") as log:
        if diagnostics:
            with (out / diagnostics).open("w") as errors:
                subprocess.run(cmd, cwd=out, stdout=log, stderr=errors, check=True)
        else:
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
products = dd / "Build/Intermediates.noindex/ArchiveIntermediates/PersistenceConsumer/BuildProductsPath/Release-iphoneos"
run([str(stage.with_name("check-ios-public-api.sh")), "--products", str(products)], "public-api.log")
app = archive / "Products/Applications/PersistenceConsumer.app"
run([sys.executable, str(stage.with_name("check-shared-runtime.py")), str(app), str(app / "PlugIns/PersistenceAction.appex")],
    "shared-runtime.log")
maps = sorted(dd.rglob("*LinkMap*arm64*"))
inspect = here.parents[2] / ".github/scripts/mobile-ci/inspect-wallet-persistence.py"
run([sys.executable, str(inspect), args.mode, "ios", "--framework", str(package / "WalletCore.xcframework"),
     "--archive", str(archive), "--resolved", str(resolved_file), "--packages", str(out / "packages"),
     "--resolution-log", str(out / "resolution.log"), "--link-maps", *map(str, maps)], "inspection.json", "inspection.log")

if args.simulator:
    simargs = {"projectPath": str(project), "scheme": "PersistenceConsumer", "simulatorId": args.simulator,
               "configuration": "Release", "derivedDataPath": str(out / "sim-derived"),
               "extraArgs": [*isolated, "-disableAutomaticPackageResolution", "ONLY_ACTIVE_ARCH=YES"]}
    if args.system_xcode:
        run(["xcodebuild", *shared, *simargs["extraArgs"], "-destination", f"platform=iOS Simulator,id={args.simulator}",
             "-derivedDataPath", simargs["derivedDataPath"], "build"], "simulator-build.log")
    else:
        run(["xcodebuildmcp", "simulator", "build", "--json", json.dumps(simargs), "--output", "json"], "simulator-build.log")
    if not (out / "sim-derived/Build/Products/Release-iphonesimulator/PersistenceConsumer.app/PersistenceConsumer").is_file():
        raise RuntimeError("Simulator executable missing. Inspect simulator-build.log")
