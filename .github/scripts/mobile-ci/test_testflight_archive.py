"""Exercise the release script without signing or contacting Apple."""

import os
from pathlib import Path
import subprocess
import tempfile
import unittest


SCRIPT = Path(__file__).with_name("archive-ios-app.sh").resolve()


class TestFlightArchiveTest(unittest.TestCase):
    def archive(self, failure):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            fake = root / "xcodebuild"
            fake.write_text("""#!/bin/bash
set -eu
echo "$*" >> calls
case "$1" in
  -resolvePackageDependencies)
    case "$FAILURE" in
      transient) [[ $(wc -l < calls) -gt 1 ]] && exit 0 ;;
      other) echo 'Package checksum mismatch' >&2; exit 1 ;;
    esac
    echo 'NSInvalidArgumentException: -[NSMutableArray insertObjects:atIndexes:]: count of array (10) differs from count of index set (9)' >&2
    exit 134 ;;
  -exportArchive) touch "$EXPORT_PATH/wallet.ipa" ;;
esac
""")
            fake.chmod(0o755)
            output = root / "output"
            result = subprocess.run(
                ["bash", str(SCRIPT)],
                env=dict(
                    PATH=f"{root}:{os.environ['PATH']}", FAILURE=failure,
                    PROJECT_DIR=tmp, VERSION_NAME="1.3.1", VERSION_CODE="7",
                    ARCHIVE_PATH=str(root / "wallet.xcarchive"),
                    EXPORT_PATH=str(root / "export"), GITHUB_OUTPUT=str(output),
                    APP_BUNDLE_ID="example.wallet", PROVIDER_BUNDLE_ID="example.provider",
                    APP_STORE_CONNECT_KEY_PATH="key", APP_STORE_CONNECT_KEY_ID="id",
                    APP_STORE_CONNECT_ISSUER_ID="issuer",
                ),
                capture_output=True, text=True,
            )
            calls = [line.split() for line in (root / "calls").read_text().splitlines()]
            return result, calls, output.read_text() if output.exists() else ""

    def test_package_crash_reuses_cache_then_archives_and_exports_once(self):
        result, calls, output = self.archive("transient")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual([c[0] for c in calls], [
            "-resolvePackageDependencies", "-resolvePackageDependencies", "archive", "-exportArchive"
        ])
        self.assertEqual(calls[0], calls[1])
        self.assertEqual(len({c[c.index("-derivedDataPath") + 1] for c in calls[:3]}), 1)
        self.assertIn("-disableAutomaticPackageResolution", calls[2])
        self.assertTrue(output.startswith("ipa_path="))

    def test_persistent_crash_and_unrelated_errors_stop_before_archive(self):
        for failure, attempts in [("persistent", 2), ("other", 1)]:
            with self.subTest(failure=failure):
                result, calls, output = self.archive(failure)
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual([c[0] for c in calls], ["-resolvePackageDependencies"] * attempts)
                self.assertEqual(output, "")
