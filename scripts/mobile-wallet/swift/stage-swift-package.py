#!/usr/bin/env python3
"""Stage a release zip and standalone Swift package from the Identity root. Never publish."""
import argparse
import json
from pathlib import Path
import plistlib
import shutil
import subprocess
from urllib.parse import urlsplit

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("url", help="Final HTTPS URL ending in /WalletCore.zip")
parser.add_argument("output", type=Path, help="New staging directory outside the package")
args = parser.parse_args()
url = urlsplit(args.url)
if (url.scheme != "https" or not url.hostname or url.username is not None
        or url.query or url.fragment or not url.path.endswith("/WalletCore.zip")
        or not args.url.isascii() or any(c in args.url for c in '"\\ \n\t\r')):
    parser.error("Provide a plain HTTPS URL ending in /WalletCore.zip")

protocols = Path("waltid-libraries/protocols")
sdk = protocols / "waltid-wallet-sdk-ios"
core = protocols / "waltid-openid4vc-wallet-mobile/build/XCFrameworks/release/WalletCore.xcframework"
libraries = plistlib.loads((core / "Info.plist").read_bytes())["AvailableLibraries"]
slices = {(lib["SupportedPlatform"], lib.get("SupportedPlatformVariant"), arch)
          for lib in libraries for arch in lib["SupportedArchitectures"]}
if not {("ios", None, "arm64"), ("ios", "simulator", "arm64")} <= slices:
    parser.error("Expected arm64 device and simulator slices")
for lib in libraries:
    framework = core / lib["LibraryIdentifier"] / lib["LibraryPath"]
    if not all((framework / name).is_file() for name in ["WalletCore", "Headers/WalletCore.h"]):
        parser.error(f"Incomplete framework {framework}")
    identifier = plistlib.loads((framework / "Info.plist").read_bytes())["CFBundleIdentifier"]
    if identifier != "id.walt.wallet.core" or "ProximityBridgeTestSession" in (framework / "Headers/WalletCore.h").read_text():
        parser.error(f"Expected the production WalletCore framework at {framework}")

out = args.output.resolve()
out.mkdir(parents=True)
package = out / sdk.name
zip_path = out / "WalletCore.zip"
subprocess.run(["ditto", "-c", "-k", "--norsrc", "--keepParent", core, zip_path], check=True)
checksum = subprocess.check_output(["swift", "package", "compute-checksum", zip_path], text=True).strip()
shutil.copytree(sdk / "Sources", package / "Sources", ignore=shutil.ignore_patterns(".DS_Store"))
shutil.copy(Path(__file__).with_name("README.md"), package)
for notice in ["LICENSE", "NOTICE.md", "THIRD-PARTY-NOTICE.md"]:
    shutil.copy(notice, package)

# Reuse the product and source target declarations. Fail closed if edits change the graph.
source = (sdk / "Package.swift").read_text()
manifest = source[:source.index("import Foundation")] + "\n" + source[source.index("let package = Package("):]
manifest = "".join(line for line in manifest.splitlines(True) if "swift-docc-plugin" not in line)
manifest = (manifest[:manifest.index("        .binaryTarget(")]
            + f'        .binaryTarget(name: "WalletCore", url: "{args.url}", checksum: "{checksum}"),\n'
            + manifest[manifest.index("        .target(\n"):manifest.index("        .testTarget(")]
            + "    ]\n)\n")
(package / "Package.swift").write_text(manifest)

def graph(path):
    data = json.loads(subprocess.check_output(["swift", "package", "--package-path", path, "--scratch-path", out / ".manifest-build", "dump-package"]))
    del data["packageKind"]
    return data

expected = graph(sdk)
expected["dependencies"] = [dep for dep in expected["dependencies"]
                            if dep["sourceControl"][0]["identity"] != "swift-docc-plugin"]
expected["targets"] = [t for t in expected["targets"] if t["type"] != "test"]
binary = next(t for t in expected["targets"] if t["name"] == "WalletCore")
del binary["path"]
binary.update(url=args.url, checksum=checksum)
if graph(package) != expected:
    raise SystemExit("Distribution manifest differs from the intended package graph")
print(f"{checksum}  WalletCore.zip")
