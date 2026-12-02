#!/usr/bin/env python3
"""Exercise the delivered, R8-optimized split APKs against the loopback issuer on one disposable emulator."""
import argparse
import hashlib
import json
import re
import subprocess
import time
import xml.etree.ElementTree as ET
import zipfile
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
    command("shell", "am", "force-stop", package)
    started = command("shell", "am", "start", "-W", "-f", "0x10008000",
                      "-n", package + "/.WalletActivity")
    if "Status: ok" not in started:
        raise RuntimeError(f"Android could not launch {name}: {started}")
    # Tap the visible release app once. Android may restore the launch intent during a package update.
    for _ in range(12):
        hierarchy = command("exec-out", "uiautomator", "dump", "/dev/tty").partition("</hierarchy>")
        if hierarchy[1]:
            tree = ET.fromstring(hierarchy[0] + hierarchy[1])
            button = next((n for n in tree.iter("node") if n.get("package") == package
                           and n.get("text", "").casefold() == name.casefold() and n.get("enabled") == "true"), None)
            if button is not None:
                left, top, right, bottom = map(int, re.findall(r"-?\d+", button.get("bounds")))
                command("shell", "input", "tap", str((left + right) // 2), str((top + bottom) // 2))
                break
        time.sleep(0.25)
    else:
        raise RuntimeError(f"Could not find the enabled {name} button")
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
    raise RuntimeError(f"No completion from {name}: {started}")

command("shell", "input", "keyevent", "KEYCODE_HOME")
if f"package:{package}" in command("shell", "pm", "list", "packages", package).splitlines():
    command("uninstall", package)
subprocess.run(["java", "-cp", args.bundletool_classpath.read_text().strip(),
                "com.android.tools.build.bundletool.BundleToolMain", "install-apks",
                "--apks=" + str(args.apks.resolve()), "--device-id=" + args.device], check=True)
operations = [operation("Erase", "Erased")]
before = counts()
for name, expected in [("Receive", "Received 1"), ("Count", "Stored 1"), ("Present", "Presented"), ("Erase", "Erased"), ("Count", "Stored 0")]:
    operations.append(operation(name, expected))
if len({op["process"] for op in operations}) != len(operations):
    raise RuntimeError("An operation reused a previous wallet process")
after = counts()
assert after["issued"][len(before["issued"]):] == ["pid"] and after["verified"] == before["verified"] + 1
paths = [line.removeprefix("package:") for line in command("shell", "pm", "path", package).splitlines()]
with zipfile.ZipFile(args.apks) as delivered:
    hashes = {}
    for entry in delivered.infolist():
        if entry.filename.endswith(".apk"):
            with delivered.open(entry) as stream:
                digest = hashlib.sha256()
                for block in iter(lambda: stream.read(1024 * 1024), b""):
                    digest.update(block)
                hashes[digest.hexdigest()] = entry.filename
installed = {}
for path in paths:
    digest = command("shell", "sha256sum", path).split()[0]
    if digest not in hashes:
        raise RuntimeError(f"Installed {Path(path).name} did not come from the supplied APK set")
    installed[Path(path).name] = {"deliveredEntry": hashes[digest], "sha256": digest}
size = sum(int(command("shell", "stat", "-c", "%s", path)) for path in paths)
args.output.write_text(json.dumps({"apkSetSHA256": hashlib.sha256(args.apks.read_bytes()).hexdigest(),
    "deviceABI": command("shell", "getprop", "ro.product.cpu.abi"), "installedAPKBytes": size,
    "installedSplits": installed, "operations": operations,
    "issued": 1, "acceptedByVerifier": 1}, indent=2) + "\n")
