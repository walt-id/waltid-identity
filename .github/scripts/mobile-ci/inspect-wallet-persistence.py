#!/usr/bin/env python3
"""Inspect release-consumer resolution and delivered code for SQLCipher."""

import argparse
import hashlib
import io
import json
import plistlib
import re
import subprocess
import zipfile
from pathlib import Path


# System SQLite exports sqlite3_* too. These entry points are specific to the codec.
CODEC_SYMBOL = re.compile(r"\b_?(sqlcipher_[A-Za-z0-9_]+|sqlite3_(?:rekey|key)(?:_v2)?)\b")
NATIVE_LIB = re.compile(r"(?:^|/)lib/([^/]+)/([^/]+\.so)$")


def digest(path):
    hasher = hashlib.sha256()
    with path.open("rb") as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b""):
            hasher.update(chunk)
    return hasher.hexdigest()


def android_entries(archive):
    abis = set()
    licenses = []
    libraries = []
    for entry in archive.infolist():
        leaf = Path(entry.filename).name.lower()
        if leaf.startswith(("notice", "license", "licence")) and not entry.is_dir():
            licenses.append(entry.filename)
        match = NATIVE_LIB.search(entry.filename)
        if match:
            abi, name = match.groups()
            abis.add(abi)
            if "sqlcipher" in name.lower():
                libraries.append(entry.filename)
    return {"abis": sorted(abis), "sqlcipher": sorted(libraries), "notices": sorted(licenses)}


def android(args):
    resolution = args.graph.read_text()
    if "releaseRuntimeClasspath" not in resolution or re.search(r" FAILED\s*$", resolution, re.MULTILINE):
        raise ValueError("Expected the consumer's releaseRuntimeClasspath resolution")
    graph = sorted(set(re.findall(r"net\.zetetic:sqlcipher-android:[\w.-]+", resolution)))
    with zipfile.ZipFile(args.bundle) as aab:
        bundle = android_entries(aab)
    if args.mode == "builtin" and not bundle["abis"]:
        raise ValueError("AAB contains no native ABI directories")
    delivered = {}
    for path in args.apk_sets:
        with zipfile.ZipFile(path) as package:
            for split in package.infolist():
                if split.filename.endswith(".apk"):
                    with zipfile.ZipFile(io.BytesIO(package.read(split))) as apk:
                        delivered[f"{path.name}/{split.filename}"] = android_entries(apk)
    if not delivered:
        raise ValueError("No APKs were delivered")
    expected = args.mode == "builtin"
    abi_coverage = {abi for split in delivered.values() for abi in split["abis"]}
    covered = set(bundle["abis"]) == abi_coverage
    cache = args.cache / "caches/modules-2/files-2.1"
    if not cache.is_dir() or not any(cache.iterdir()):
        raise ValueError("Missing consumer Gradle modules cache")
    fetched = sorted(str(f.relative_to(cache)) for f in (cache / "net.zetetic/sqlcipher-android").rglob("*") if f.is_file())
    sql_abis = lambda entries: {NATIVE_LIB.search(name).group(1) for name in entries}
    expected_abis = {"arm64-v8a", "armeabi-v7a", "x86", "x86_64"} if expected else set()
    passed = (bool(graph) == bool(fetched) == expected and covered
              and sql_abis(bundle["sqlcipher"]) == expected_abis
              and sql_abis(name for apk in delivered.values() for name in apk["sqlcipher"]) == expected_abis)
    cipher_notice = lambda paths: any("sqlcipher" in Path(path).name.lower() for path in paths)
    delivered_notices = {n for apk in delivered.values() for n in apk["notices"]}
    passed = passed and cipher_notice(bundle["notices"]) == expected and cipher_notice(delivered_notices) == expected
    return {"pass": passed, "resolved": graph, "fetched": fetched, "bundle": bundle,
            "bundleBytes": args.bundle.stat().st_size, "bundleSHA256": digest(args.bundle),
            "apkSets": {p.name: {"bytes": p.stat().st_size, "sha256": digest(p)} for p in args.apk_sets},
            "delivered": delivered}


def plist(path):
    with path.open("rb") as source:
        return plistlib.load(source)


def native_evidence(path):
    # Include undefined references in static libraries. The final archive locates the actual provider.
    symbols = set()
    with subprocess.Popen(["xcrun", "nm", "-g", str(path)], stdout=subprocess.PIPE, text=True) as proc:
        for line in proc.stdout:
            symbol = CODEC_SYMBOL.search(line)
            if symbol:
                symbols.add(symbol[1])
        if proc.wait():
            raise ValueError(f"nm failed for {path.name}")
    loads = subprocess.check_output(["xcrun", "otool", "-L", str(path)], text=True)
    libraries = sorted({line.strip().split(" (")[0] for line in loads.splitlines()
                        if "sqlcipher" in line.lower() and "(compatibility version" in line})
    return {"bytes": path.stat().st_size, "sha256": digest(path), "symbols": sorted(symbols),
            "sqlcipherLoads": libraries}


def ios(args):
    manifest = plist(args.framework / "Info.plist")
    slices = {}
    variants = set()
    for entry in manifest["AvailableLibraries"]:
        name = entry["LibraryIdentifier"]
        variants.add((entry["SupportedPlatform"], entry.get("SupportedPlatformVariant", "")))
        framework = args.framework / name / entry["LibraryPath"]
        slices[name] = native_evidence(framework / plist(framework / "Info.plist")["CFBundleExecutable"])
    if not {("ios", ""), ("ios", "simulator")} <= variants:
        raise ValueError("Device and simulator XCFramework slices are required")
    apps = args.archive / "Products/Applications"
    bundles = sorted(p for p in apps.rglob("*") if p.suffix in {".app", ".appex", ".framework"} and p.is_dir())
    if not any(p.suffix == ".app" for p in bundles):
        raise ValueError("Missing archived device app")
    binaries = {str(b.relative_to(apps)): native_evidence(b / plist(b / "Info.plist")["CFBundleExecutable"])
                for b in bundles}
    for dylib in apps.rglob("*.dylib"):
        binaries[str(dylib.relative_to(apps))] = native_evidence(dylib)
    if args.resolved.is_file():
        pins = [pin["identity"] for pin in json.loads(args.resolved.read_text())["pins"]]
    elif (args.packages / "workspace-state.json").is_file() and args.resolution_log and "Resolved source packages:" in args.resolution_log.read_text():
        # Xcode 27 can keep completed consumer resolution solely under the isolated SourcePackages directory.
        state = json.loads((args.packages / "workspace-state.json").read_text())
        pins = [item["packageRef"]["identity"] for item in state["object"]["dependencies"]
                if item["packageRef"]["kind"] != "fileSystem"]
    else:
        raise ValueError("Missing SwiftPM resolution evidence")
    checkouts = args.packages / "checkouts"
    if not checkouts.is_dir() and (args.mode == "builtin" or not args.resolution_log):
        raise ValueError("Missing SwiftPM checkouts directory")
    fetched = sorted(p.name for p in checkouts.glob("*") if "sqlcipher" in p.name.lower())
    maps = {}
    for path in args.link_maps:
        live = path.read_text(errors="replace").split("# Dead Stripped Symbols:")[0]
        if "# Object files:" not in live or "# Symbols:" not in live:
            raise ValueError(f"Incomplete link map {path.name}")
        maps[path.name] = {"sqlcipherObjects": sorted({ln.split("/")[-1] for ln in live.splitlines()
                                                     if ln.startswith("[") and "sqlcipher" in ln.lower()}),
                           "sqlcipherSymbols": sorted(set(CODEC_SYMBOL.findall(live)))}
    expected = args.mode == "builtin"
    linked = any(b["symbols"] or b["sqlcipherLoads"] or "sqlcipher.framework" in name.lower()
                 for name, b in binaries.items()) or any(m["sqlcipherObjects"] or m["sqlcipherSymbols"] for m in maps.values())
    slice_linked = any(s["symbols"] or s["sqlcipherLoads"] for s in slices.values())
    passed = (expected == any("sqlcipher" in pin.lower() for pin in pins) == bool(fetched)
              and bool(linked) == expected and (expected or not slice_linked))
    files = [p for p in apps.rglob("*") if p.is_file()]
    notices = sorted(str(p.relative_to(apps)) for p in files if re.search(r"sqlcipher\.txt|^(notice|licen[cs]e)", p.name, re.I))
    passed = passed and any("sqlcipher" in Path(name).name.lower() for name in notices) == expected
    return {"pass": passed, "installedAppBytes": sum(p.stat().st_size for p in files), "notices": notices, "resolved": sorted(pins), "fetchedSQLCipher": fetched, "slices": slices,
            "archive": binaries, "linkMaps": maps}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("builtin", "host"))
    commands = parser.add_subparsers(dest="platform", required=True)
    droid = commands.add_parser("android")
    droid.add_argument("--graph", type=Path, required=True)
    droid.add_argument("--cache", type=Path, required=True)
    droid.add_argument("--bundle", type=Path, required=True)
    droid.add_argument("--apk-sets", type=Path, nargs="+", required=True)
    apple = commands.add_parser("ios")
    for name in ("framework", "archive", "resolved", "packages"):
        apple.add_argument("--" + name, type=Path, required=True)
    apple.add_argument("--resolution-log", type=Path)
    apple.add_argument("--link-maps", type=Path, nargs="+", required=True)
    args = parser.parse_args()
    receipt = android(args) if args.platform == "android" else ios(args)
    print(json.dumps({"mode": args.mode, "platform": args.platform, **receipt}, indent=2))
    raise SystemExit(0 if receipt["pass"] else 1)


if __name__ == "__main__":
    main()
