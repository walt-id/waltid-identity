"""Run a wallet demo on a disposable simulator, recovering one known XCTest startup stall."""

from contextlib import contextmanager
from threading import Thread
import json
import os
from pathlib import Path
import re
import shutil
import signal
import subprocess
import sys
import tempfile

from mobile_payment_profiles import serve_profiles
from verify_test_results import NATIVE_RECOVERY_SKIPS, EUDI_EHIC_SKIPS


STALL = ("The test runner crashed while preparing to run tests: "
         "iosAppUITests-Runner at -[XCTWaiter(StallHandling) handleStalledWait:]")


def clean_units(node, allowed_skips):
    if node["nodeType"] == "Test Case":
        if node["result"] == "Skipped":
            return node["nodeIdentifier"].removesuffix("()").replace("/", "#") in allowed_skips
        return node["result"] == "Passed" and not node.get("children")
    return (node["nodeType"] in ("Unit test bundle", "Test Suite")
            and node["result"] == "Passed" and bool(node["children"])
            and all(clean_units(child, allowed_skips) for child in node["children"]))


def stalled_runner(summary, tests, demo):
    """Return the runner PID only for a single synthetic failure before any UI case."""
    if summary["result"] != "Failed" or summary["failedTests"] != 1:
        return None
    failure, = summary["testFailures"]
    if failure["targetName"] != "iosAppUITests" or failure["failureText"] != STALL:
        return None
    match = re.fullmatch(r"iosAppUITests-Runner \((\d+)\) encountered an error", failure["testName"])
    if not match:
        return None
    plan, = tests["testNodes"]
    units, ui = plan["children"]
    skips = NATIVE_RECOVERY_SKIPS + EUDI_EHIC_SKIPS if demo == "native" else ()
    if (plan["nodeType"] != "Test Plan" or units["nodeType"] != "Unit test bundle" or units["name"] != "iosAppTests"
            or not clean_units(units, skips) or ui["nodeType"] != "UI test bundle"
            or ui["name"] != "iosAppUITests"):
        return None
    suite, = ui["children"]
    case, = suite["children"]
    if (suite["nodeType"] != "Test Suite" or suite["name"] != "System Failures"
            or case["nodeType"] != "Test Case"
            or case["name"] != failure["testName"] or case["result"] != "Failed"):
        return None
    return match.group(1)


def accessibility_timeout(log, pid):
    # Match the same waiter in the same process. Other XCTest waits can also stall.
    waiter = None
    for line in log.splitlines():
        if f"iosAppUITests-Runner[{pid}:" not in line:
            continue
        match = re.search(r"<XCTWaiter: (0x[0-9a-fA-F]+)> (.*)", line)
        if not match:
            continue
        address, event = match.groups()
        if event.startswith("entering wait loop"):
            waiter = address if "expectations: `loading Accessibility`" in event else None
        elif address == waiter and event.startswith("watchdog first trigger, notifying manager of timeout"):
            return True
    return False


def can_retry(bundle, demo):
    tool = ["xcrun", "xcresulttool"]
    try:
        def results(kind):
            return json.loads(subprocess.check_output(tool + ["get", "test-results", kind, "--path", bundle]))

        pid = stalled_runner(results("summary"), results("tests"), demo)
        if not pid:
            return False
        with tempfile.TemporaryDirectory() as tmp:
            diagnostics = Path(tmp) / "diagnostics"
            subprocess.run(tool + ["export", "diagnostics", "--path", bundle, "--output-path", diagnostics],
                           check=True)
            log, = diagnostics.rglob("Session-iosAppUITests-*.log")
            return accessibility_timeout(log.read_text(), pid)
    except (OSError, subprocess.CalledProcessError, ValueError, KeyError, TypeError, AttributeError) as error:
        print(f"Cannot confirm XCTest startup stall ({type(error).__name__}). Keeping original failure.")
        return False


@contextmanager
def serve_history():
    sys.path.insert(0, str(Path(__file__).resolve().parents[3] / "waltid-applications/mobile-e2e-fixtures"))
    from migration.issuer import migration_server

    with tempfile.TemporaryDirectory() as tmp, migration_server(0, Path(tmp) / "profiles.json") as server:
        worker = Thread(target=server.serve_forever, daemon=True)
        worker.start()
        try:
            yield f"http://127.0.0.1:{server.server_port}"
        finally:
            server.shutdown()
            worker.join()


def report_destination(simulator):
    """Report what Xcode sees without dumping other devices or changing the test result."""
    try:
        output = subprocess.check_output(
            ["xcrun", "xcdevice", "list", "--timeout", "3"], text=True, timeout=10, stderr=subprocess.PIPE
        )
        devices = json.loads(output)
        device = next((item for item in devices if item.get("identifier") == simulator), None)
        if device is None:
            print("Xcode destination: booted simulator missing from xcdevice list", flush=True)
        else:
            print(f"Xcode destination: available={device.get('available')}, "
                  f"OS={device.get('operatingSystemVersion')}, architecture={device.get('architecture')}", flush=True)
    except (OSError, subprocess.SubprocessError, ValueError, TypeError, AttributeError) as error:
        print(f"Cannot query Xcode destination ({type(error).__name__})", flush=True)


def run_demo(demo, device, os_version, args):
    bundle = Path("TestResults.xcresult")
    simctl = ["xcrun", "simctl"]
    runtime = "com.apple.CoreSimulator.SimRuntime.iOS-" + os_version.replace(".", "-")

    def attempt():
        simulator = subprocess.check_output(
            simctl + ["create", f"{demo.capitalize()} wallet CI", device, runtime], text=True
        ).strip()
        try:
            subprocess.run(simctl + ["bootstatus", simulator, "-b"], check=True)
            report_destination(simulator)
            result = subprocess.run(["xcodebuild", *args, "-destination", f"platform=iOS Simulator,id={simulator}",
                                     "-resultBundlePath", bundle], env=env)
            if result.returncode == 70:
                print("Xcode exited 70. Rechecking the destination before cleanup.", flush=True)
                report_destination(simulator)
            return result.returncode
        finally:
            subprocess.run(simctl + ["delete", simulator], check=True)

    # Keep one snapshot across startup recovery and unwind both resources on SIGTERM.
    with serve_profiles() as port, serve_history() as history:
        url = f"http://127.0.0.1:{port}/transaction-data-profiles"
        env = {**os.environ, "TEST_RUNNER_TRANSACTION_DATA_PROFILES_URL": url,
               "TEST_RUNNER_WALLET_HISTORY_FIXTURE_URL": history}
        status = attempt()
        if status != 65 or args[0] != "test-without-building" or not can_retry(bundle, demo):
            return status

        # Keep the first bundle outside JUnit discovery. The complete rerun must pass normal reporting.
        first = Path(os.environ["RUNNER_TEMP"]) / "ios-startup" / demo / "First.xcresult"
        first.parent.mkdir(parents=True, exist_ok=False)
        shutil.move(bundle, first)
        print("XCTest stalled loading Accessibility before UI tests. Retrying once on a fresh simulator.", flush=True)
        return attempt()


if __name__ == "__main__":
    # run-ios-phase signals the whole process group. Unwind the simulator cleanup on cancellation.
    def terminate(signum, frame):
        raise SystemExit(128 + signum)

    signal.signal(signal.SIGTERM, terminate)
    sys.exit(run_demo(*sys.argv[1:4], sys.argv[4:]))
