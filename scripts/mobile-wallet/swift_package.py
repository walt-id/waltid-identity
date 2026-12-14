"""Assemble the public Swift source package from the clean release export."""
import argparse
import json
from pathlib import Path
import re
import runpy
import shutil
from string import Template
import subprocess
import tempfile

from check_paths import MARKERS, inputs
from maven import require, require_alpha

SDK = Path("waltid-libraries/protocols/waltid-wallet-sdk-ios")
TEMPLATES = Path(__file__).resolve().parent / "swift"
DISTRIBUTION = "walt-id/waltid-wallet-sdk-ios"
GENERATED = ("Package.swift", "Sources", "LICENSE", "NOTICE.md", "THIRD-PARTY-NOTICE.md", "LICENSES", "README.md")


def manifest(version, checksum, sqlcipher, repository):
    require_alpha(version)
    require(repository == DISTRIBUTION, "Unexpected Swift package repository")
    require(re.fullmatch("[a-f0-9]{64}", checksum), "Expected a SwiftPM checksum")
    require(re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", sqlcipher), "Expected an exact SQLCipher version")
    template = Template((TEMPLATES / "Package.swift.in").read_text())
    return template.substitute(version=version, checksum=checksum, sqlcipher=sqlcipher, repository=repository)


def dump(directory):
    return json.loads(subprocess.check_output(["swift", "package", "dump-package"], cwd=directory))


def verify_manifest(development, release):
    require(release["name"] == development["name"] == "WalletSDK"
            and release["products"] == development["products"] and len(release["products"]) == 6,
            "Release products differ from the Swift facade")
    require(release["platforms"] == [dict(options=[], platformName="ios", version="18.5")],
            "Unexpected Swift deployment target")
    require(release["dependencies"] == [dependency for dependency in development["dependencies"]
                                        if dependency["sourceControl"][0]["identity"] == "sqlcipher.swift"],
            "Release must use the same SQLCipher dependency and no development plugins")
    source = [target for target in development["targets"] if target["type"] not in ("binary", "test")]
    require([target for target in release["targets"] if target["name"] != "WalletCore"] == source,
            "Release targets or linkage differ from the Swift facade")


def package(source, output, version, revision, checksum, repository):
    require(re.fullmatch("[a-f0-9]{40}", revision), "Expected the full Identity revision")
    sdk = source / SDK
    pins = json.loads((sdk / "Package.resolved").read_text())["pins"]
    sqlcipher, = [pin["state"]["version"] for pin in pins if pin["identity"] == "sqlcipher.swift"]
    swift = manifest(version, checksum, sqlcipher, repository)
    output.mkdir()
    (output / "Package.swift").write_text(swift)
    readme = Template((TEMPLATES / "README.md.in").read_text())
    (output / "README.md").write_text(readme.substitute(version=version, revision=revision, repository=repository))
    shutil.copytree(sdk / "Sources", output / "Sources")
    for name in ("LICENSE", "NOTICE.md", "THIRD-PARTY-NOTICE.md"):
        shutil.copyfile(source / name, output / name)
    shutil.copytree(source / "build-logic/src/main/resources/license-texts", output / "LICENSES")
    shutil.copyfile(TEMPLATES / "SQLCipher.md", output / "LICENSES/SQLCipher.md")
    verify_manifest(dump(sdk), dump(output))


def check_distribution_paths(name, data):
    if name == "WalletCore":
        # The prebuilt OpenSSL dependency embeds its default resource directory.
        # Exclude only these literals from inspection. Never rewrite the library bytes.
        data = re.sub(rb'/Users/runner/\.conan2/p/b/opens[0-9a-f]{13}/p/res'
                      rb'(?:/(?:certs|private|ct_log_list\.cnf|cert\.pem))?(?=["\x00])', b'', data)
    require(not any(marker in data for marker in MARKERS + (b"/tmp/",)), f"Development path in {name}")


def exported_symbols(binary):
    return sorted(subprocess.check_output(["xcrun", "nm", "-gjU", binary]).splitlines())


def archive_core(source, output):
    # Reuse the production CI slice checks. Fixture frameworks live under other paths.
    core = runpy.run_path(str(source / ".github/scripts/mobile-ci/wallet-core-artifact.py"))
    framework = source / core["FRAMEWORK"]
    core["inventory"](framework)
    with tempfile.TemporaryDirectory() as work:
        # Leave the build products intact for DocC. Swift source locations and debug
        # symbols record absolute paths from the compiler and its dependencies.
        staged = Path(work) / framework.name
        shutil.copytree(framework, staged, ignore=shutil.ignore_patterns("*.swiftsourceinfo"))
        for binary in staged.glob("*/WalletCore.framework/WalletCore"):
            kind = subprocess.check_output(["file", "-b", binary], text=True)
            require("ar archive" in kind, "Expected static WalletCore")
            symbols = exported_symbols(binary)
            subprocess.run(["xcrun", "strip", "-x", "-S", "-D", binary], check=True)
            require(symbols and exported_symbols(binary) == symbols, "Stripping changed exported WalletCore symbols")
        core["inventory"](staged)
        for path in inputs(staged):
            check_distribution_paths(path.name, path.read_bytes())
        subprocess.run(["ditto", "-c", "-k", "--norsrc", "--keepParent", staged, output], check=True)
    return subprocess.check_output(["swift", "package", "compute-checksum", output], text=True).strip()


def distribution_commit(source, output, checkout, version, revision, checksum, repository):
    """Pin the proposed SwiftPM commit without changing any public ref."""
    require(repository == DISTRIBUTION, "Unexpected Swift package repository")
    url = f"https://github.com/{repository}.git"
    refs = subprocess.check_output(["git", "ls-remote", url, f"refs/tags/{version}",
                                    f"refs/tags/walletcore-{version}"], text=True)
    require(not refs, "SwiftPM or WalletCore version already exists")
    subprocess.run(["git", "clone", "--single-branch", "--no-tags", "--branch", "main", url, checkout], check=True)

    def git(*args):
        return subprocess.check_output(["git", "-C", checkout, *args], text=True).strip()

    base = git("rev-parse", "HEAD")
    with tempfile.TemporaryDirectory() as work:
        generated = Path(work) / "waltid-wallet-sdk-ios"
        package(source, generated, version, revision, checksum, repository)
        # SwiftPM creates .build while inspecting the manifest. Never transfer its scratch files.
        # Only replace generated content in this new throwaway clone. Preserve repository administration.
        git("rm", "-r", "--ignore-unmatch", "--", *GENERATED)
        for name in GENERATED:
            shutil.move(generated / name, checkout / name)
        git("add", "--", *GENERATED)
    git("-c", "user.name=github-actions[bot]", "-c", "user.email=41898282+github-actions[bot]@users.noreply.github.com",
        "commit", "-m", f"Distribute Wallet SDK {version} from Identity {revision}")
    commit = git("rev-parse", "HEAD")
    git("bundle", "create", str(output / "package.bundle"), "HEAD", "^" + base)
    record = dict(version=version, revision=revision, repository=repository, base=base, commit=commit,
                  checksum=checksum, xcode=subprocess.check_output(["xcodebuild", "-version"], text=True).strip())
    (output / "package.json").write_text(json.dumps(record, indent=2) + "\n")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--version", required=True)
    parser.add_argument("--revision", required=True)
    parser.add_argument("--repository", required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    args.output.mkdir()
    digest = archive_core(Path.cwd(), args.output / "WalletCore.zip")
    distribution_commit(Path.cwd(), args.output, Path.cwd().parent / "waltid-wallet-sdk-ios",
                        args.version, args.revision, digest, args.repository)
    print(f"WalletCore.zip SHA-256 {digest}")
