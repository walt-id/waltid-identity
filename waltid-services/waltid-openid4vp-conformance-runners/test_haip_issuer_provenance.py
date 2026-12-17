import json
from pathlib import Path
import tempfile
import unittest

from haip_issuer_provenance import git, record, source_state


def checkout(root):
    root.mkdir()
    git(root, "init", "-q")
    (root / "source.kt").write_text("initial")
    git(root, "add", "source.kt")
    git(root, "-c", "user.name=Test", "-c", "user.email=test@example.org",
        "commit", "-qm", "fixture", "--no-gpg-sign")
    return root


class ProvenanceTest(unittest.TestCase):
    def test_source_changes(self):
        with tempfile.TemporaryDirectory() as temp:
            root = checkout(Path(temp) / "repo")
            clean = source_state(root)
            self.assertFalse(clean["dirty"])
            self.assertIsNone(clean["changesSha256"])
            tracked = root / "source.kt"
            tracked.write_text("changed")
            working = source_state(root)
            git(root, "add", "source.kt")
            staged = source_state(root)
            tracked.write_text("initial")
            both = source_state(root)
            tracked.unlink()
            deleted = source_state(root)
            states = [working, staged, both, deleted]
            self.assertTrue(all(state["dirty"] for state in states))
            self.assertEqual(len(states), len({state["changesSha256"] for state in states}))

    def test_nested_checkouts_and_private_untracked_contents(self):
        with tempfile.TemporaryDirectory() as temp:
            directory = Path(temp)
            unified = checkout(directory / "unified")
            issuer = checkout(unified / "waltid-identity")
            suite = checkout(unified / "suite")

            def snapshot():
                record(directory, issuer, unified, suite)
                return json.loads((directory / "provenance.json").read_text())

            clean = snapshot()
            self.assertFalse(any(state["dirty"] for state in clean.values()))
            for name in ("issuer", "unified"):
                self.assertEqual(clean[name]["commit"], (directory / f"{name}.sha").read_text().strip())
            extra = issuer / "private file.conf"
            extra.write_text("secret value")
            first = snapshot()
            self.assertTrue(first["issuer"]["dirty"])
            self.assertEqual(first["unified"], clean["unified"])
            self.assertEqual(first, snapshot())
            self.assertNotIn(extra.name, json.dumps(first))
            self.assertNotIn(extra.read_text(), json.dumps(first))
            extra.write_text("another value")
            self.assertNotEqual(first["issuer"], snapshot()["issuer"])
            (unified / "build.gradle.kts").write_text("local")
            self.assertTrue(snapshot()["unified"]["dirty"])
            (suite / "source.kt").write_text("dirty")
            with self.assertRaises(ValueError):
                snapshot()
