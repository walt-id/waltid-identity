from contextlib import nullcontext, redirect_stdout
import io
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch
from urllib.request import urlopen

import run_ios_demo as runner


class DemoRecoveryTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.addCleanup(os.chdir, Path.cwd())
        os.chdir(self.root)
        self.statuses = [65, 0]
        self.builds = []
        self.profile_urls = []
        self.deleted = []
        self.destinations = []
        self.probes = []
        self.args = ["test-without-building", "-testProductsPath", "native.xctestproducts", "-skip-testing:Excluded"]
        name = "iosAppUITests-Runner (42) encountered an error"
        self.summary = {"result": "Failed", "failedTests": 1, "testFailures": [{
            "targetName": "iosAppUITests", "testName": name,
            "failureText": "The test runner crashed while preparing to run tests: "
                           "iosAppUITests-Runner at -[XCTWaiter(StallHandling) handleStalledWait:]",
        }]}
        self.unit = {"nodeType": "Test Case", "result": "Passed"}
        self.ui = [{"nodeType": "Test Case", "name": name, "result": "Failed"}]
        self.tests = {"testNodes": [{"nodeType": "Test Plan", "children": [
            {"name": "iosAppTests", "nodeType": "Unit test bundle", "result": "Passed", "children": [self.unit]},
            {"name": "iosAppUITests", "nodeType": "UI test bundle",
             "children": [{"nodeType": "Test Suite", "name": "System Failures", "children": self.ui}]},
        ]}]}
        self.log = ("iosAppUITests-Runner[42:1] <XCTWaiter: 0xab> entering wait loop for 70.00s "
                    "with expectations: `loading Accessibility`\n"
                    "iosAppUITests-Runner[42:2] <XCTWaiter: 0xab> watchdog first trigger, notifying manager of timeout")

    def output(self, command, **kwargs):
        if command[:3] == ["xcrun", "simctl", "create"]:
            return f"sim{len(self.builds)}"
        if command[:3] == ["xcrun", "xcdevice", "list"]:
            self.assertGreater(kwargs["timeout"], 0)
            self.probes.append((len(self.builds), len(self.deleted)))
            return json.dumps(self.destinations)
        self.assertEqual(command[:4], ["xcrun", "xcresulttool", "get", "test-results"])
        return json.dumps({"summary": self.summary, "tests": self.tests}[command[4]])

    def execute(self, command, **kwargs):
        if command[0] == "xcodebuild":
            url = kwargs["env"]["TEST_RUNNER_TRANSACTION_DATA_PROFILES_URL"]
            self.assertEqual(kwargs["env"]["TEST_RUNNER_WALLET_HISTORY_FIXTURE_URL"], "http://127.0.0.1:1234")
            self.profile_urls.append(url)
            with urlopen(url, timeout=5) as response:
                self.assertEqual(response.read(), b'[{"type":"example"}]')
            bundle = Path(command[command.index("-resultBundlePath") + 1])
            bundle.mkdir()
            self.builds.append(command)
            (bundle / "attempt").write_text(str(len(self.builds)))
            return subprocess.CompletedProcess(command, self.statuses.pop(0))
        if command[:4] == ["xcrun", "xcresulttool", "export", "diagnostics"]:
            directory = Path(command[-1])
            directory.mkdir()
            if self.log:
                (directory / "Session-iosAppUITests-example.log").write_text(self.log)
        elif command[2] == "delete":
            self.deleted.append(command[-1])
        else:
            self.assertEqual(command[2], "bootstatus")

    def run_demo(self, demo="native"):
        with patch.dict(os.environ, RUNNER_TEMP=str(self.root / "temp")), \
                patch.object(subprocess, "check_output", self.output), patch.object(subprocess, "run", self.execute), \
                patch.object(runner, "serve_history", return_value=nullcontext("http://127.0.0.1:1234")), \
                patch("mobile_payment_profiles.build_opener") as opener:
            opener.return_value.open.return_value = io.BytesIO(b'[{"type":"example"}]')
            result = runner.run_demo(demo, "iPhone 17", "27.0", self.args)
            opener.return_value.open.assert_called_once()
            return result

    def test_compose_uses_one_live_catalogue_across_attempts(self):
        self.assertEqual(self.run_demo("compose"), 0)
        self.assertEqual(len(self.profile_urls), 2)
        self.assertEqual(self.profile_urls[0], self.profile_urls[1])
        self.assertEqual(self.deleted, ["sim0", "sim1"])

    def test_reuses_products_and_selectors_on_new_device_and_preserves_both_results(self):
        self.unit.update(result="Skipped", nodeIdentifier="WalletIdentityRecoveryIntegrationTests/"
                         "testAuthenticatedOrdinaryKeychainRecoveryPreservesOriginalIdentity()")
        self.assertEqual(self.run_demo(), 0)
        self.assertEqual(self.deleted, ["sim0", "sim1"])
        for index, command in enumerate(self.builds):
            self.assertEqual(command[1:1 + len(self.args)], self.args)
            self.assertIn(f"platform=iOS Simulator,id=sim{index}", command)
        self.assertEqual(Path("temp/ios-startup/native/First.xcresult/attempt").read_text(), "1")
        self.assertEqual(Path("TestResults.xcresult/attempt").read_text(), "2")

    def test_destination_is_checked_before_execution_and_again_on_exit_70(self):
        self.statuses = [70]
        self.destinations = [
            {"identifier": "personal-device", "name": "private", "available": False},
            {"identifier": "sim0", "operatingSystemVersion": "27.2", "available": True},
        ]
        with redirect_stdout(io.StringIO()) as log:
            self.assertEqual(self.run_demo(), 70)
        # One probe before xcodebuild, one after the failure, both before deletion.
        self.assertEqual(self.probes, [(0, 0), (1, 0)])
        self.assertEqual(log.getvalue().count("available=True, OS=27.2"), 2)
        self.assertNotIn("private", log.getvalue())
        self.assertNotIn("personal-device", log.getvalue())
        self.assertEqual(self.deleted, ["sim0"])
        self.assertEqual(len(self.builds), 1)

    def test_absent_destination_preserves_xcode_result(self):
        self.statuses = [0]
        with redirect_stdout(io.StringIO()) as log:
            self.assertEqual(self.run_demo(), 0)
        self.assertEqual(self.probes, [(0, 0)])
        self.assertIn("missing from xcdevice list", log.getvalue())
        self.assertEqual(self.deleted, ["sim0"])

    def test_unavailable_device_inventory_is_diagnostic_only(self):
        with patch.object(subprocess, "check_output", side_effect=subprocess.TimeoutExpired("xcdevice", 10)), \
                redirect_stdout(io.StringIO()) as log:
            runner.report_destination("sim0")
        self.assertIn("TimeoutExpired", log.getvalue())

    def test_cancellation_does_not_retry_even_with_stall_evidence(self):
        self.statuses = [143]
        self.assertEqual(self.run_demo(), 143)
        self.assertEqual(self.deleted, ["sim0"])

    def test_second_stall_stays_red(self):
        self.statuses = [65, 65]
        self.assertEqual(self.run_demo(), 65)
        self.assertEqual(len(self.builds), 2)

    def assert_no_retry(self):
        self.assertEqual(self.run_demo(), 65)
        self.assertEqual(self.deleted, ["sim0"])
        self.assertTrue(Path("TestResults.xcresult").exists())

    def test_started_ui_case_blocks_retry_even_if_it_passed(self):
        self.ui.append({"nodeType": "Test Case", "result": "Passed"})
        self.assert_no_retry()

    def test_unit_failure_blocks_retry(self):
        self.unit.update(result="Failed")
        self.assert_no_retry()

    def test_unexpected_skip_blocks_retry(self):
        self.unit.update(result="Skipped", nodeIdentifier="Other/testSkipped()")
        self.assert_no_retry()

    def test_missing_diagnostics_keep_original_failure(self):
        self.log = None
        self.assert_no_retry()

    def test_different_waiter_timing_out_is_not_accessibility_failure(self):
        self.log = self.log.replace("0xab> watchdog", "0xcd> watchdog")
        self.assert_no_retry()

    def test_other_runner_crash_is_not_retried(self):
        self.summary["testFailures"][0]["failureText"] = "Application crashed"
        self.assert_no_retry()
