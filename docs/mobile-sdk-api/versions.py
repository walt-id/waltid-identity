"""Assemble versioned SDK sites alongside the unversioned roots of the docs image."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import tarfile
import tempfile

REPO = "walt-id/waltid-wallet-sdk-ios"
FIRST = "1.4.0-alpha01"
FIRST_SHA = "4230738aaa978ac5eda52653ee41f08dc876d520b00688364f63ced66ea53351"
ALPHA = re.compile(r"[0-9]+\.[0-9]+\.[0-9]+-alpha[0-9]+")


def archive_name(version):
    return f"WalletSDK-{version}-static-sites.tar.gz"


def restore(archive, version, digest, root):
    if not ALPHA.fullmatch(version) or hashlib.sha256(archive.read_bytes()).hexdigest() != digest:
        raise ValueError(f"Unexpected reference bundle version or checksum for {version}")
    roots = ("html", "ios-html")
    for folder in roots:
        if (root / folder / version).exists():
            raise ValueError(f"Refusing to overwrite {folder}/{version}")
    with tarfile.open(archive, "r:gz") as stream:
        for member in stream:
            path = Path(member.name)
            if member.isdir() and path in (Path("html"), Path("ios-html")):
                continue
            if (len(path.parts) < 2 or path.parts[0] not in roots or path.parts[1] != version
                    or ".." in path.parts or not (member.isdir() or member.isfile())):
                raise ValueError(f"Unexpected reference bundle entry {path}")
            if member.isfile():
                target = root / path
                target.parent.mkdir(parents=True, exist_ok=True)
                with stream.extractfile(member) as source, target.open("xb") as output:
                    shutil.copyfileobj(source, output)
    paths = [root / "html" / version / "wallet-mobile/index.html", root / "ios-html" / version / "index.html"]
    for module in ("walletsdk", "walletsdkkeychainrecovery", "walletsdkenterprisecustody"):
        paths.append(root / "ios-html" / version / f"data/documentation/{module}.json")
        paths.append(root / "ios-html" / version / f"documentation/{module}/index.html")
    for path in paths:
        if not path.is_file():
            raise ValueError(f"Missing API site file {path}")
    print(f"Restored {version} from {archive.name} ({digest})")


def published_sites(releases):
    for release in releases:
        tag = release["tag_name"]
        version = tag.removeprefix("walletcore-")
        if (release["draft"] or not tag.startswith("walletcore-") or version == FIRST
                or not ALPHA.fullmatch(version)):
            continue
        if not release.get("immutable"):
            raise ValueError(f"Expected immutable WalletCore release for {version}")
        assets = {asset["name"]: asset for asset in release["assets"]}
        archive = assets.get(archive_name(version))
        if not archive or not re.fullmatch("sha256:[0-9a-f]{64}", archive.get("digest") or ""):
            raise ValueError(f"Missing checksummed API sites for {version}")
        yield version, archive["digest"].split(":")[1]


def assemble(root):
    # The first immutable release predates the API assets. Keep its one historical archive.
    restore(Path(__file__).with_name(archive_name(FIRST)), FIRST, FIRST_SHA, root)
    pages = json.loads(subprocess.check_output(
        ["gh", "api", "--paginate", "--slurp", f"repos/{REPO}/releases?per_page=100"]))
    for version, digest in published_sites(release for page in pages for release in page):
        with tempfile.TemporaryDirectory() as work:
            name = archive_name(version)
            subprocess.run(["gh", "release", "download", "walletcore-" + version, "--repo", REPO,
                            "--pattern", name, "--dir", work], check=True)
            restore(Path(work) / name, version, digest, root)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", type=Path)
    assemble(parser.parse_args().root)
