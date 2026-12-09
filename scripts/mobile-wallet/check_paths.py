"""Reject developer paths in a local Maven tree, including nested ZIP members."""

from io import BytesIO
from pathlib import Path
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


def check_paths(repository):
    if not repository.is_dir() or repository.is_symlink():
        raise ValueError(f"expected a Maven repository directory at {repository}")
    archives = 0
    hits = []
    for path in inputs(repository):
        archives += path.suffix.lower() in ARCHIVES
        hits.extend(inspect(str(path.relative_to(repository)), path.read_bytes()))
    if hits:
        raise ValueError("developer paths in " + ", ".join(hits))
    if not archives:
        raise ValueError("no Maven archives to inspect")
