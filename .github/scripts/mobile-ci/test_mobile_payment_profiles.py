import importlib
import io
import subprocess
import unittest
from unittest.mock import Mock, patch
from urllib.request import Request, urlopen

profiles = importlib.import_module("with-mobile-payment-profiles")


class MobilePaymentProfilesTests(unittest.TestCase):
    def test_serves_snapshot_and_preserves_first_failure(self):
        payload = b'[{"type":"example", "displayName":"Example"}]'
        for test_status, cleanup_status, expected in (
            (0, 0, 0), (23, 0, 23), (0, 8, 8), (23, 8, 23), (23, "timeout", 23),
        ):
            with self.subTest(test_status=test_status, cleanup_status=cleanup_status):
                host_port = None
                device_port = "1234"

                def reverse(args, **kwargs):
                    nonlocal host_port
                    self.assertEqual(args[1:3], ["reverse", "tcp:0"])
                    host_port = args[3].removeprefix("tcp:")
                    return device_port + "\n"

                def run(args, **kwargs):
                    if args[0] == "gradlew":
                        url = f"http://127.0.0.1:{device_port}/transaction-data-profiles"
                        self.assertEqual(args[1:], [f"-PtransactionDataProfiles.url={url}"])
                        with urlopen(f"http://127.0.0.1:{host_port}/transaction-data-profiles", timeout=5) as response:
                            self.assertEqual(response.headers.get_content_type(), "application/json")
                            self.assertEqual(response.read(), payload)
                        return subprocess.CompletedProcess(args, test_status)
                    self.assertEqual(args[1:], ["reverse", "--remove", f"tcp:{device_port}"])
                    if cleanup_status == "timeout":
                        raise subprocess.TimeoutExpired(args, 15)
                    return subprocess.CompletedProcess(args, cleanup_status)

                upstream = Mock()
                upstream.open.return_value = io.BytesIO(payload)
                with patch.object(profiles, "build_opener", return_value=upstream), \
                     patch.object(subprocess, "check_output", side_effect=reverse), \
                     patch.object(subprocess, "run", side_effect=run) as commands:
                    self.assertEqual(profiles.main(["gradlew"], "android"), expected)
                    self.assertEqual(commands.call_count, 2)
                    upstream.open.assert_called_once()

    def test_ios_runner_receives_snapshot_without_adb(self):
        payload = b'[{"type":"example", "displayName":"Example"}]'
        upstream = Mock()
        upstream.open.return_value = io.BytesIO(payload)

        def run(command, *, env):
            self.assertEqual(command, ["xcodebuild", "test-without-building"])
            with urlopen(env["TEST_RUNNER_TRANSACTION_DATA_PROFILES_URL"], timeout=5) as response:
                self.assertEqual(response.read(), payload)
            return subprocess.CompletedProcess(command, 65)

        with patch.object(profiles, "build_opener", return_value=upstream), \
             patch.object(subprocess, "run", side_effect=run), patch.object(subprocess, "check_output") as adb:
            self.assertEqual(profiles.main(["xcodebuild", "test-without-building"], "ios"), 65)
            adb.assert_not_called()

    def test_redirects_require_https(self):
        redirects = profiles.HttpsProfileRedirects()
        request = Request("https://example.org/profiles")
        with self.assertRaises(ValueError):
            redirects.redirect_request(request, None, 302, "", {}, "http://example.org/catalogue")
        redirected = redirects.redirect_request(request, None, 302, "", {}, "https://example.org/catalogue")
        self.assertEqual(redirected.full_url, "https://example.org/catalogue")

    def test_bad_catalogue_stops_before_opening_tunnel(self):
        for body in (b"[]", b"{}", b"invalid"):
            upstream = Mock()
            upstream.open.return_value = io.BytesIO(body)
            with self.subTest(body=body), patch.object(profiles, "build_opener", return_value=upstream), \
                 patch.object(subprocess, "check_output") as reverse:
                with self.assertRaises(ValueError):
                    profiles.main(["gradlew"], "android")
                reverse.assert_not_called()
