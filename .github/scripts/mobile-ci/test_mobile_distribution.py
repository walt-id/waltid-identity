"""Exercise release routing and signing configuration without builds or credentials."""

import json
import os
import plistlib
import re
import subprocess
import tempfile
import textwrap
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]


class DistributionTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.env = dict(os.environ, GITHUB_OUTPUT=str(self.root / "outputs"),
                        PATH=str(self.root) + os.pathsep + os.environ["PATH"])

    def step(self, workflow, name, **env):
        source = (ROOT / ".github/workflows" / f"distribute-{workflow}.yml").read_text()
        block = source.split(f"      - name: {name}\n", 1)[1]
        block = re.split(r"(?m)^(?:      - name: |  [\w-]+:)", block, maxsplit=1)[0]
        script = textwrap.dedent(block.split("        run: |\n", 1)[1])
        output = Path(self.env["GITHUB_OUTPUT"])
        output.write_text("")
        subprocess.run(["bash", "-c", script], cwd=self.root, env={**self.env, **env}, check=True)
        return dict(line.split("=", 1) for line in output.read_text().splitlines())

    def targets(self, selection, build=""):
        result = self.step("ios-testflight", "Select apps present at the release revision", APP=selection,
                           VERSION_NAME="v1.2.3-rc1", VERSION_CODE=build, RUN_NUMBER="42")
        return json.loads(result["targets"])

    def test_promotion_uses_only_apps_present_on_the_selected_revision(self):
        def apps(selection):
            return [target["app"] for target in self.targets(selection)]

        wallets = ["compose", "native"]
        verifiers = ["verifier-compose", "verifier-native"]
        self.assertEqual(apps("all"), wallets)
        (self.root / "waltid-identity/waltid-applications/waltid-verifier-demo-ios").mkdir(parents=True)
        self.assertEqual(apps("all"), wallets + verifiers)
        self.assertEqual(apps("both"), wallets)
        self.assertEqual(apps("verifier"), verifiers)
        self.assertEqual(apps("verifier-native"), ["verifier-native"])

    def test_upload_and_external_testing_share_the_exact_release_targets(self):
        (self.root / "waltid-identity/waltid-applications/waltid-verifier-demo-ios").mkdir(parents=True)
        clock = self.root / "date"
        # 2026-01-03 04:05 UTC
        clock.write_text(f"#!/bin/sh\necho {20456 * 86400 + 4 * 3600 + 5 * 60}\n")
        clock.chmod(0o755)
        self.assertEqual(self.targets("all"), [
            {"app": "compose", "version": "1.2.3", "build": "42"},
            {"app": "native", "version": "1.2.3", "build": "42"},
            {"app": "verifier-compose", "version": "1.2.3", "build": "2.4.5"},
            {"app": "verifier-native", "version": "1.2.3", "build": "2.4.5"},
        ])
        self.assertEqual(self.targets("verifier-native", "34.16.57"), [
            {"app": "verifier-native", "version": "1.2.3", "build": "34.16.57"},
        ])
        with self.assertRaises(subprocess.CalledProcessError):
            self.targets("verifier", "1.2.3.4")

    def test_firebase_aliases_and_override(self):
        for variant, override, expected in [("preview", "", "testing"), ("production", "", "general"),
                                            ("production", "testing", "testing")]:
            settings = self.step("android-firebase", "Resolve distribution settings", APP="all",
                                 VARIANT=variant, DEST_GROUPS=override, VERSION_NAME="", VERSION_CODE="", RUN_NUMBER="9")
            self.assertEqual(settings["groups"], expected)

    def test_manual_profiles_match_real_targets_and_export_options(self):
        # Only copy project metadata. Never invoke Xcode or modify the checkout.
        stub = self.root / "xcodebuild"
        stub.write_text('#!/bin/sh\nif [ "$1" = -exportArchive ]; then touch "$EXPORT_PATH/stub.ipa"; fi\n')
        stub.chmod(0o755)
        for app in ["compose", "native", "verifier-compose", "verifier-native"]:
            with self.subTest(app=app):
                settings = self.step("ios-testflight", "Resolve app settings", APP=app)
                scheme = settings.get("scheme", "iosApp")
                source = ROOT / Path(settings["project_dir"]).relative_to("waltid-identity")
                dest = self.root / app
                project = Path(f"{scheme}.xcodeproj/project.pbxproj")
                (dest / project).parent.mkdir(parents=True)
                (dest / project).write_bytes((source / project).read_bytes())
                bundle = settings["app_bundle_id"]
                provider = settings.get("provider_bundle_id", "")
                expected = {bundle: "Demo App"}
                if not app.startswith("verifier-"):
                    expected[bundle + ".identitydocumentprovider"] = "Demo Provider"
                subprocess.run(["bash", str(HERE / "archive-ios-app.sh")], check=True, env={
                    **self.env, "PROJECT_DIR": str(dest), "SCHEME": scheme, "VERSION_NAME": "1.2.3",
                    "VERSION_CODE": "42", "ARCHIVE_PATH": str(dest / "archive"), "EXPORT_PATH": str(dest),
                    "APP_BUNDLE_ID": bundle, "PROVIDER_BUNDLE_ID": provider, "APP_PROFILE_NAME": "Demo App",
                    "PROVIDER_PROFILE_NAME": "Demo Provider" if provider else "",
                })
                options = plistlib.loads((dest / "ExportOptions.plist").read_bytes())
                self.assertEqual(options["provisioningProfiles"], expected)
                for profile in expected.values():
                    self.assertIn(f'PROVISIONING_PROFILE_SPECIFIER = "{profile}"', (dest / project).read_text())

    def test_verifier_package_must_match_firebase_destination_before_signing(self):
        tools = self.root / "build-tools/37.0.0"
        tools.mkdir(parents=True)
        for name, body in {"aapt2": 'echo "$PACKAGE"', "apksigner": 'echo "$1" >> calls'}.items():
            tool = tools / name
            tool.write_text("#!/bin/sh\n" + body + "\n")
            tool.chmod(0o755)
        apk = self.root / ("waltid-identity/waltid-applications/waltid-verifier-demo-compose/"
                           "androidApp/build/outputs/apk/release/demo-unsigned.apk")
        apk.parent.mkdir(parents=True)
        apk.touch()
        output = Path(self.env["GITHUB_OUTPUT"])
        for variant, suffix, identifier in [("preview", ".test", "c2e7f23425837fc7e154e5"),
                                            ("production", "", "874bc341f48858b7e154e5")]:
            env = {**self.env, "ANDROID_HOME": str(self.root), "RUNNER_TEMP": str(self.root),
                   "VERSION": "1.2.3", "STORE": "dGVzdA==", "VARIANT": variant}
            command = ["bash", str(HERE / "sign-verifier-apk.sh")]
            wrong = subprocess.run(command, cwd=self.root, env={**env, "PACKAGE": "wrong"}, capture_output=True)
            self.assertNotEqual(wrong.returncode, 0)
            self.assertFalse((self.root / "calls").exists())
            subprocess.run(command, cwd=self.root, check=True,
                           env={**env, "PACKAGE": "id.walt.verifierdemo.compose" + suffix})
            self.assertIn(f"app_id=1:548517295104:android:{identifier}", output.read_text().splitlines())
            self.assertEqual((self.root / "calls").read_text().splitlines(), ["sign", "verify"])
            (self.root / "calls").unlink()
            self.assertEqual(list(self.root.glob("verifier.*")), [])
