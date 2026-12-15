from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


class AndroidAvdTest(unittest.TestCase):
    def test_cache_requires_completed_application_barrier_before_sync(self):
        script = Path(__file__).with_name("prepare-android-dc-api-avd.sh")
        for response, expected in (
            ("done", ["am", "sync"]),
            ("retry", ["am", "am", "sync"]),
            ("expired", ["am"]),
            ("unexpected", ["am"]),
            ("failed", ["am"]),
        ):
            with self.subTest(response=response), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                shutil.copy(script, root)
                (root / "prepare-android-dc-api-device.sh").write_text("""
ADB_BIN=adb
ANDROID_SERIAL=
prepare_android_dc_api_device() { :; }
write_android_dc_api_baseline_manifest() { :; }
assert_android_dc_api_baseline_manifest() { :; }
timeout() {
    echo "$6" >> calls
    if [[ "$6" == sync ]]; then return 0; fi
    case "$(cat response)" in
        done) echo 'Finished application barriers!' ;;
        retry) echo done > response; echo 'Gave up waiting for application barriers!' ;;
        expired) sleep 1; echo 'Gave up waiting for application barriers!' ;;
        unexpected) echo 'Unknown status' ;;
        failed) return 7 ;;
    esac
}
""")
                (root / "response").write_text(response)
                budget = "1" if response == "expired" else "10"
                result = subprocess.run(["bash", script.name], cwd=root, capture_output=True, timeout=5,
                                        env={"DC_API_CACHE_QUIESCENCE_TIMEOUT_SECONDS": budget})
                self.assertEqual((root / "calls").read_text().splitlines(), expected)
                self.assertEqual(result.returncode == 0, expected[-1] == "sync", result.stderr)
