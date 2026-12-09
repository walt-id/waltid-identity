#!/usr/bin/env python3
"""Reject developer paths in a local Maven tree, including nested ZIP members."""

import argparse
from io import BytesIO
from pathlib import Path
import sys
import zipfile

ARCHIVES = {".aar", ".jar", ".klib", ".zip"}
MARKERS = (
    b"/Users/", b"/home/", b"/root/", b"/var/folders/",
    b"\\Users\\", b".codex/worktrees/", str(Path.home()).encode() + b"/",
)


def inspect(name, data):
    if any(marker in data for marker in MARKERS):
        yield name
    stream = BytesIO(data)
    if Path(name).suffix.lower() in ARCHIVES or data.startswith(b"PK\x03\x04") or zipfile.is_zipfile(stream):
        try:
            with zipfile.ZipFile(stream) as archive:
                for member in archive.infolist():
                    if not member.is_dir():
                        yield from inspect(f"{name}!{member.filename}", archive.read(member))
        except (RuntimeError, zipfile.BadZipFile) as error:
            raise ValueError(f"cannot inspect {name}: {error}") from error


def inputs(directory):
    # iterdir propagates read errors that glob can silently skip.
    for path in sorted(directory.iterdir()):
        if path.is_symlink():
            raise ValueError(f"unexpected symlink at {path}")
        if path.is_dir():
            yield from inputs(path)
        elif path.is_file():
            yield path
        else:
            raise ValueError(f"unexpected repository entry at {path}")


def check(repository):
    files = archives = failures = 0
    if not repository.is_dir() or repository.is_symlink():
        raise ValueError(f"expected a Maven repository directory at {repository}")
    for path in inputs(repository):
        files += 1
        archives += path.suffix.lower() in ARCHIVES
        hits = list(inspect(str(path.relative_to(repository)), path.read_bytes()))
        failures += bool(hits)
        for hit in hits:
            print(f"developer path in {hit}", file=sys.stderr)
    print(f"Scanned {files} files ({archives} archives), found developer paths in {failures} files.")
    if not archives:
        raise ValueError("no Maven archives to inspect")
    return failures == 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("repository", type=Path)
    try:
        return 0 if check(parser.parse_args().repository) else 1
    except (OSError, ValueError) as error:
        parser.error(str(error))


if __name__ == "__main__":
    sys.exit(main())
