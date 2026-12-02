import fnmatch
import json
from pathlib import Path
import re
import textwrap
import unittest


GITHUB = Path(__file__).resolve().parents[2]
FIXTURE = "waltid-applications/waltid-wallet-demo-test-fixtures/key-attestation/"


def android_path_patterns():
    workflow = (GITHUB / "workflows/android-eligibility.yml").read_text()
    return json.loads(textwrap.dedent(workflow.split("      path-patterns: |\n", 1)[1]))


class MobileEligibilityTest(unittest.TestCase):
    def test_shared_kotlin_and_profile_inputs_select_android_and_itb(self):
        android_patterns = android_path_patterns()
        itb = (GITHUB / "workflows/itb-profile-tests.yml").read_text()
        itb_patterns = re.findall(r"^      - '([^']+)'$", itb, re.MULTILINE)
        for path in ["Resources/KeyAttestationProfiles.json", "sources.gradle.kts",
                     "kotlin/id/walt/walletdemo/attestation/DemoKeyAttestationProviders.kt"]:
            for lane, patterns in [("Android", android_patterns), ("ITB offline", itb_patterns)]:
                with self.subTest(path=path, lane=lane):
                    self.assertTrue(any(fnmatch.fnmatchcase(FIXTURE + path, pattern) for pattern in patterns),
                                    f"{lane} must run when its shared attestation input changes")

    def test_android_release_consumer_inputs_select_device_tests(self):
        protocols = "waltid-libraries/protocols/"
        fixture = "waltid-applications/mobile-e2e-fixtures/"
        patterns = android_path_patterns()
        for path in [
            protocols + "waltid-openid4vc-wallet-mobile-core/api/waltid-openid4vc-wallet-mobile-core.klib.api",
            protocols + "waltid-openid4vc-wallet-mobile-keys/api/waltid-openid4vc-wallet-mobile-keys.klib.api",
            fixture + "persistence/android/src/host/kotlin/id/walt/persistence/consumer/Storage.kt",
            fixture + "persistence/release-android.py", fixture + "persistence/stage.init.gradle",
            fixture + "migration/issuer.py", ".github/scripts/mobile-ci/inspect-wallet-persistence.py",
        ]:
            with self.subTest(path=path):
                self.assertTrue(any(fnmatch.fnmatchcase(path, pattern) for pattern in patterns))
        self.assertFalse(any(fnmatch.fnmatchcase(fixture + "persistence/ios/HostDiskStore.swift", pattern)
                             for pattern in patterns))
