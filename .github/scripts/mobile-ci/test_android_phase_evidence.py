import json
import os
import subprocess
from datetime import datetime, timezone
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from android_phase_evidence import fingerprint, main, previous_job


class AndroidPhaseEvidenceTest(unittest.TestCase):
    def setUp(self):
        self.now = datetime(2026, 1, 20, 12, tzinfo=timezone.utc)
        self.run = dict(id=8, conclusion="success", head_sha="head", run_attempt=1, created_at="2026-01-20T09:00:00Z")
        self.job = dict(name="android-device-tests / android-device-tests (wallet-mobile)", conclusion="success", run_attempt=1,
                        html_url="https://github.com/example/repo/actions/runs/8/job/42",
                        steps=[dict(name=n, conclusion="success") for n in
                               ("Run Android device tests", "Validated Android phase fingerprint with artifact 71")])
        self.artifact = dict(id=71, name="android-device-test-reports-wallet-mobile", expired=False)

    def lookup(self, *artifacts):
        responses = iter([dict(workflow_runs=[dict(id=10), self.run]), dict(jobs=[self.job]),
                          dict(artifacts=list(artifacts) or [self.artifact])])
        return previous_job("example/repo", "head", 10, "wallet-mobile", "fingerprint", self.now,
                            fetch=lambda path: next(responses))

    def test_reuse_requires_fresh_execution_matching_phase_and_retained_report(self):
        self.assertEqual(self.job["html_url"], self.lookup())
        with patch.dict(self.run, conclusion="cancelled"):
            self.assertEqual(self.job["html_url"], self.lookup())
        for obj, key, changed in [(self.run, "created_at", "2026-01-17T09:00:00Z"),
                                  (self.job, "conclusion", "failure"), (self.run, "head_sha", "other"),
                                  (self.job, "conclusion", "cancelled"), (self.job, "name", "another phase"),
                                  (self.job["steps"][0], "conclusion", "skipped"),
                                  (self.job["steps"][1], "name", "Validated Android phase other with artifact 71"),
                                  (self.job["steps"][1], "name", "Validated Android phase fingerprint"),
                                  (self.job["steps"][1], "conclusion", "skipped"),
                                  (self.artifact, "name", "android-device-test-reports-compose-demo"),
                                  (self.artifact, "expired", True)]:
            with self.subTest(key=key, changed=changed), patch.dict(obj, {key: changed}):
                self.assertIsNone(self.lookup())

    def test_retry_cannot_borrow_another_attempts_report(self):
        self.run["run_attempt"] = 2
        self.assertIsNone(self.lookup())  # The job was carried over from attempt one.
        self.job["run_attempt"] = 2
        self.job["steps"][1]["name"] = "Validated Android phase fingerprint with artifact 72"
        old = self.artifact
        current = dict(old, id=72)
        self.assertIsNone(self.lookup(old))
        self.assertIsNone(self.lookup(old, dict(current, expired=True)))
        self.assertEqual(self.job["html_url"], self.lookup(old, current))

    def test_source_changes_reruns_and_failed_lookups_execute_fresh(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)
            event, output = root / "event", root / "output"
            env = dict(GITHUB_EVENT_PATH=str(event), GITHUB_OUTPUT=str(output), GITHUB_REPOSITORY="example/repo",
                       GITHUB_RUN_ID="10", PHASE="wallet-mobile")
            with patch.dict(os.environ, env), patch("android_phase_evidence.fingerprint", return_value="key"):
                for action, attempt, calls in [("synchronize", "1", 0), ("labeled", "2", 0),
                                               ("ready_for_review", "1", 1)]:
                    event.write_text(json.dumps({"action": action, "pull_request": {"head": {"sha": "head"}}}))
                    output.write_text("")
                    with patch.dict(os.environ, GITHUB_RUN_ATTEMPT=attempt), patch(
                        "android_phase_evidence.previous_job", side_effect=subprocess.TimeoutExpired("gh", 20)
                    ) as history:
                        main()
                        self.assertEqual(calls, history.call_count)
                        self.assertEqual("fingerprint=key", output.read_text().strip())

    def runner_env(self, root):
        for name in ["release", "emulator/package.xml", "platform-tools/package.xml", "build-tools/37.0.0/package.xml",
                     "platforms/android-34/package.xml", "system-images/android-34/default/x86_64/package.xml"]:
            path = root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(name)
        return dict(GITHUB_REPOSITORY="example/repo", GITHUB_SHA="merge", GITHUB_WORKFLOW_SHA="workflow",
                    PHASE="wallet-mobile", RUNNER_ARCH="X64", ImageOS="ubuntu24", ImageVersion="a",
                    API="34", TARGET="default", GITHUB_WORKSPACE=str(root), ANDROID_HOME=str(root), JAVA_HOME=str(root))

    def test_app_phases_require_public_config_revision_and_track_generated_file_presence(self):
        event = {"pull_request": dict(number=10, head={"sha": "head"}, base={"sha": "base"})}
        with TemporaryDirectory() as directory, patch("android_phase_evidence.subprocess.check_output", return_value="sha"):
            root = Path(directory)
            env = self.runner_env(root)
            app_src = root / "waltid-identity/waltid-applications/waltid-wallet-demo-compose/androidApp/src"
            for phase in ("compose-demo", "enterprise-mobile"):
                with self.subTest(phase=phase), patch.dict(env, PHASE=phase):
                    with self.assertRaises(ValueError):
                        fingerprint(event, env)
                    env["ANDROID_GOOGLE_SERVICES_CONFIG_REVISION"] = "fixture-v1"
                    initial = fingerprint(event, env)
                    env["ANDROID_GOOGLE_SERVICES_CONFIG_REVISION"] = "fixture-v2"
                    rotated = fingerprint(event, env)
                    self.assertNotEqual(initial, rotated)
                    for flavor in ("preview", "production"):
                        config = app_src / flavor / "google-services.json"
                        config.parent.mkdir(parents=True, exist_ok=True)
                        config.write_text('{"fixture": "one"}')
                        present = fingerprint(event, env)
                        self.assertNotEqual(rotated, present)
                        config.write_text('{"fixture": "two"}')
                        self.assertEqual(present, fingerprint(event, env))
                        config.unlink()
            for phase in ("wallet-mobile", "wallet-recovery"):
                with self.subTest(phase=phase), patch.dict(env, PHASE=phase):
                    initial = fingerprint(event, env)
                    env["ANDROID_GOOGLE_SERVICES_CONFIG_REVISION"] = "fixture-v2"
                    self.assertEqual(initial, fingerprint(event, env))

    def test_fingerprint_changes_with_companion_base_runner_and_sdk(self):
        pr = dict(number=10, head={"sha": "head"}, base={"sha": "base"})
        with TemporaryDirectory() as directory:
            root = Path(directory)
            env = self.runner_env(root)
            refs = {"waltid-identity-enterprise": "enterprise"}
            def git_revision(cmd, **kwargs):
                return refs.get(cmd[2], "original")
            def key():
                return fingerprint({"pull_request": pr}, env)

            with patch("android_phase_evidence.subprocess.check_output", side_effect=git_revision):
                initial = key()
                for obj, field in [(refs, "waltid-identity-enterprise"), (pr["base"], "sha"),
                                   (env, "ImageVersion"), (env, "GITHUB_WORKFLOW_SHA")]:
                    with patch.dict(obj, {field: "changed"}):
                        self.assertNotEqual(initial, key())
                (root / "emulator/package.xml").write_text("updated")
                self.assertNotEqual(initial, key())
