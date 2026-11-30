#!/usr/bin/env python3
"""Check that an app and its extension load the same embedded Swift wallet runtime."""

import argparse
from pathlib import Path
import plistlib
import re
import subprocess


def image_linkage(image):
    output = subprocess.check_output(["xcrun", "otool", "-l", str(image)], text=True)
    commands = re.findall(
        r"^\s*cmd (LC_[A-Z_]+)\n\s*cmdsize \d+\n\s*(?:name|path) (.+?) \(offset \d+\)$",
        output, re.MULTILINE,
    )
    paths = [value for command, value in commands if command == "LC_RPATH"]
    dependencies = [
        value for command, value in commands
        if command.endswith("_DYLIB") and command != "LC_ID_DYLIB"
    ]
    return paths, dependencies


def expand_path(value, image, executable):
    anchor, _, suffix = value.partition("/")
    if anchor == "@loader_path":
        return image.parent / suffix
    if anchor == "@executable_path":
        return executable.parent / suffix
    if value.startswith("/"):
        return Path(value)
    return None


def bundle_executable(bundle):
    with (bundle / "Info.plist").open("rb") as info:
        return (bundle / plistlib.load(info)["CFBundleExecutable"]).resolve()


def loaded_images(bundle, app):
    executable = bundle_executable(bundle)
    visited = set()

    def visit(image, inherited):
        if image in visited or not image.is_relative_to(app):
            return
        visited.add(image)
        paths, dependencies = image_linkage(image)
        # An embedded image inherits the runpaths of the images that loaded it.
        expanded = [expand_path(path, image, executable) for path in paths]
        runpaths = [path for path in expanded if path is not None] + inherited
        for dependency in dependencies:
            if dependency.startswith("@rpath/"):
                relative = dependency.removeprefix("@rpath/")
                candidates = (path / relative for path in runpaths)
            else:
                candidates = (expand_path(dependency, image, executable),)
            for candidate in candidates:
                if candidate is None:
                    continue
                resolved = candidate.resolve()
                # Xcode can also point at build products outside the bundle.
                if resolved.is_relative_to(app) and resolved.is_file():
                    visit(resolved, runpaths)
                    break

    visit(executable, [])
    return visited


def defines_wallet_core(image):
    # Objective-C class definitions survive symbol stripping in a release archive.
    metadata = subprocess.check_output(["xcrun", "dyld_info", "-objc", str(image)], text=True)
    return re.search(r"^\s*@interface WalletCoreBase\s*:", metadata, re.MULTILINE) is not None


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("app", type=Path)
    parser.add_argument("extension", type=Path)
    args = parser.parse_args()
    app = args.app.resolve()
    extension = args.extension.resolve()
    frameworks = app / "Frameworks"
    if app not in extension.parents:
        raise SystemExit(f"{extension} is outside {app}")
    if any((extension / "Frameworks").glob("WalletSDK*.framework")):
        raise SystemExit(f"{extension.name} embeds a second copy of a wallet framework")
    app_images = loaded_images(app, app)
    extension_images = loaded_images(extension, app)
    consumer_images = app_images | extension_images
    consumer_images.update(bundle_executable(framework) for framework in frameworks.glob("WalletSDK*.framework"))
    for test_bundle in (app / "PlugIns").glob("*.xctest"):
        test = bundle_executable(test_bundle)
        consumer_images.add(test)
        consumer_images.update(path.resolve() for path in test_bundle.glob(f"{test.name}.debug.dylib"))
    owners = sorted(
        image for image in consumer_images if image.is_relative_to(app) and defines_wallet_core(image)
    )
    if len(owners) != 1:
        names = ", ".join(str(image.relative_to(app)) for image in owners) or "none"
        raise SystemExit(f"Expected one image defining WalletCore in {app.name}, found {names}")
    runtime = owners[0]
    if runtime.parent.parent != frameworks or runtime not in app_images & extension_images:
        raise SystemExit(f"{app.name} and {extension.name} must both load {runtime} from {frameworks}")
    print(f"{app.name} and {extension.name} load {runtime.relative_to(frameworks)}")


if __name__ == "__main__":
    main()
