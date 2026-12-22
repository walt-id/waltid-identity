"""Pin public API cross-links inside both versioned sites before archiving."""
import argparse
import json
from pathlib import Path

from maven import require, require_alpha


def prepare(root, version):
    require_alpha(version)
    kotlin = root / "html" / version / "wallet-mobile"
    swift = root / "ios-html" / version
    require((kotlin / "index.html").is_file(), "Missing Dokka entry point")
    for module in ("walletsdk", "walletsdkkeychainrecovery", "walletsdkenterprisecustody"):
        page = swift / f"data/documentation/{module}.json"
        require(page.is_file()
                and (swift / f"documentation/{module}/index.html").is_file(),
                f"Missing DocC module {module}")
        platforms = json.loads(page.read_text())["metadata"]["platforms"]
        require([p.get("introducedAt") for p in platforms if p["name"] == "iOS"] == ["18.5"],
                f"DocC minimum for {module} differs from the Swift package")
    for directory in (kotlin, swift):
        for path in directory.rglob("*"):
            if path.suffix not in (".html", ".json") or not path.is_file():
                continue
            original = path.read_text()
            updated = original
            for host, prefix in (("sdk.docs.walt.id", "wallet-mobile/"), ("ios-sdk.docs.walt.id", "documentation/")):
                source = f"https://{host}/{prefix}"
                target = f"https://{host}/{version}/{prefix}"
                updated = updated.replace(source, target)
                if path.suffix == ".json":
                    # DocC can escape slashes in identifiers and URLs but leave reference keys unescaped.
                    updated = updated.replace(source.replace("/", r"\/"), target.replace("/", r"\/"))
            if updated != original:
                path.write_text(updated)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("sites", type=Path)
    parser.add_argument("version")
    args = parser.parse_args()
    prepare(args.sites, args.version)
