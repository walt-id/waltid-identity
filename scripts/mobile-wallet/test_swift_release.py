import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from maven import sha
from swift_package import DISTRIBUTION
from swift_release import check_bundle, ensure_tag, inspect_release, promote

COMMIT = "d" * 40
BASE = "b" * 40
VERSION = "1.4.0-alpha02"
ARCHIVE = f"WalletSDK-{VERSION}-static-sites.tar.gz"
APPROVAL = sha(b"record")


def asset(name):
    return dict(name=name, state="uploaded", digest="sha256:" + sha(name.encode()))


STARTER = dict(id=19, name="candidate.json", state="starter", size=0, digest=None)


def published():
    return dict(id=45, target_commitish=COMMIT, prerelease=True, draft=False, immutable=True,
                assets=[asset("WalletCore.zip"), asset(ARCHIVE), asset("candidate.json")])


class DistributionTests(unittest.TestCase):
    def test_partial_draft_only_accepts_known_assets_and_the_same_target(self):
        release = published()
        expected = {a["name"]: a["digest"][7:] for a in release["assets"]}
        self.assertFalse(inspect_release(release, COMMIT, expected, COMMIT, COMMIT))
        draft = dict(release, draft=True, immutable=False, assets=release["assets"][:1])
        self.assertEqual(inspect_release(draft, COMMIT, expected, None, None), {ARCHIVE, "candidate.json"})
        for change in (dict(assets=draft["assets"]), dict(immutable=False), dict(target_commitish=BASE),
                       dict(assets=[dict(asset(ARCHIVE), digest="sha256:" + "f" * 64)]),
                       dict(assets=[asset("other")]), dict(assets=[dict(asset(ARCHIVE), state="starter")])):
            with self.subTest(change=change), self.assertRaises(ValueError):
                inspect_release(dict(release, **change), COMMIT, expected, COMMIT, None)
        for state, binary, swift in ((None, COMMIT, None), (draft, None, COMMIT), (release, BASE, None),
                                     (release, COMMIT, BASE), (release, None, COMMIT)):
            with self.subTest(binary=binary, swift=swift), self.assertRaises(ValueError):
                inspect_release(state, COMMIT, expected, binary, swift)
        for invalid in ([dict(STARTER, size=1)], [dict(STARTER, digest="sha256:" + APPROVAL)],
                        [dict(STARTER, name="unknown")], [STARTER, asset("candidate.json")],
                        [dict(STARTER, state="uploaded")], [dict(STARTER, id=None)]):
            with self.subTest(assets=invalid), self.assertRaisesRegex(ValueError, "Unexpected release asset"):
                inspect_release(dict(draft, assets=invalid), COMMIT, expected, None, None)
        with self.assertRaisesRegex(ValueError, "Unexpected release asset"):
            inspect_release(dict(release, assets=[STARTER]), COMMIT, expected, COMMIT, None)

    @patch("swift_release.command")
    @patch("swift_release.remote")
    def test_tag_is_create_only_and_checks_readback(self, remote, command):
        remote.side_effect = [COMMIT, BASE, None, COMMIT, None, BASE]
        ensure_tag(DISTRIBUTION, VERSION, COMMIT)
        with self.assertRaises(ValueError):
            ensure_tag(DISTRIBUTION, VERSION, COMMIT)
        command.assert_not_called()
        ensure_tag(DISTRIBUTION, VERSION, COMMIT)
        command.assert_called_once_with("gh", "api", "--method", "POST", f"repos/{DISTRIBUTION}/git/refs",
                                        "-f", f"ref=refs/tags/{VERSION}", "-f", f"sha={COMMIT}")
        with self.assertRaises(ValueError):
            ensure_tag(DISTRIBUTION, VERSION, COMMIT)

    @patch("swift_release.check_bundle", return_value=COMMIT)
    @patch("swift_release.remote")
    @patch("swift_release.find_release")
    @patch("swift_release.command")
    def test_retry_finishes_only_the_missing_upload_then_a_second_retry_writes_nothing(
            self, command, find, remote, bundle):
        with tempfile.TemporaryDirectory() as work:
            root = Path(work)
            (root / "apple").mkdir()
            files = {}
            for name in ("package.bundle", "package.json", "WalletCore.zip", ARCHIVE):
                data = name.encode()
                if name == "package.json":
                    data = json.dumps(dict(commit=COMMIT, base=BASE, repository=DISTRIBUTION)).encode()
                (root / "apple" / name).write_bytes(data)
                files["apple/" + name] = sha(data)
            record = dict(version=VERSION, swift_commit=COMMIT, files=files)
            release = published()
            release["assets"][-1]["digest"] = "sha256:" + APPROVAL
            draft = dict(release, draft=True, immutable=False, body=APPROVAL)
            partial = dict(draft, assets=draft["assets"][:2])
            interrupted = dict(draft, assets=partial["assets"] + [STARTER])
            remote.side_effect = lambda repo, ref: COMMIT if ref == "refs/heads/main" else None
            for other in (dict(interrupted, body="different"), dict(interrupted, id=46), draft):
                find.side_effect = [interrupted, other]
                with self.subTest(other=other), self.assertRaises(ValueError):
                    promote(root, record, APPROVAL, False)
                command.assert_not_called()
            state = interrupted
            find.side_effect = lambda tag: state

            def github(*args):
                nonlocal state
                if "DELETE" in args:
                    state = partial
                elif "upload" in args:
                    state = draft
                elif "draft=false" in args:
                    state = release
                    remote.side_effect = lambda repo, ref: None if ref == "refs/tags/" + VERSION else COMMIT

            command.side_effect = github
            promote(root, record, APPROVAL, False)
            self.assertEqual(command.call_args_list[0].args, ("gh", "api", "--method", "DELETE",
                                                              f"repos/{DISTRIBUTION}/releases/assets/19"))
            uploads = [c.args for c in command.call_args_list if c.args[:3] == ("gh", "release", "upload")]
            self.assertEqual(uploads, [("gh", "release", "upload", "walletcore-" + VERSION,
                                        root / "candidate.json", "--repo", DISTRIBUTION)])
            self.assertEqual(command.call_count, 3)
            self.assertIn("draft=false", command.call_args.args)
            command.reset_mock()
            promote(root, record, APPROVAL, False)
            command.assert_not_called()

    def test_real_bundle_must_have_one_parent_and_only_generated_changes_after_transition(self):
        with tempfile.TemporaryDirectory() as work:
            directory = Path(work)
            repo = directory / "distribution"
            bundle = directory / "test.bundle"

            def git(*args):
                return subprocess.check_output(["git", "-C", repo, "-c", "user.name=Test",
                                                "-c", "user.email=test@example.org", "-c", "commit.gpgsign=false",
                                                *args], text=True, stderr=subprocess.PIPE).strip()

            repo.mkdir()
            git("init", "-b", "main")
            git("commit", "--allow-empty", "-m", "transition")
            base = git("rev-parse", "HEAD")
            for path, error in (("Package.swift", None), (".github/config", "generated"),
                                (".github/workflows/release.yml", "previous")):
                (repo / path).parent.mkdir(parents=True, exist_ok=True)
                (repo / path).write_text("test")
                git("add", path)
                git("commit", "-m", path)
                commit = git("rev-parse", "HEAD")
                git("bundle", "create", str(bundle), "HEAD", "^" + base)
                if error:
                    with self.assertRaisesRegex(ValueError, error):
                        check_bundle(repo, bundle, base, commit)
                else:
                    self.assertEqual(check_bundle(repo, bundle, base, commit), commit)
                    with self.assertRaisesRegex(ValueError, "single distribution commit"):
                        check_bundle(repo, bundle, BASE, commit)
                base = commit
