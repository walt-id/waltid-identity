#!/usr/bin/env python3
"""Exercise the delivered, R8-optimized split APKs against the loopback issuer on one disposable emulator."""
import argparse
import hashlib
import json
import subprocess
import time
from pathlib import Path
from urllib.request import urlopen

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--apks", required=True, type=Path)
parser.add_argument("--bundletool-classpath", required=True, type=Path)
parser.add_argument("--device", required=True)
parser.add_argument("--output", required=True, type=Path)
args = parser.parse_args()
if not args.device.startswith("emulator-"):
    parser.error("Choose a disposable emulator for the synthetic wallet")
package = "id.walt.persistence.consumer"
adb = ["adb", "-s", args.device]

def command(*parts):
    return subprocess.check_output([*adb, *parts], text=True, stderr=subprocess.STDOUT).strip()

def counts():
    with urlopen("http://localhost:18760/counts", timeout=5) as stream:
        return json.load(stream)

def operation(name, expected):
    command("shell", "am", "start", "-S", "-W", "-n", package + "/.WalletActivity", "--es", "operation", name)
    for _ in range(90):
        pid = subprocess.run([*adb, "shell", "pidof", package], text=True, capture_output=True).stdout.strip()
        if pid:
            output = command("logcat", "-d", "--pid=" + pid, "-s", "WalletPersistenceQA:I", "-v", "raw")
            lines = [line.strip() for line in output.splitlines() if line and not line.startswith("-")]
            if lines:
                if lines[-1] != expected:
                    raise RuntimeError(f"{name}: {lines[-1]}")
                return {"operation": name, "result": expected, "process": int(pid)}
        time.sleep(0.5)
    raise RuntimeError(f"No completion from {name}")

command("shell", "input", "keyevent", "KEYCODE_HOME")
subprocess.run(["java", "-cp", args.bundletool_classpath.read_text().strip(),
                "com.android.tools.build.bundletool.BundleToolMain", "install-apks",
                "--apks=" + str(args.apks.resolve()), "--device-id=" + args.device], check=True)
operations = [operation("Erase", "Erased")]
before = counts()
for name, expected in [("Receive", "Received 1"), ("Count", "Stored 1"), ("Present", "Presented"), ("Erase", "Erased"), ("Count", "Stored 0")]:
    operations.append(operation(name, expected))
after = counts()
assert after["issued"][len(before["issued"]):] == ["pid"] and after["verified"] == before["verified"] + 1
paths = [line.removeprefix("package:") for line in command("shell", "pm", "path", package).splitlines()]
size = sum(int(command("shell", "stat", "-c", "%s", path)) for path in paths)
args.output.write_text(json.dumps({"apkSetSHA256": hashlib.sha256(args.apks.read_bytes()).hexdigest(),
    "deviceABI": command("shell", "getprop", "ro.product.cpu.abi"), "installedAPKBytes": size,
    "installedSplits": [Path(path).name for path in paths], "operations": operations,
    "issued": 1, "acceptedByVerifier": 1}, indent=2) + "\n")
