#!/usr/bin/env python3
"""Check and promote the exact bytes staged by stageMobileWallet. See README.md."""
import argparse
import base64
import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import sys
import xml.etree.ElementTree as ET
import zipfile

from check_paths import check_paths

HOST = "maven.waltid.dev"
ROOT = "id/walt/protocols/waltid-openid4vc-wallet-"
PRODUCTS = ("mobile", "custody-enterprise", "recovery-blockstore", "recovery-keychain")
CHECKSUMS = ("sha256", "sha512", "sha1", "md5")
COSE = ("org.cose", "cose-java", "1.1.1-WALT-SNAPSHOT")
COSE_BUILD = "20250317.122639-2"
COSE_SHA = "f69dbdabcf8ead0b78d6d36098538f0febbfa38b07114b1965816741b671419e"


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def sha(data):
    return hashlib.sha256(data).hexdigest()


def coordinate(group, artifact):
    require(re.fullmatch(r"id\.walt(?:\.[\w-]+)*", group) and re.fullmatch(r"[\w.-]+", artifact)
            and artifact not in (".", ".."), f"Unexpected coordinate {group}:{artifact}")
    return group.replace(".", "/") + "/" + artifact


def check_assets(aar):
    with zipfile.ZipFile(aar) as archive:
        for name in ("identitycredentialmatcher", "issuance", "openid4vpmatcher"):
            prefix = "assets/id/walt/wallet2/mobile/"
            require(archive.read(prefix + name + ".wasm").startswith(b"\0asm"), f"Bad matcher {name}")
            require(archive.read(prefix + "NOTICE-" + name + ".txt").strip(), f"Missing notice for {name}")


def require_alpha(version):
    require(re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+-alpha[0-9]+", version), "Expected a mobile alpha version")


def snapshot_policy(version, external):
    """The same exception drives Maven preflight and clean Gradle consumer resolution."""
    require_alpha(version)
    for dep in external:
        value = dep[2]
        if dep != COSE:
            require(value and re.fullmatch(r"[\w.-]+", value)
                    and "snapshot" not in value.lower() and value.lower() not in ("latest", "release")
                    and not value.lower().startswith("latest."), f"Unpinned dependency: {dep}")
    if COSE not in external:
        return {}
    return dict(group=COSE[0], module=COSE[1], version=COSE[2], build=COSE_BUILD, sha256=COSE_SHA)


def inventory(root, version):
    """Follow both Gradle and Maven dependency edges, starting at the four public products."""
    require_alpha(version)
    root = root.resolve()
    todo = {ROOT + p for p in PRODUCTS}
    seen, files, external = set(), {}, set()

    def dependency(group, name, value):
        if group == "id.walt" or group.startswith("id.walt."):
            require(value == version, f"Mixed internal versions: {group}:{name}:{value}")
            todo.add(coordinate(group, name))
        else:
            external.add((group, name, value))

    def descriptor(key):
        return root / key / version / (key.split("/")[-1] + "-" + version + ".module")

    while todo:
        key = todo.pop()
        if key in seen:
            continue
        seen.add(key)
        module = descriptor(key)
        data = json.loads(module.read_text())
        component = data["component"]
        pom = ET.parse(module.with_suffix(".pom")).getroot()
        require(coordinate(pom.findtext("{*}groupId"), pom.findtext("{*}artifactId")) == key
                and pom.findtext("{*}version") == version, f"Wrong POM coordinate in {key}")
        for dep in pom.findall(".//{*}dependency"):
            dependency(*(dep.findtext("{*}" + field) for field in ("groupId", "artifactId", "version")))

        def link(ref):
            target = coordinate(ref["group"], ref["module"])
            require(ref["version"] == version and (module.parent / ref["url"]).resolve() == descriptor(target),
                    f"Wrong variant target in {key}: {ref}")
            todo.add(target)

        if "url" in component:
            link(component)
        else:
            require(coordinate(component["group"], component["module"]) == key
                    and component["version"] == version, f"Wrong module coordinate in {key}")
        allowed = {module, module.with_suffix(".pom"), module.with_name(module.stem + "-javadoc.jar")}
        if "url" not in component:
            allowed.add(module.with_name(module.stem + "-kotlin-tooling-metadata.json"))
        for variant in data["variants"]:
            if "available-at" in variant:
                link(variant["available-at"])
            for dep in variant.get("dependencies", []) + variant.get("dependencyConstraints", []):
                dependency(dep["group"], dep["module"], dep["version"].get("requires"))
            for entry in variant.get("files", []):
                name = entry["url"]
                require(re.fullmatch(re.escape(module.stem) + r"[\w.-]*\.(jar|aar|klib|json)", name),
                        f"Unexpected variant file {name}")
                path = module.parent / name
                require(path.stat().st_size == entry["size"] and sha(path.read_bytes()) == entry["sha256"],
                        f"Variant size or hash mismatch: {path}")
                allowed.add(path)
        packaging = pom.findtext("{*}packaging", "jar")
        require(module.with_suffix("." + packaging) in allowed, f"Missing primary artifact for {key}")
        for path in sorted(allowed):
            payload = path.read_bytes()
            files[path.relative_to(root).as_posix()] = sha(payload)
            for algorithm in CHECKSUMS:
                sidecar = Path(str(path) + "." + algorithm)
                content = sidecar.read_bytes()
                require(content.decode().strip() == hashlib.new(algorithm, payload).hexdigest(),
                        f"Incorrect {algorithm}: {path}")
                files[sidecar.relative_to(root).as_posix()] = sha(content)
    for path in root.rglob("*"):
        require(not path.is_symlink(), f"Unexpected symlink {path}")
        if path.is_file() and path.relative_to(root).as_posix() not in files:
            require(path.parent.relative_to(root).as_posix() in seen and
                    path.name in ["maven-metadata.xml"] + ["maven-metadata.xml." + a for a in CHECKSUMS],
                    f"Unexpected file outside the mobile dependency graph: {path}")
    for product in ("mobile-android", "mobile-iosarm64", "mobile-iossimulatorarm64",
                    "custody-enterprise-android", "custody-enterprise-iosarm64", "custody-enterprise-iossimulatorarm64",
                    "recovery-blockstore-android", "recovery-keychain-iosarm64", "recovery-keychain-iossimulatorarm64"):
        require(ROOT + product in seen, f"Missing platform publication: {product}")
    check_assets(descriptor(ROOT + "mobile-android").with_suffix(".aar"))
    return files, seen, snapshot_policy(version, external)


def order(path):
    key, _, name = path.rsplit("/", 2)
    # Put binary data before descriptors. Make the entry points discoverable last.
    product = key in {ROOT + p for p in PRODUCTS}
    return (product, ".pom" in name, ".module" in name, path)


class Repository:
    """One HTTPS origin. Never follow redirects or send credentials on public reads."""

    def __init__(self):
        self.http = http.client.HTTPSConnection(HOST, timeout=60)

    def request(self, method, path, body=None):
        headers = {}
        if method == "PUT":
            auth = os.environ["MAVEN_USERNAME"] + ":" + os.environ["MAVEN_PASSWORD"]
            headers = {"Authorization": "Basic " + base64.b64encode(auth.encode()).decode(),
                       "If-None-Match": "*", "Content-Type": "application/octet-stream"}
        self.http.request(method, "/" + path, body, headers)
        response = self.http.getresponse()
        data = response.read()
        if method == "GET" and response.status == 404:
            return None
        require(response.status in ((200, 201, 204) if method == "PUT" else (200,)),
                f"{method} {path}: HTTP {response.status}")
        return data

    def get(self, path):
        return self.request("GET", "releases/" + path)

    def put(self, path, data):
        self.request("PUT", "releases/" + path, data)

    def check_cose(self):
        base = f"snapshots/{COSE[0].replace('.', '/')}/{COSE[1]}/{COSE[2]}/"
        metadata = ET.fromstring(self.request("GET", base + "maven-metadata.xml") or b"")
        versions = [s.findtext("value") for s in metadata.findall(".//snapshotVersion")
                    if s.findtext("extension") == "jar" and not s.findtext("classifier")]
        expected = COSE[2].removesuffix("SNAPSHOT") + COSE_BUILD
        require(versions == [expected], "Unexpected COSE snapshot build. Stop and requalify.")
        jar = self.request("GET", base + COSE[1] + "-" + expected + ".jar")
        require(jar and sha(jar) == COSE_SHA, "COSE snapshot changed. Stop and requalify.")
        print("COSE", versions[0], COSE_SHA)


def manifest(files):
    return "".join(f"{digest}  {path}\n" for path, digest in sorted(files.items())).encode()


def verify_bundle(bundle, version, revision, files):
    expected = manifest(files)
    require((bundle / "inventory.sha256").read_bytes() == expected, "Files differ from the inventory")
    digest = sha(expected)
    receipt = json.loads((bundle / "build.json").read_text())
    require(receipt["scope"] == "full" and receipt["version"] == version
            and re.fullmatch(r"[a-f0-9]{40}", revision) and receipt["revision"] == revision
            and receipt["inventory_sha256"] == digest,
            "Need a matching full clean build")
    return digest


def transfer(source, destination, files, modules, version, action):
    # Never send the staging repository's single-version metadata or its checksums.
    metadata = {k + "/maven-metadata.xml": destination.get(k + "/maven-metadata.xml") for k in sorted(modules)}
    for path, data in metadata.items():
        if data is not None:
            require(version not in [v.text for v in ET.fromstring(data).iter()
                                    if v.tag in ("version", "latest", "release")],
                    f"Version already indexed: {path}")
    missing = []
    for path in sorted(files, key=order):
        existing = destination.get(path)
        if existing is None:
            require(action != "check", f"Missing published file: {path}")
            missing.append(path)
        else:
            require(action != "preflight" and sha(existing) == files[path],
                    f"Already exists: {path}. Only identical bytes may be resumed.")
    print(f"Preflight complete. {len(missing)} missing, {len(files) - len(missing)} identical.")
    # A retry must use the indexes captured before the first write.
    baseline = source.parent / "release-indexes.json"
    indexes = {path: base64.b64encode(data).decode() if data is not None else None for path, data in metadata.items()}
    if action == "preflight":
        with baseline.open("x") as stream:
            json.dump(indexes, stream, sort_keys=True)
        return
    require(json.loads(baseline.read_text()) == indexes, "Release indexes changed since preflight")
    if action != "publish":
        return
    for path in missing:
        payload = (source / path).read_bytes()
        require(sha(payload) == files[path], f"Staged file changed: {path}")
        # Some repository managers generate checksums as soon as the artifact arrives.
        existing = destination.get(path)
        if existing is None:
            destination.put(path, payload)
            existing = destination.get(path)
        elif path.rsplit(".", 1)[-1] not in CHECKSUMS:
            raise ValueError(f"File appeared during upload: {path}")
        require(existing is not None and sha(existing) == files[path], f"Read-back mismatch: {path}")
        if path.endswith(".pom"):
            index = path.rsplit("/", 2)[0] + "/maven-metadata.xml"
            require(destination.get(index) == metadata[index], f"Repository changed {index}. Stop and review.")
    for path, previous in metadata.items():
        require(destination.get(path) == previous, f"Repository changed {path}. Check stable selection immediately.")
    print(f"Verified {len(files)} files. Shared version indexes unchanged.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("consumer", "preflight", "resume", "publish", "check"))
    parser.add_argument("bundle", type=Path)
    parser.add_argument("--version", required=True)
    parser.add_argument("--revision", required=True)
    parser.add_argument("--approve", metavar="SHA256", help="Reviewed inventory digest required for publication")
    args = parser.parse_args()
    root = args.bundle / "repository"
    files, modules, snapshot = inventory(root, args.version)
    digest = verify_bundle(args.bundle, args.version, args.revision, files)
    if args.action == "consumer":
        print(json.dumps(snapshot))
        return
    print(f"{len(modules)} publications, {len(files)} files. Inventory SHA-256: {digest}", flush=True)
    if args.action == "publish":
        require(args.approve == digest, "Supply the reviewed inventory SHA-256 with --approve")
        require(os.environ.get("MAVEN_USERNAME") and os.environ.get("MAVEN_PASSWORD"),
                "Set MAVEN_USERNAME and MAVEN_PASSWORD for publication")
    if args.action in ("resume", "publish"):
        check_paths(root)
    remote = Repository()
    if snapshot:
        remote.check_cose()
    transfer(root, remote, files, modules, args.version, args.action)


if __name__ == "__main__":
    try:
        main()
    except (ValueError, KeyError, TypeError, OSError, ET.ParseError, http.client.HTTPException,
            zipfile.BadZipFile) as error:
        sys.exit(f"Stopped: {error}")
