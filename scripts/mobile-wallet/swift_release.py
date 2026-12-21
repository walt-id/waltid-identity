"""Promote a qualified Swift package without rebuilding it or moving existing tags."""
import argparse
import json
import os
from pathlib import Path
import subprocess

from candidate import file_digest, require_commit, validate_dispatch
from maven import require
from swift_package import DISTRIBUTION, GENERATED

IDENTITY = "walt-id/waltid-identity"


def command(*args):
    return subprocess.check_output(args, text=True).strip()


def remote(repository, ref):
    line = command("git", "ls-remote", "--refs", f"https://github.com/{repository}.git", ref)
    if line:
        sha, name = line.split()
        require(name == ref, "Unexpected remote ref")
        return sha


def ensure_tag(repository, name, commit):
    ref = "refs/tags/" + name
    current = remote(repository, ref)
    if current is None:
        command("gh", "api", "--method", "POST", f"repos/{repository}/git/refs",
                "-f", f"ref={ref}", "-f", f"sha={commit}")
        current = remote(repository, ref)
    require(current == commit, f"Unexpected {repository} tag {name}")


def check_bundle(checkout, bundle, base, commit):
    def git(*args):
        return command("git", "-C", checkout, *args)

    tip = git("rev-parse", "HEAD")
    require(tip in (base, commit), "Distribution main changed since preparation")
    for workflow in ("build.yml", "release.yml"):
        require(not git("ls-tree", "HEAD", "--", ".github/workflows/" + workflow),
                "Retire the previous distribution workflows before publication")
    git("fetch", "--no-tags", bundle.resolve(), "HEAD")
    require(git("rev-parse", "FETCH_HEAD") == commit and git("show", "-s", "--format=%P", commit) == base,
            "Expected the approved single distribution commit")
    paths = git("diff", "--no-renames", "--name-only", "-z", base, commit).split("\0")
    require(all(path.split("/", 1)[0] in GENERATED for path in paths if path),
            "Only generated distribution files may change")
    return tip


def find_release(tag):
    pages = json.loads(command("gh", "api", "--paginate", "--slurp",
                               f"repos/{DISTRIBUTION}/releases?per_page=100"))
    matches = [r for page in pages for r in page if r["tag_name"] == tag]
    require(len(matches) <= 1, "Ambiguous WalletCore releases")
    return matches[0] if matches else None


def inspect_release(release, commit, assets, binary_tip, package_tip):
    require(package_tip in (None, commit), "Unexpected SwiftPM version tag")
    if release is None:
        require(not binary_tip and not package_tip, "Tags already exist without the approved release")
        return set(assets)
    require(release["target_commitish"] == commit and release["prerelease"],
            "Unexpected WalletCore release target")
    seen = set()
    missing = set(assets)
    for asset in release["assets"]:
        name = asset["name"]
        error = f"Unexpected release asset {name}"
        require(name in assets and name not in seen, error)
        seen.add(name)
        if asset["state"] == "starter":
            # A failed GitHub upload can reserve the name without storing any bytes.
            require(release["draft"] and not release.get("immutable") and asset.get("size") == 0
                    and asset.get("digest") is None and type(asset.get("id")) is int and asset["id"] > 0, error)
        else:
            require(asset["state"] == "uploaded" and asset.get("digest") == "sha256:" + assets[name], error)
            missing.remove(name)
    if release["draft"]:
        require(not binary_tip and not package_tip, "Tags appeared before publishing the draft")
    else:
        require(binary_tip == commit and release.get("immutable") and not missing,
                "Expected a complete immutable release at the approved commit")
    return missing


def promote(root, record, approval, tag_only):
    version, commit = record["version"], record["swift_commit"]
    tag = "walletcore-" + version
    archive = f"WalletSDK-{version}-static-sites.tar.gz"
    assets = {name: record["files"]["apple/" + name] for name in ("WalletCore.zip", archive)}
    assets["candidate.json"] = approval

    def state():
        release = find_release(tag)
        missing = inspect_release(release, commit, assets, remote(DISTRIBUTION, "refs/tags/" + tag),
                                  remote(DISTRIBUTION, "refs/tags/" + version))
        if release and release["draft"]:
            require(approval in release["body"], "Draft belongs to a different candidate")
        return release, missing

    release, missing = state()
    if tag_only:
        require(release and not release["draft"], "WalletCore must be public first")
        ensure_tag(DISTRIBUTION, version, commit)
        return

    apple = root / "apple"
    for name in ("package.bundle", "package.json", "WalletCore.zip", archive):
        require(file_digest(apple / name) == record["files"]["apple/" + name], f"Changed {name}")
    package = json.loads((apple / "package.json").read_text())
    require(package["commit"] == commit and package["repository"] == DISTRIBUTION,
            "Wrong package commit or repository")
    checkout = Path("distribution")
    tip = check_bundle(checkout, apple / "package.bundle", package["base"], commit)
    require(tip == remote(DISTRIBUTION, "refs/heads/main"), "Distribution main changed during publication")
    if tip != commit:
        require(not release, "Release exists without the distribution commit")
        command("git", "-C", checkout, "push", "origin", f"{commit}:refs/heads/main")
        require(remote(DISTRIBUTION, "refs/heads/main") == commit, "Distribution push failed")
    if release is None:
        command("gh", "release", "create", tag, "--repo", DISTRIBUTION, "--target", commit,
                "--draft", "--prerelease", "--title", f"WalletCore {version}",
                "--notes", f"Evaluation alpha from walt-id/waltid-identity@{record['revision']}. Candidate SHA-256 {approval}.")
        release, missing = state()
    require(release, "Missing WalletCore release")
    if release["draft"]:
        for asset in release["assets"]:
            if asset["state"] != "starter":
                continue
            current, _ = state()
            require(current and current["draft"] and current["id"] == release["id"]
                    and asset in current["assets"], "Draft changed before retrying an empty upload")
            command("gh", "api", "--method", "DELETE", f"repos/{DISTRIBUTION}/releases/assets/{asset['id']}")
            current, missing = state()
            require(current and current["draft"] and current["id"] == release["id"]
                    and all(a["name"] != asset["name"] for a in current["assets"]), "Placeholder was not removed")
        for name in sorted(missing):
            asset = (root if name == "candidate.json" else apple) / name
            command("gh", "release", "upload", tag, asset, "--repo", DISTRIBUTION)
        current, missing = state()
        require(current and current["id"] == release["id"] and current["draft"] and not missing,
                "Draft changed during upload")
        command("gh", "api", "--method", "PATCH", f"repos/{DISTRIBUTION}/releases/{release['id']}",
                "-F", "draft=false", "-f", "make_latest=false")
        release, _ = state()
        require(release and not release["draft"], "WalletCore release still pending")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("step", choices=("binary", "swift-tag", "source-tag"))
    args = parser.parse_args()
    root = Path("candidate")
    approval = os.environ["APPROVAL"]
    require(file_digest(root / "candidate.json") == approval, "Candidate differs from approval")
    record = json.loads((root / "candidate.json").read_text())
    validate_dispatch("prepare", record["version"], record["revision"], "", "")
    require_commit(record["swift_commit"])
    if args.step == "source-tag":
        ensure_tag(IDENTITY, "mobile-wallet/" + record["version"], record["revision"])
    else:
        promote(root, record, approval, args.step == "swift-tag")


if __name__ == "__main__":
    main()
