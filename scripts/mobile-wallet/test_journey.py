import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class ComposeJourneyTest(unittest.TestCase):
    def instrument(self, statuses, final=-1, exception="java.lang.AssertionError"):
        script = Path(__file__).parent / "qualification/journey.sh"
        lines = [f"INSTRUMENTATION_STATUS_CODE: {code}" for code in statuses]
        if -2 in statuses:
            lines += [f"INSTRUMENTATION_STATUS: stack={exception}: private offer",
                      "    at id.walt.walletdemo.Test.check(Test.kt:42)",
                      "    at id.walt.walletdemo.Test.check(Test.kt:42) private offer"]
        lines.append(f"INSTRUMENTATION_CODE: {final}")
        with tempfile.TemporaryDirectory() as work:
            adb = Path(work) / "adb"
            adb.write_text('#!/bin/sh\nif [ "$3" = shell ]; then echo "$OUTPUT"; fi\n')
            adb.chmod(0o700)
            env = dict(os.environ, PATH=work + os.pathsep + os.environ["PATH"], OUTPUT="\r\n".join(lines))
            return subprocess.run(["bash", script, "demo", work, "emulator-0000"], env=env,
                                  text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)

    def test_requires_exactly_one_success_and_a_complete_run(self):
        self.assertEqual(self.instrument([1, 0]).returncode, 0)
        for statuses in ([], [1, -3], [1, -2, 1, 0], [1, 0, 1, -1], [1, 0, 1, 0]):
            with self.subTest(statuses=statuses):
                self.assertNotEqual(self.instrument(statuses).returncode, 0)
        self.assertNotEqual(self.instrument([1, 0], final=0).returncode, 0)

    def test_failed_demo_reports_only_safe_locations_and_codes(self):
        failure = self.instrument([1, -2])
        self.assertNotEqual(failure.returncode, 0)
        self.assertIn("Test.kt:42", failure.stdout)
        self.assertNotIn("AssertionError", failure.stdout)
        self.assertNotIn("private offer", failure.stdout)

    def test_network_failure_reports_only_the_exception_class(self):
        failure = self.instrument([1, -2], exception="java.net.UnknownHostException")
        self.assertNotEqual(failure.returncode, 0)
        self.assertIn("stack=java.net.UnknownHostException", failure.stdout.splitlines())
        self.assertNotIn("private offer", failure.stdout)
