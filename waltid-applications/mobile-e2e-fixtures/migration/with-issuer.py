#!/usr/bin/env python3
"""Run a command with a disposable migration issuer on loopback or one Android test device."""
import argparse
import os
import subprocess
import tempfile
from pathlib import Path
from threading import Thread
from urllib.request import urlopen

from issuer import migration_server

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
with tempfile.TemporaryDirectory(prefix="wallet-migration-") as directory:
    profiles = Path(directory) / "profiles.json"
    with migration_server(options.port, profiles) as server:
        mapping = f"tcp:{server.server_port}"
        Thread(target=server.serve_forever, daemon=True).start()
        forwarded = False
        try:
            with urlopen(f"{server.fixture.url}/profiles", timeout=3) as response:
                if response.read() != profiles.read_bytes():
                    raise RuntimeError(f"The profiles at {server.fixture.url} differ from this fixture's profiles")
            if not options.loopback:
                subprocess.run([*adb, "reverse", "--no-rebind", mapping, mapping], check=True)
                forwarded = True
            anchor = profiles.with_name("history.pem")
            anchor.write_text(server.fixture.history_verifier.anchor)
            raise SystemExit(subprocess.call(command, env={
                **os.environ,
                "WALLET_MIGRATION_PROFILES_FILE": str(profiles),
                "WALLET_HISTORY_TEST_CA_FILE": str(anchor),
            }))
        finally:
            server.shutdown()
            if forwarded:
                subprocess.run([*adb, "reverse", "--remove", mapping], check=False)
