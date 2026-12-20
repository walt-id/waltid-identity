"""Run each provider entry point in a fresh process on the Enterprise test emulator."""

import os
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
from contextlib import ExitStack
from pathlib import Path

APP = "id.walt.walletdemo.compose"
CLASS = "id.walt.walletdemo.compose.android.WalletProviderJourneyTest"
OUTPUTS = Path("waltid-applications/waltid-wallet-demo-compose/androidApp/build/outputs")
REPORT = OUTPUTS / "androidTest-results/provider/journeys.xml"


def adb(*args):
    return subprocess.check_output(["adb", *args], text=True).strip()


def run(fixture, api_port):
    if adb("shell", "getprop", "ro.kernel.qemu") != "1":
        raise RuntimeError("Use a disposable emulator")
    installed = adb("shell", "pm", "list", "packages").splitlines()
    if any("package:" + package in installed for package in (APP, APP + ".test")):
        raise RuntimeError("Use a clean emulator without the demo or its tests installed")

    captures = os.environ.get("WALLET_SCREENSHOTS")
    suite = ET.Element("testsuite", name=CLASS)
    REPORT.parent.mkdir(parents=True, exist_ok=True)
    with ExitStack() as cleanup:
        for package, apk in [(APP, "production/debug/androidApp-production-debug.apk"),
                             (APP + ".test", "androidTest/production/debug/androidApp-production-debug-androidTest.apk")]:
            adb("install", str(OUTPUTS / "apk" / apk))
            cleanup.callback(adb, "uninstall", package)

        for method in ("optOutKeepsRequiredAndOrdinaryIssuersDistinct", "chooseCustomProvider",
                       "coldOfferUsesSavedProvider", "coldCredentialManagerUsesSavedProvider"):
            print(f"Running {CLASS}#{method}", flush=True)
            adb("shell", "am", "force-stop", APP)
            result = adb("shell", "am", "instrument", "-w", "-r", "-e", "capture", str(bool(captures)).lower(),
                         "-e", "enterprise_fixture_base_url", fixture, "-e", "enterprise_issuance_ports", api_port,
                         "-e", "class", f"{CLASS}#{method}",
                         APP + ".test/androidx.test.runner.AndroidJUnitRunner")
            case = ET.SubElement(suite, "testcase", classname=CLASS, name=method)
            # A skip can also print OK (1 test). Require exactly one successful terminal status.
            statuses = re.findall(r"^INSTRUMENTATION_STATUS_CODE: (-?\d+)$", result, re.MULTILINE)
            passed = [status for status in statuses if int(status) <= 0] == ["0"] and "OK (1 test)" in result
            if not passed:
                # Raw instrumentation output can include offers and text input.
                frames = [line.strip() for line in result.splitlines() if line.strip().startswith("at id.walt.")]
                ET.SubElement(case, "failure", message=f"Instrumentation statuses {statuses}").text = "\n".join(frames)
            suite.set("tests", str(len(suite)))
            suite.set("failures", str(int(not passed)))
            ET.ElementTree(suite).write(REPORT)
            if not passed:
                raise RuntimeError(f"{method} did not pass. See {REPORT}")
            if method == "optOutKeepsRequiredAndOrdinaryIssuersDistinct":
                # Clear only our own installation between the two independent wallets.
                if adb("shell", "pm", "clear", APP) != "Success":
                    raise RuntimeError("Could not start a fresh wallet")
        if captures:
            Path(captures).mkdir(parents=True, exist_ok=True)
            adb("pull", f"/sdcard/Android/data/{APP}/files/.", captures)


if __name__ == "__main__":
    run(sys.argv[1], sys.argv[2])
