"""Point an exported demo and its support packages at the exact distribution commit."""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess


def replace(path, old, new):
    text = path.read_text()
    if old not in text:
        raise ValueError(f"Missing {old} in {path}")
    path.write_text(text.replace(old, new))


def configure(identity, package, record, archive):
    revision = record["commit"]
    if subprocess.check_output(["git", "-C", package, "rev-parse", "HEAD"], text=True).strip() != revision:
        raise ValueError("Wrong Swift package commit")
    url = f"https://github.com/{record['repository']}"
    binary = f"{url}/releases/download/walletcore-{record['version']}/WalletCore.zip"
    manifest = json.loads(subprocess.check_output(["swift", "package", "dump-package"], cwd=package))
    core, = [t for t in manifest["targets"] if t["name"] == "WalletCore"]
    if core["url"] != binary or core["checksum"] != record["checksum"]:
        raise ValueError("Unexpected WalletCore URL or checksum")
    remote = package.resolve().as_uri() if archive else url + ".git"
    apps = identity / "waltid-applications"
    for folder, prefix in [("waltid-wallet-demo-shared-ios", "../../"),
                           ("waltid-wallet-demo-test-fixtures/key-attestation", "../../../")]:
        support = apps / folder / "Package.swift"
        replace(support, f'.package(path: "{prefix}waltid-libraries/protocols/waltid-wallet-sdk-ios")',
                f'.package(url: "{remote}", revision: "{revision}")')
        replace(support, '.iOS("15.4")', '.iOS("18.5")')

    project = apps / "waltid-wallet-demo-ios/iosApp/iosApp.xcodeproj"
    pbx = project / "project.pbxproj"
    local = "../../../waltid-libraries/protocols/waltid-wallet-sdk-ios"
    replace(pbx, f'isa = XCLocalSwiftPackageReference;\n\t\t\trelativePath = "{local}";',
            f'isa = XCRemoteSwiftPackageReference;\n\t\t\trepositoryURL = "{remote}";\n'
            f'\t\t\trequirement = {{kind = revision; revision = "{revision}"; }};')
    replace(pbx, f'XCLocalSwiftPackageReference "{local}"', 'XCRemoteSwiftPackageReference "waltid-wallet-sdk-ios"')
    replace(pbx, "IPHONEOS_DEPLOYMENT_TARGET = 15.4;", "IPHONEOS_DEPLOYMENT_TARGET = 18.5;")

    if archive:
        if hashlib.sha256(archive.read_bytes()).hexdigest() != core["checksum"]:
            raise ValueError("The reviewed manifest and downloaded ZIP differ")
        mirrors = project / "project.xcworkspace/xcshareddata/swiftpm/configuration/mirrors.json"
        mirrors.parent.mkdir(parents=True, exist_ok=True)
        mirrors.write_text(json.dumps({"version": 1, "object": [
            {"original": binary, "mirror": "http://127.0.0.1:48973/WalletCore.zip"}
        ]}))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("package", type=Path)
    parser.add_argument("record", type=Path)
    parser.add_argument("--archive", type=Path)
    args = parser.parse_args()
    configure(Path.cwd(), args.package, json.loads(args.record.read_text()), args.archive)
