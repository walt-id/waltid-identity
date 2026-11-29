#!/usr/bin/env python3
"""Run a command with a disposable migration issuer on loopback or one Android test device."""
import argparse
import os
import subprocess
import sys
import tempfile
import time
from pathlib import Path
from urllib.request import urlopen

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--port", type=int, default=18740)
parser.add_argument("--loopback", action="store_true", help="Use the host loopback interface without Android forwarding")
parser.add_argument("--serial", default=os.environ.get("ANDROID_SERIAL"))
parser.add_argument("command", nargs=argparse.REMAINDER)
options = parser.parse_args()
command = options.command
if command[:1] == ["--"]:
    command = command[1:]
if not command:
    parser.error("provide a test command after --")
adb = ["adb", "-s", options.serial] if options.serial else ["adb"]
port = options.port
mapping = f"tcp:{port}"
with tempfile.TemporaryDirectory(prefix="wallet-migration-") as directory:
    profiles = Path(directory) / "profiles.json"
    issuer = subprocess.Popen([sys.executable, str(Path(__file__).with_name("issuer.py")),
                               "--port", str(port), "--profiles", str(profiles)])
    forwarded = False
    try:
        for _ in range(100):
            if issuer.poll() is not None:
                raise RuntimeError(f"Migration fixture could not start on port {port}")
            if profiles.exists():
                with urlopen(f"http://localhost:{port}/profiles", timeout=3) as response:
                    if response.read() == profiles.read_bytes():
                        break
            time.sleep(0.1)
        else:
            raise RuntimeError("Timed out starting the migration fixture")
        if not options.loopback:
            subprocess.run([*adb, "reverse", "--no-rebind", mapping, mapping], check=True)
            forwarded = True
        raise SystemExit(subprocess.call(command, env={**os.environ, "WALLET_MIGRATION_PROFILES_FILE": str(profiles)}))
    finally:
        if forwarded:
            subprocess.run([*adb, "reverse", "--remove", mapping], check=False)
        issuer.terminate()
        issuer.wait()
