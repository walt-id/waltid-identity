"""Offline checks for promoting a reviewed inventory. No repository credentials needed."""
import base64
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from maven import Repository, main, manifest, sha, snapshot_policy, transfer, verify_bundle


class CoseTest(unittest.TestCase):
    def test_only_the_reviewed_coordinate_is_allowed_for_evaluation_alphas(self):
        dep = ("org.cose", "cose-java", "1.1.1-WALT-SNAPSHOT")
        for alpha in ("1.4.0-alpha01", "1.4.0-alpha02", "1.4.0-alpha03"):
            self.assertEqual(snapshot_policy(alpha, {dep}), dict(
                group=dep[0], module=dep[1], version=dep[2], build="20250317.122639-2",
                sha256="f69dbdabcf8ead0b78d6d36098538f0febbfa38b07114b1965816741b671419e"))
        with self.assertRaisesRegex(ValueError, "alpha version"):
            snapshot_policy("1.4.0", {dep})
        for other in (("org.cose", "cose-java", "2-SNAPSHOT"), ("other", "cose-java", dep[2]),
                      ("org.cose", "other", dep[2]), ("org.cose", "cose-java", "latest.integration")):
            with self.subTest(other=other), self.assertRaisesRegex(ValueError, "Unpinned"):
                snapshot_policy("1.4.0-alpha02", {dep, other})

    def test_clean_graph_skips_snapshot_access(self):
        policy = snapshot_policy("1.4.0-alpha02", {("org.cose", "cose-java", "2.0.0")})
        self.assertEqual(policy, {})
        args = ["maven.py", "preflight", ".", "--version", "1.4.0-alpha02", "--revision", "a" * 40]
        with patch("sys.argv", args), patch("maven.inventory", return_value=({}, set(), policy)), \
                patch("maven.verify_bundle"), patch("maven.transfer") as transfer_files, patch("maven.Repository") as remote:
            main()
            remote.return_value.check_cose.assert_not_called()
            transfer_files.assert_called_once()

    def test_matching_build_still_requires_matching_bytes(self):
        metadata = b"""<metadata><snapshotVersion><extension>jar</extension>
            <value>1.1.1-WALT-20250317.122639-2</value></snapshotVersion></metadata>"""
        repository = Repository()
        with patch.object(repository, "request", side_effect=[metadata, b"changed"]):
            with self.assertRaisesRegex(ValueError, "COSE snapshot changed"):
                repository.check_cose()

    def test_wrong_snapshot_build_is_rejected_before_fetching_the_jar(self):
        repository = Repository()
        metadata = b"""<metadata><snapshotVersion><extension>jar</extension>
            <value>1.1.1-WALT-20250317.122639-3</value></snapshotVersion></metadata>"""
        with patch.object(repository, "request", return_value=metadata) as request:
            with self.assertRaisesRegex(ValueError, "COSE snapshot build"):
                repository.check_cose()
            request.assert_called_once()


class Local:
    """A write-once file repository for the offline rehearsal."""

    def __init__(self, directory):
        self.directory = directory

    def get(self, path):
        file = self.directory / path
        return file.read_bytes() if file.exists() else None

    def put(self, path, data):
        file = self.directory / path
        file.parent.mkdir(parents=True, exist_ok=True)
        with file.open("xb") as stream:
            stream.write(data)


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

    def run_transfer(self, action="publish"):
        transfer(self.source.directory, self.target, self.files, {self.key}, self.version, action)

    def test_plan_and_upload_preserve_the_existing_index(self):
        original = self.target.get(self.index)
        self.run_transfer("preflight")
        indexes = json.loads((self.source.directory.parent / "release-indexes.json").read_text())
        self.assertEqual(base64.b64decode(indexes[self.index]), original)
        self.run_transfer("resume")
        self.assertIsNone(self.target.get(self.jar))
        self.run_transfer()
        self.assertEqual(self.target.get(self.jar), b"jar")
        self.assertEqual(self.target.get(self.pom), b"pom")
        self.assertEqual(self.target.get(self.index), original)
        self.run_transfer("check")
        (self.target.directory / self.jar).unlink()
        with self.assertRaisesRegex(ValueError, "Missing published"):
            self.run_transfer("check")

    def test_absent_index_must_stay_absent(self):
        index = self.target.directory / self.index
        index.unlink()
        self.run_transfer("preflight")
        index.write_bytes(b"<metadata/>")
        with self.assertRaisesRegex(ValueError, "indexes changed"):
            self.run_transfer()
        self.assertIsNone(self.target.get(self.jar))
        index.unlink()
        self.run_transfer()
        self.assertFalse(index.exists())

    def test_late_collision_stops_before_the_first_write_even_on_resume(self):
        self.run_transfer("preflight")
        self.target.put(self.pom, b"different")
        with self.assertRaisesRegex(ValueError, "Already exists"):
            self.run_transfer()
        self.assertIsNone(self.target.get(self.jar))
        self.assertEqual(self.target.get(self.pom), b"different")

    def test_preflight_rejects_even_identical_existing_files(self):
        self.target.put(self.jar, b"jar")
        with self.assertRaisesRegex(ValueError, "Already exists"):
            self.run_transfer("preflight")

    def test_changed_input_cannot_replace_the_reviewed_bytes(self):
        self.run_transfer("preflight")
        (self.source.directory / self.jar).write_bytes(b"changed")
        with self.assertRaisesRegex(ValueError, "Staged file changed"):
            self.run_transfer()
        self.assertIsNone(self.target.get(self.jar))
        self.assertIsNone(self.target.get(self.pom))

    def test_read_back_must_match_before_the_descriptor_is_written(self):
        self.run_transfer("preflight")
        put = self.target.put
        self.target.put = lambda path, data: put(path, b"truncated")
        with self.assertRaisesRegex(ValueError, "Read-back mismatch"):
            self.run_transfer()
        self.assertIsNone(self.target.get(self.pom))

    def test_server_generated_release_index_change_is_reported(self):
        self.run_transfer("preflight")
        put = self.target.put

        def rewrite_index(path, data):
            put(path, data)
            (self.target.directory / self.index).write_bytes(b"<metadata/>")

        self.target.put = rewrite_index
        with self.assertRaisesRegex(ValueError, "Repository changed"):
            self.run_transfer()

    def test_ci_can_resume_after_a_partial_upload_only_against_the_fresh_preflight(self):
        self.run_transfer("preflight")
        self.assertIsNone(self.target.get(self.jar))
        self.target.put(self.jar, b"jar")
        original = self.target.get(self.index)
        index = self.target.directory / self.index
        index.write_bytes(b"<metadata/>")
        with self.assertRaisesRegex(ValueError, "indexes changed"):
            self.run_transfer()
        self.assertIsNone(self.target.get(self.pom))
        index.write_bytes(original)
        self.run_transfer()
        self.run_transfer("check")
        index.write_bytes(b"<metadata/>")
        with self.assertRaisesRegex(ValueError, "indexes changed"):
            self.run_transfer("check")

    def test_publish_rejects_an_unapproved_inventory_before_contacting_maven(self):
        args = ["maven.py", "publish", ".", "--version", self.version, "--revision", "a" * 40]
        with patch("maven.inventory", return_value=(self.files, {self.key}, {})), \
                patch("maven.verify_bundle", return_value=sha(b"actual")), patch("maven.Repository") as remote:
            for approval in ([], ["--approve", sha(b"other")]):
                with patch("sys.argv", args + approval), self.assertRaisesRegex(ValueError, "reviewed inventory"):
                    main()
            remote.assert_not_called()

    def test_bundle_must_match_files_receipt_and_reviewed_revision(self):
        bundle = self.source.directory.parent
        inventory = manifest(self.files)
        (bundle / "inventory.sha256").write_bytes(inventory)
        digest, revision = sha(inventory), "a" * 40
        build = dict(scope="full", version=self.version, revision=revision, inventory_sha256=digest)
        receipt = bundle / "build.json"
        receipt.write_text(json.dumps(build))
        self.assertEqual(verify_bundle(bundle, self.version, revision, self.files), digest)
        with self.assertRaisesRegex(ValueError, "differ"):
            verify_bundle(bundle, self.version, revision, {})
        for change in (dict(scope="sample"), dict(version="other"), dict(revision="b" * 40),
                       dict(inventory_sha256=sha(b"other"))):
            receipt.write_text(json.dumps({**build, **change}))
            with self.assertRaisesRegex(ValueError, "matching full clean build"):
                verify_bundle(bundle, self.version, revision, self.files)
