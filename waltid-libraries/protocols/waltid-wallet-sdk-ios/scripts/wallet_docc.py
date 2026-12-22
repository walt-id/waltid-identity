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


def public_declarations(node, minimum, parent=""):
    for child in node.get("children", []):
        if "declKind" not in child or child.get("implicit") or "SPIAccessControl" in child.get("declAttributes", []):
            continue
        name = parent + child["printedName"]
        if child["declKind"] == "Import":
            continue
        introduced = max(minimum, version(child.get("intro_iOS", "0")))
        yield child["usr"], (name, introduced)
        yield from public_declarations(child, introduced, name + ".")


def prepare_catalog(module, graph_dir, catalog):
    platform = json.loads((graph_dir / f"{module}.symbols.json").read_text())["module"]["platform"]["operatingSystem"]
    if platform["name"] != "ios":
        raise SystemExit(f"Expected the iOS {module} graph, got {platform}")
    floor = platform["minimumVersion"]
    minimum = version(floor)
    release = ".".join(map(str, minimum if minimum[2] else minimum[:2]))
    shutil.copytree(Path("Sources") / module / "Documentation.docc", catalog)
    info = catalog / "Info.plist"
    settings = plistlib.loads(info.read_bytes()) if info.exists() else {}
    settings["CDAppleDefaultAvailability"] = {module: [{"name": "iOS", "version": release}]}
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


# Swift supplies standard-library help for these generated helpers outside the authored coverage report.
GENERATED_HELPERS = {
    "!=(_:_:)", "assertIsolated(_:file:line:)", "assumeIsolated(_:file:line:)", "hash(into:)",
    "hashValue", "init(rawValue:)", "localizedDescription", "preconditionIsolated(_:file:line:)",
    "withSerialExecutor(_:)",
}


def check_archive(archive, minimum, symbols, declarations):
    if not symbols or not declarations:
        raise SystemExit("Empty symbol graph or public iOS interface")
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
        generated = usr not in declarations and metadata["title"] in GENERATED_HELPERS
        if not page.get("abstract") or (not generated and url not in abstracts):
            errors.append(f"Missing abstract for {url}")
        if generated:
            continue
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
        raise SystemExit("DocC coverage failed\n" + "\n".join(errors))
    print(f"DocC covers {len(declarations)} declared iOS symbols and all {len(seen)} graph symbols in {archive}")


def generate_module(work, module, swift_args, dependencies):
    archive = work / f"{module}.doccarchive"
    graphs = work / module
    graphs.mkdir()
    catalog = work / f"{module}.docc"
    interface = work / f"{module}.json"
    subprocess.run(["xcrun", "swift-symbolgraph-extract", "-module-name", module, *swift_args,
                    "-active-platform-availability-only", "-output-dir", graphs], check=True)
    subprocess.run(["xcrun", "swift-api-digester", "-dump-sdk", "-module", module, *swift_args,
                    "-o", interface], check=True)
    minimum, symbols = prepare_catalog(module, graphs, catalog)
    declarations = dict(public_declarations(json.loads(interface.read_text())["ABIRoot"], minimum))
    subprocess.run(["xcrun", "docc", "convert", catalog, "--additional-symbol-graph-dir", graphs,
                    "--fallback-display-name", module, "--fallback-bundle-identifier", module,
                    "--output-path", archive, "--warnings-as-errors", "--analyze",
                    "--enable-experimental-external-link-support", *dependencies,
                    "--experimental-documentation-coverage", "--coverage-summary-level", "brief"], check=True)
    check_archive(archive, minimum, symbols, declarations)
    return archive


def generate(archive, modules, swift_args):
    archive.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=archive.parent) as directory:
        work = Path(directory)
        # DocC accepts one primary module per conversion. Both optional modules import the base.
        base, *adapters = modules
        core = generate_module(work, base, swift_args, [])
        parts = [core] + [generate_module(work, name, swift_args, ["--dependency", core]) for name in adapters]
        combined = work / "combined.doccarchive"
        subprocess.run(["xcrun", "docc", "merge", *parts, "--synthesized-landing-page-name", "Wallet SDK",
                        "--output-path", combined], check=True)
        pages = {page.relative_to(part) for part in parts for page in (part / "data/documentation").rglob("*.json")}
        for page in pages:
            target = combined / page
            if not target.is_file():
                raise SystemExit(f"Missing merged documentation page {page}")
            # Adapter signatures can link into the core module only after merging the archives.
            for reference in json.loads(target.read_text()).get("references", {}).values():
                if reference.get("type") != "topic":
                    continue
                url = reference["url"].split("#")[0]
                if url.startswith("/documentation/") and Path(f"data{url}.json") not in pages:
                    raise SystemExit(f"Broken documentation link from {page} to {url}")

        install_archive(combined, archive)


def install_archive(combined, archive):
    if archive.is_symlink():
        raise SystemExit(f"Refusing to replace a symlink at {archive}")
    if not archive.exists():
        combined.rename(archive)
        return
    if not archive.is_dir() or (any(archive.iterdir()) and not (archive / "data/documentation/walletsdk.json").is_file()):
        raise SystemExit(f"Expected a generated WalletSDK archive at {archive}")

    # Keep the old archive outside automatic cleanup in case installation and rollback both fail.
    backup = Path(tempfile.mkdtemp(prefix=".wallet-docc-", dir=archive.parent))
    previous = backup / archive.name
    archive.rename(previous)
    try:
        combined.rename(archive)
    except BaseException:
        previous.rename(archive)
        raise
    else:
        shutil.rmtree(previous)
    finally:
        if not previous.exists():
            backup.rmdir()


if __name__ == "__main__":
    separator = sys.argv.index("--")
    generate(Path(sys.argv[1]).absolute(), sys.argv[2:separator], sys.argv[separator + 1:])
