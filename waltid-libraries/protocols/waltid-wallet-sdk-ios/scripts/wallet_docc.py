"""Render the release iOS module and check its pages against Swift API Digester."""

import json
from pathlib import Path
import plistlib
import shutil
import subprocess
import sys
import tempfile


def version(value):
    if isinstance(value, dict):
        return tuple(value.get(part, 0) for part in ("major", "minor", "patch"))
    parts = tuple(map(int, value.split(".")))
    return parts + (0,) * (3 - len(parts))


# The DocC extensions document the generated forwarding methods for these Kotlin witnesses.
NFC_WITNESSES = {
    "IOSNfcHostPlatformAdapter.__capability()",
    "IOSNfcHostPlatformAdapter.__prepare(router:sessionScope:)",
}


def public_declarations(node, minimum, parent=""):
    for child in node.get("children", []):
        if "declKind" not in child or child.get("implicit") or "SPIAccessControl" in child.get("declAttributes", []):
            continue
        name = parent + child["printedName"]
        if name in NFC_WITNESSES or child["declKind"] == "Import":
            continue
        introduced = max(minimum, version(child.get("intro_iOS", "0")))
        yield child["usr"], (name, introduced)
        yield from public_declarations(child, introduced, name + ".")


def prepare_catalog(graph_dir, catalog):
    platform = json.loads((graph_dir / "WalletSDK.symbols.json").read_text())["module"]["platform"]["operatingSystem"]
    if platform["name"] != "ios":
        raise SystemExit(f"Expected the iOS WalletSDK graph, got {platform}")
    floor = platform["minimumVersion"]
    minimum = version(floor)
    release = ".".join(map(str, minimum if minimum[2] else minimum[:2]))
    shutil.copytree("Sources/WalletSDK/Documentation.docc", catalog)
    info = catalog / "Info.plist"
    settings = plistlib.loads(info.read_bytes()) if info.exists() else {}
    settings["CDAppleDefaultAvailability"] = {"WalletSDK": [{"name": "iOS", "version": release}]}
    info.write_bytes(plistlib.dumps(settings))

    symbols = {}
    for path in graph_dir.glob("*.symbols.json"):
        graph = json.loads(path.read_text())
        for symbol in graph["symbols"]:
            # Inherited Swift and Kotlin methods can predate the package's deployment target.
            for item in symbol.get("availability", []):
                if item["domain"] == "iOS" and "introduced" in item and version(item["introduced"]) < minimum:
                    item["introduced"] = floor
            symbols[symbol["identifier"]["precise"]] = symbol
        path.write_text(json.dumps(graph))
    return minimum, symbols


# Require pages for these generated helpers, but leave their standard-library prose to Swift.
GENERATED_HELPERS = {
    "!=(_:_:)", "assertIsolated(_:file:line:)", "assumeIsolated(_:file:line:)", "hash(into:)",
    "hashValue", "init(rawValue:)", "localizedDescription", "preconditionIsolated(_:file:line:)",
    "withSerialExecutor(_:)",
}


def check_archive(archive, minimum, symbols, declarations):
    if not symbols or not declarations:
        raise SystemExit("Empty WalletSDK symbol graph or public iOS interface")
    coverage = json.loads((archive / "documentation-coverage.json").read_text())
    abstracts = {row["referencePath"] for row in coverage if row["hasAbstract"]}
    seen = set()
    errors = []
    for path in (archive / "data/documentation").rglob("*.json"):
        page = json.loads(path.read_text())
        metadata = page["metadata"]
        usr = metadata.get("externalID")
        if usr not in symbols:
            continue
        seen.add(usr)
        url = page["identifier"]["url"]
        ios = next((p for p in metadata.get("platforms", []) if p["name"] == "iOS"), {})
        introduced = version(ios.get("introducedAt", "0"))
        if introduced < minimum or (usr in declarations and introduced != declarations[usr][1]):
            errors.append(f"Wrong iOS availability for {url}: {ios}")
        if usr not in declarations and metadata["title"] in GENERATED_HELPERS:
            continue
        if url not in abstracts or not page.get("abstract"):
            errors.append(f"Missing abstract for {url}")
        # DocC omits type-method parameter counts. Check rendered names for every signature.
        if "functionSignature" not in symbols[usr]:
            continue
        parameters = symbols[usr]["functionSignature"].get("parameters", [])
        expected = [p.get("internalName", p["name"]) for p in parameters]
        actual = [p["name"] for section in page.get("primaryContentSections", []) for p in section.get("parameters", [])]
        if expected != actual:
            errors.append(f"Wrong parameter documentation for {url}: expected {expected}, found {actual}")

    for usr in sorted((symbols.keys() | declarations.keys()) - seen):
        name = declarations[usr][0] if usr in declarations else ".".join(symbols[usr]["pathComponents"])
        errors.append(f"Missing iOS symbol page for {name} ({usr})")
    if errors:
        raise SystemExit("WalletSDK DocC coverage failed\n" + "\n".join(errors))
    print(f"WalletSDK DocC covers {len(declarations)} declared iOS symbols and all {len(seen)} graph symbols in {archive}")


def generate(archive, swift_args):
    archive.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory() as directory:
        work = Path(directory)
        graphs = work / "graphs"
        graphs.mkdir()
        catalog = work / "Documentation.docc"
        interface = work / "interface.json"
        subprocess.run(["xcrun", "swift-symbolgraph-extract", "-module-name", "WalletSDK", *swift_args,
                        "-active-platform-availability-only", "-output-dir", graphs], check=True)
        subprocess.run(["xcrun", "swift-api-digester", "-dump-sdk", "-module", "WalletSDK", *swift_args,
                        "-o", interface], check=True)
        minimum, symbols = prepare_catalog(graphs, catalog)
        declarations = dict(public_declarations(json.loads(interface.read_text())["ABIRoot"], minimum))
        subprocess.run(["xcrun", "docc", "convert", catalog, "--additional-symbol-graph-dir", graphs,
                        "--fallback-display-name", "WalletSDK", "--fallback-bundle-identifier", "WalletSDK",
                        "--output-path", archive, "--warnings-as-errors", "--analyze",
                        "--experimental-documentation-coverage", "--coverage-summary-level", "brief"], check=True)
        check_archive(archive, minimum, symbols, declarations)


if __name__ == "__main__":
    generate(Path(sys.argv[1]).resolve(), sys.argv[2:])
