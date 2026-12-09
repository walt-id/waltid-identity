"""Offline checks for promoting a reviewed inventory. No repository credentials needed."""
import json
from pathlib import Path
import tempfile
import unittest

from maven import Local, approved_build, sha, transfer


class PromotionTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.source = Local(Path(temp.name) / "stage")
        self.target = Local(Path(temp.name) / "releases")
        self.version = "1.4.0-alpha01"
        self.key = "id/walt/shared"
        self.index = self.key + "/maven-metadata.xml"
        prefix = f"{self.key}/{self.version}/shared-{self.version}"
        self.jar, self.pom = prefix + ".jar", prefix + ".pom"
        self.files = {self.pom: sha(b"pom"), self.jar: sha(b"jar")}
        self.source.put(self.jar, b"jar")
        self.source.put(self.pom, b"pom")
        self.target.put(self.index, b"<metadata><versioning><release>1.3.1</release></versioning></metadata>")

    def run_transfer(self, mode="write", resume=False):
        transfer(self.source.directory, self.target, self.files, {self.key}, self.version, mode, resume)

    def test_plan_and_upload_preserve_the_existing_index(self):
        original = self.target.get(self.index)
        self.run_transfer("plan")
        self.assertIsNone(self.target.get(self.jar))
        self.run_transfer()
        self.assertEqual(self.target.get(self.jar), b"jar")
        self.assertEqual(self.target.get(self.pom), b"pom")
        self.assertEqual(self.target.get(self.index), original)
        self.run_transfer("check")
        (self.target.directory / self.jar).unlink()
        with self.assertRaisesRegex(ValueError, "Missing published"):
            self.run_transfer("check")

    def test_late_collision_stops_before_the_first_write_even_on_resume(self):
        self.target.put(self.pom, b"different")
        with self.assertRaisesRegex(ValueError, "Already exists"):
            self.run_transfer(resume=True)
        self.assertIsNone(self.target.get(self.jar))
        self.assertEqual(self.target.get(self.pom), b"different")

    def test_resume_only_fills_gaps_and_requires_explicit_opt_in(self):
        self.target.put(self.jar, b"jar")
        with self.assertRaisesRegex(ValueError, "Already exists"):
            self.run_transfer()
        self.run_transfer(resume=True)
        self.assertEqual(self.target.get(self.pom), b"pom")

    def test_changed_input_cannot_replace_the_reviewed_bytes(self):
        (self.source.directory / self.jar).write_bytes(b"changed")
        with self.assertRaisesRegex(ValueError, "Staged file changed"):
            self.run_transfer()
        self.assertIsNone(self.target.get(self.jar))
        self.assertIsNone(self.target.get(self.pom))

    def test_read_back_must_match_before_the_descriptor_is_written(self):
        put = self.target.put
        self.target.put = lambda path, data: put(path, b"truncated")
        with self.assertRaisesRegex(ValueError, "Read-back mismatch"):
            self.run_transfer()
        self.assertIsNone(self.target.get(self.pom))

    def test_server_generated_release_index_change_is_reported(self):
        put = self.target.put

        def rewrite_index(path, data):
            put(path, data)
            (self.target.directory / self.index).write_bytes(b"<metadata/>")

        self.target.put = rewrite_index
        with self.assertRaisesRegex(ValueError, "Repository changed"):
            self.run_transfer()

    def test_ci_can_resume_after_a_partial_upload_only_against_the_fresh_preflight(self):
        baseline = self.source.directory.parent / "release-indexes.json"
        args = (self.source.directory, self.target, self.files, {self.key}, self.version)
        transfer(*args, "plan", False, baseline)
        self.assertIsNone(self.target.get(self.jar))
        self.target.put(self.jar, b"jar")
        original = self.target.get(self.index)
        index = self.target.directory / self.index
        index.write_bytes(b"<metadata/>")
        with self.assertRaisesRegex(ValueError, "indexes changed"):
            transfer(*args, "write", True, baseline)
        self.assertIsNone(self.target.get(self.pom))
        index.write_bytes(original)
        transfer(*args, "write", True, baseline)
        transfer(*args, "check", False, baseline)
        index.write_bytes(b"<metadata/>")
        with self.assertRaisesRegex(ValueError, "indexes changed"):
            transfer(*args, "check", False, baseline)

    def test_publish_requires_both_an_approved_hash_and_the_same_full_build(self):
        root = self.source.directory
        receipt = root.parent / "build.json"
        digest = sha(b"inventory")
        build = dict(scope="full", version=self.version, revision="a" * 40, inventory_sha256=digest)
        receipt.write_text(json.dumps(build))
        self.assertEqual(approved_build(root, self.version, digest, digest), build["revision"])
        with self.assertRaisesRegex(ValueError, "reviewed inventory"):
            approved_build(root, self.version, digest, None)
        for change in (dict(scope="sample"), dict(version="other"), dict(inventory_sha256=sha(b"other"))):
            receipt.write_text(json.dumps({**build, **change}))
            with self.assertRaisesRegex(ValueError, "matching full clean build"):
                approved_build(root, self.version, digest, digest)
