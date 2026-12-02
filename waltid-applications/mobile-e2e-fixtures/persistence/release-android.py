#!/usr/bin/env python3
"""Resolve a downstream Maven consumer into an empty Gradle home, build R8 release and inspect all splits."""
import argparse
import json
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

here = Path(__file__).resolve().parent
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("mode", choices=["builtin", "host"])
for option in ("repository", "output", "gradle", "bundletool-classpath", "aapt2"):
    parser.add_argument("--" + option, type=Path, required=True)
parser.add_argument("--version", default="1.0.0-SNAPSHOT")
args = parser.parse_args()
out = args.output.resolve()
out.mkdir(parents=True, exist_ok=True)
home = out / "gradle-home"
if home.exists() and any(home.iterdir()):
    parser.error("The dependency cache must be empty for a new measurement")
source = out / "consumer"
shutil.copytree(here / "android", source, ignore=shutil.ignore_patterns("build", ".gradle", ".kotlin", "local.properties"))
gradle = [str(args.gradle.resolve()), "--gradle-user-home", str(home), "--max-workers=3", "--console=plain",
          f"-Pbackend={args.mode}", f"-PwalletVersion={args.version}", f"-PwalletStagingRepository={args.repository.resolve()}"]
def run(command, filename):
    with (out / filename).open("w") as log:
        subprocess.run(command, cwd=source, stdout=log, stderr=subprocess.STDOUT, check=True)
run([*gradle, "--info", "dependencies", "--configuration", "releaseRuntimeClasspath"], "resolution.log")
if any(line.rstrip().endswith(" FAILED") for line in (out / "resolution.log").read_text().splitlines()):
    raise RuntimeError("Incomplete release resolution")
run([*gradle, "--info", "bundleRelease"], "release.log")
cache = home / "caches/modules-2/files-2.1"
downloads = [str(p.relative_to(cache)) for p in cache.rglob("*") if p.is_file()]
(out / "downloaded-files.json").write_text(json.dumps(sorted(downloads), indent=2))
aab = next((source / "build/outputs/bundle/release").glob("*.aab"))
bundletool = ["java", "-cp", args.bundletool_classpath.read_text().strip(), "com.android.tools.build.bundletool.BundleToolMain"]
apks = out / "delivered.apks"
with tempfile.TemporaryDirectory(prefix="wallet-persistence-signing-") as signing:
    keystore = Path(signing) / "fixture.p12"
    run(["keytool", "-genkeypair", "-noprompt", "-storetype", "PKCS12", "-keystore", str(keystore),
         "-alias", "fixture", "-keyalg", "RSA", "-keysize", "2048", "-validity", "1",
         "-dname", "CN=Wallet Persistence Fixture", "-storepass", "android", "-keypass", "android"], "test-signing.log")
    run([*bundletool, "build-apks", f"--bundle={aab}", f"--output={apks}", f"--aapt2={args.aapt2.resolve()}",
         f"--ks={keystore}", "--ks-key-alias=fixture", "--ks-pass=pass:android", "--key-pass=pass:android"], "bundletool.log")
run([*bundletool, "get-size", "total", f"--apks={apks}", "--dimensions=ABI"], "download-by-abi.csv")
inspect = here.parents[2] / ".github/scripts/mobile-ci/inspect-wallet-persistence.py"
run([sys.executable, str(inspect), args.mode, "android", "--graph", str(out / "resolution.log"), "--cache", str(home),
     "--bundle", str(aab), "--apk-sets", str(apks)], "inspection.json")
