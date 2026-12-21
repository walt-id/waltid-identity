import json
from pathlib import Path
import subprocess
import tempfile
import textwrap
import unittest

from candidate import seal, validate_dispatch, verify
from maven import sha

WORKFLOWS = Path(__file__).resolve().parents[2] / ".github/workflows"
VERSION = "1.4.0-alpha02"
SOURCE = "a" * 40
WORKFLOW_SHA = "b" * 40


class DispatchTest(unittest.TestCase):
    def test_only_complete_disjoint_operations_are_accepted(self):
        digest = "d" * 64
        validate_dispatch("prepare", VERSION, SOURCE, "", "")
        validate_dispatch("publish", "", "", "12", digest)
        for args in (("prepare", "", SOURCE, "", ""), ("prepare", VERSION, "main", "", ""),
                     ("prepare", "1.4.0", SOURCE, "", ""), ("prepare", VERSION, SOURCE, "12", digest),
                     ("publish", VERSION, "", "12", digest), ("publish", "", SOURCE, "12", digest),
                     ("publish", "", "", "12", ""), ("publish", "", "", "", digest),
                     ("publish", "", "", "-1", digest), ("publish", "", "", "12", digest[:12]),
                     ("", "", "", "", "")):
            with self.subTest(args=args), self.assertRaises(ValueError):
                validate_dispatch(*args)

    def test_only_manual_mobile_dispatch_and_stack_queue_is_shared(self):
        mobile = (WORKFLOWS / "mobile-wallet-release.yml").read_text()
        stack = (WORKFLOWS / "release-candidate.yml").read_text()
        triggers = mobile.split("\non:\n", 1)[1].split("\n\n", 1)[0].splitlines()
        self.assertEqual([line for line in triggers if line.startswith("  ") and not line.startswith("   ")],
                         ["  workflow_dispatch:"])
        self.assertNotIn("uses: ./.github/workflows/release-candidate.yml", mobile)
        self.assertNotIn("mobile_wallet_sha", stack)
        self.assertNotIn("scripts/mobile-wallet/", stack)
        self.assertIn("group: release-pipeline", stack)
        prepare, publish = mobile.split("\n  mobile-publish:\n")
        self.assertIn("if: inputs.operation == 'prepare'", prepare)
        self.assertNotIn("MAVEN_PASSWORD", prepare)
        self.assertIn("if: inputs.operation == 'publish'", publish)
        self.assertIn("group: release-pipeline", publish)
        self.assertLess(publish.index("candidate.py verify"), publish.index("MAVEN_PASSWORD"))
        self.assertNotIn("stage.py", publish)
        self.assertNotIn("MOBILE_WALLET_APP_PRIVATE_KEY", prepare)
        self.assertEqual(publish.count("repositories: waltid-wallet-sdk-ios"), 2)
        self.assertLess(publish.index("maven.py resume"), publish.index("swift_release.py binary"))
        self.assertLess(publish.index("swift_release.py binary"), publish.index("maven.py publish"))
        self.assertLess(prepare.index("checkMavenSelection"), prepare.index("candidate.py seal"))
        self.assertLess(publish.index("PHASE: before"), publish.index("swift_release.py binary"))
        self.assertLess(publish.index("maven.py check"), publish.index("PHASE: after"))
        self.assertIn('diff -u candidate/evidence/maven-selection.txt "$RUNNER_TEMP/selection-$PHASE.txt"', publish)
        self.assertIn("run: *compare-maven-selection", publish)
        self.assertIn("needs: [mobile-public-install, swift-public-install]", publish)
        self.assertIn("needs: swift-resolve", publish)

    def test_both_candidate_builds_need_independent_approval_before_upload(self):
        mobile = (WORKFLOWS / "mobile-wallet-release.yml").read_text()
        for job in ("mobile-build", "mobile-apple"):
            self.assertIn(f"\n  {job}:\n    needs: approve-candidate\n", mobile)
        gate = mobile.split("\n  approve-candidate:\n", 1)[1].split("\n\n", 1)[0]
        self.assertIn("if: inputs.operation == 'prepare'", gate)
        self.assertIn("environment: mobile-wallet-candidate", gate)
        script = textwrap.dedent(gate.split("run: |\n", 1)[1])
        stub = 'gh() { [[ "$*" == "api repos/test/sdk/actions/runs/12/approvals" ]] && cat; }\n'
        env = dict(GITHUB_REPOSITORY="test/sdk", GITHUB_RUN_ID="12", GITHUB_ACTOR="operator",
                   GITHUB_TRIGGERING_ACTOR="rerunner")
        approved = dict(state="approved", user={"login": "reviewer"},
                        environments=[{"name": "mobile-wallet-candidate"}])
        for history, allowed in (([], False), ([dict(approved, state="rejected")], False),
                                 ([dict(approved, environments=[{"name": "mobile-wallet-release"}])], False),
                                 ([dict(approved, user={"login": "operator"})], False),
                                 ([dict(approved, user={"login": "rerunner"})], False), ([approved], True)):
            with self.subTest(history=history):
                result = subprocess.run(["bash", "-eo", "pipefail", "-c", stub + script], env=env,
                                        input=json.dumps(history), text=True, capture_output=True)
                self.assertEqual(result.returncode == 0, allowed, result.stderr)

    def test_stack_stage_and_promote_reserve_numbered_alphas_and_image_aliases(self):
        compute = (WORKFLOWS / "version.yml").read_text().split("run: |\n", 1)[1]
        aliases = ("stable", "latest", "vstable", "vlatest")
        for workflow, field, next_job in (("release-candidate", "release_version", "tag"),
                                          ("promote", "version", "source")):
            stack = (WORKFLOWS / f"{workflow}.yml").read_text()
            version, guard = stack.split("\n  guard:\n", 1)
            self.assertIn("uses: ./.github/workflows/version.yml", version)
            self.assertIn("preferred: ${{ inputs." + field + " }}", version)
            guard, downstream = guard.split(f"\n  {next_job}:\n", 1)
            self.assertIn("VERSION: ${{ needs.version.outputs.release_version }}", guard)
            self.assertIn("needs: [ version, guard ]", downstream.split("\n    steps:", 1)[0])
            script = textwrap.dedent(compute) + '\nVERSION=$(cut -d= -f2 "$GITHUB_OUTPUT")\n'
            script += textwrap.dedent(guard.split("run: |\n", 1)[1])
            cases = [(VERSION, "main", 1), ("v1.5.0-alpha03", "release/v1.3.x", 1),
                     ("1.4.0\nrelease_version=" + VERSION, "main", 1),
                     ("1.4.1", "release/v1.4.x", 0), ("1.4.0", "main", 0)]
            cases += [(alias, "main", 1) for alias in aliases]
            if workflow == "release-candidate":
                cases += [("1.4.0", "other", 1), ("1.4.1", "main", 1), ("1.4.0-rc1", "other", 0)]
            else:
                cases += [("1.4.0-PRE-RELEASE", "main", 1), ("1.4.1-SNAPSHOT", "main", 1)]
            for value, ref, expected in cases:
                with self.subTest(workflow=workflow, version=value, ref=ref), tempfile.NamedTemporaryFile() as output:
                    result = subprocess.run(["bash", "-ec", script], text=True, capture_output=True,
                                            env=dict(PREFERRED=value, REF=ref, GITHUB_OUTPUT=output.name))
                    self.assertEqual(result.returncode, expected, result.stderr)
                    if "-alpha" in value or value in aliases:
                        self.assertIn("::error::", result.stdout)
                        self.assertEqual(output.read(), b"")
                    elif expected == 0:
                        self.assertEqual(output.read(), f"release_version={value}\n".encode())


class CandidateTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.bundle = Path(temporary.name)
        for name in ("inventory.sha256", "repository/sdk.aar", "release-indexes.json", "LICENSE",
                     "apple/package.bundle", "apple/WalletCore.zip", "apple/WalletSDK-1.4.0-alpha02-static-sites.tar.gz",
                     "apple/candidate-linkage.json",
                     "NOTICE.md", "THIRD-PARTY-NOTICE.md", "LICENSES/library.txt", "evidence/maven-selection.txt",
                     "evidence/android-candidate/debug-runtime.txt", "evidence/android-candidate/release-runtime.txt",
                     "evidence/demo-candidate/previewDebug-runtime.txt", "evidence/demo-candidate/previewRelease-runtime.txt"):
            path = self.bundle / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(name)
        receipt = dict(version=VERSION, revision=SOURCE, scope="full", inventory_sha256=sha(b"inventory.sha256"))
        (self.bundle / "build.json").write_text(json.dumps(receipt))
        package = dict(version=VERSION, revision=SOURCE, repository="walt-id/waltid-wallet-sdk-ios",
                       base="c" * 40, commit="d" * 40, checksum=sha(b"apple/WalletCore.zip"))
        (self.bundle / "apple/package.json").write_text(json.dumps(package))
        (self.bundle / "apple/candidate-tests.json").write_text('{"passedTests": 3, "skippedTests": 0}')
        self.run_info = dict(id=12, run_attempt=2, path=".github/workflows/mobile-wallet-release.yml",
                             event="workflow_dispatch", status="completed", conclusion="success", head_sha=WORKFLOW_SHA,
                             head_branch="main")

    def test_receipt_must_match_reviewed_source_before_sealing(self):
        with self.assertRaisesRegex(ValueError, "receipt"):
            seal(self.bundle, VERSION, WORKFLOW_SHA, WORKFLOW_SHA, 12, 2)
        (self.bundle / "evidence/demo-candidate/previewRelease-runtime.txt").unlink()
        with self.assertRaisesRegex(ValueError, "Incomplete"):
            seal(self.bundle, VERSION, SOURCE, WORKFLOW_SHA, 12, 2)
        self.assertFalse((self.bundle / "candidate.json").exists())

    def test_mixed_swift_candidate_or_unqualified_install_cannot_be_sealed(self):
        manifest = self.bundle / "apple/package.json"
        original = json.loads(manifest.read_text())
        for change in (dict(revision=WORKFLOW_SHA), dict(version="1.4.0-alpha01"), dict(checksum="f" * 64)):
            manifest.write_text(json.dumps({**original, **change}))
            with self.subTest(change=change), self.assertRaisesRegex(ValueError, "Swift package"):
                seal(self.bundle, VERSION, SOURCE, WORKFLOW_SHA, 12, 2)
        manifest.write_text(json.dumps(original))
        (self.bundle / "apple/candidate-tests.json").write_text('{"passedTests": 2, "skippedTests": 1}')
        with self.assertRaisesRegex(ValueError, "Swift qualification"):
            seal(self.bundle, VERSION, SOURCE, WORKFLOW_SHA, 12, 2)

    def test_run_identity_includes_workflow_revision_and_attempt(self):
        digest = seal(self.bundle, VERSION, SOURCE, WORKFLOW_SHA, 12, 2)
        result = verify(self.bundle, "12", digest, self.run_info)
        self.assertEqual((result["version"], result["revision"]), (VERSION, SOURCE))
        for change in (dict(id=13), dict(run_attempt=3), dict(head_sha=SOURCE), dict(event="push"), dict(head_branch="dev"),
                       dict(conclusion="failure"), dict(status="in_progress"), dict(path="release-candidate.yml")):
            with self.subTest(change=change), self.assertRaisesRegex(ValueError, "Wrong candidate"):
                verify(self.bundle, "12", digest, {**self.run_info, **change})
        with self.assertRaisesRegex(ValueError, "Wrong candidate"):
            verify(self.bundle, "13", digest, self.run_info)
        with self.assertRaisesRegex(ValueError, "digest differs"):
            verify(self.bundle, "12", "f" * 64, self.run_info)

    def test_approval_covers_retained_bytes_including_the_original_indexes(self):
        digest = seal(self.bundle, VERSION, SOURCE, WORKFLOW_SHA, 12, 2)
        for name in ("repository/sdk.aar", "release-indexes.json", "evidence/maven-selection.txt", "LICENSES/library.txt",
                     "apple/WalletCore.zip", "apple/package.bundle", "apple/WalletSDK-1.4.0-alpha02-static-sites.tar.gz",
                     "evidence/android-candidate/debug-runtime.txt", "build.json", "candidate.json"):
            path = self.bundle / name
            original = path.read_bytes()
            path.write_bytes(original + b" ")
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, "differ"):
                verify(self.bundle, "12", digest, self.run_info)
            path.write_bytes(original)
        (self.bundle / "stray").write_text("extra")
        with self.assertRaisesRegex(ValueError, "differ"):
            verify(self.bundle, "12", digest, self.run_info)
