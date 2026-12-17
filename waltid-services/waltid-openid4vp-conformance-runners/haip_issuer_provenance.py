"""Record Git input identities without persisting paths, diffs or configuration."""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys


def git(root, *args):
    return subprocess.check_output(["git", *args], cwd=root)


def source_state(root, separate_checkouts=()):
    commit = git(root, "rev-parse", "HEAD").decode().strip()
    # Full index object IDs identify staged content even if the working file changed again.
    staged = git(root, "diff", "--cached", "--raw", "--no-abbrev", "--no-renames", "-z", commit)
    changed = git(root, "diff", "--name-only", "--no-renames", "-z")
    untracked = git(root, "ls-files", "--others", "--exclude-standard", "-z")
    digest = hashlib.sha256(staged)
    dirty = bool(staged)
    for group, paths in ((b"working", changed), (b"untracked", untracked)):
        digest.update(group + b"\0")
        for name in paths.split(b"\0"):
            if not name:
                continue
            path = root / os.fsdecode(name)
            if group == b"untracked" and path in separate_checkouts:
                continue
            dirty = True
            digest.update(name + b"\0")
            if path.is_symlink():
                digest.update(b"link\0" + os.fsencode(os.readlink(path)) + b"\0")
            elif path.is_file():
                digest.update(b"executable" if path.stat().st_mode & 0o111 else b"file")
                content = hashlib.sha256()
                with path.open("rb") as stream:
                    for chunk in iter(lambda: stream.read(1024 * 1024), b""):
                        content.update(chunk)
                digest.update(content.digest())
            elif not path.exists():
                digest.update(b"deleted")
            else:
                raise ValueError("Cannot fingerprint an unexpected non-file source input")
    return {"commit": commit, "dirty": dirty, "changesSha256": digest.hexdigest() if dirty else None}


def record(directory, issuer, unified, suite):
    # A unified checkout contains separate repositories as untracked directories or links.
    separate = {issuer, suite, unified / "waltid-identity-enterprise", unified / "waltid-identity-enterprise-license"}
    sources = {"issuer": source_state(issuer), "unified": source_state(unified, separate),
               "suite": source_state(suite)}
    if sources["suite"]["dirty"]:
        raise ValueError("The suite must remain clean after building its JAR")
    for name in ("issuer", "unified"):
        (directory / f"{name}.sha").write_text(sources[name]["commit"] + "\n")
    (directory / "provenance.json").write_text(json.dumps(sources, indent=2) + "\n")


if __name__ == "__main__":
    record(*(Path(arg).absolute() for arg in sys.argv[1:]))
