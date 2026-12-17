from io import BytesIO
from pathlib import Path
import runpy
import shutil
import subprocess
import tarfile
import tempfile
import textwrap
import unittest

from maven import sha

ROOT = Path(__file__).resolve().parents[2]
versions = runpy.run_path(str(ROOT / "docs/mobile-sdk-api/versions.py"))


class SiteAssemblyTest(unittest.TestCase):
    def test_promoting_a_stack_staged_before_the_sdk_rollout_would_lose_a_version(self):
        check = versions["check_sites"]
        with tempfile.TemporaryDirectory() as work:
            required, staged = Path(work) / "required", Path(work) / "staged"
            for version in ("1.4.0-alpha01", "1.4.0-alpha02"):
                for path in (f"html/{version}/wallet-mobile/index.html", f"ios-html/{version}/data/walletsdk.json"):
                    file = required / path
                    file.parent.mkdir(parents=True)
                    file.write_text(version)
                if version == "1.4.0-alpha01":
                    shutil.copytree(required, staged)
                    (staged / "html/index.html").write_text("stack landing page")
                    check(required, staged)
            with self.assertRaisesRegex(ValueError, "alpha02"):
                check(required, staged)
            shutil.copytree(required, staged, dirs_exist_ok=True)
            check(required, staged)
            (staged / "ios-html/1.4.0-alpha01/data/walletsdk.json").write_text("changed")
            with self.assertRaisesRegex(ValueError, "ios-html/1.4.0-alpha01"):
                check(required, staged)

    def test_production_uses_the_verified_image_even_if_the_stage_tag_moves(self):
        workflows = ROOT / ".github/workflows"
        promote = (workflows / "promote.yml").read_text()
        self.assertLess(promote.index('--verify-image "$image@$digest"'), promote.index("imagetools create"))
        self.assertIn("sdk-docs-digest: ${{ needs.retag.outputs.sdk-docs-digest }}", promote)
        deploy = (workflows / "deployment.yml").read_text().split("- name: Prepare CD -", 1)[1]
        script = textwrap.dedent(deploy.split("run: |\n", 1)[1].split("\n      - name:", 1)[0])
        script = script.replace("${{ matrix.services.name }}", "sdk-docs").replace("${{ matrix.services.k8s }}", ".")
        digest = "sha256:" + "1" * 64
        with tempfile.TemporaryDirectory() as work:
            for target, pin in (("prod", ""), ("prod", digest), ("dev", "")):
                manifest = f"deployment-{target}.yaml"
                shutil.copy(ROOT / "docs/mobile-sdk-api/k8s" / manifest, work)
                result = subprocess.run(["bash", "-ec", script.replace("${{ inputs.deployment }}", target)],
                                        cwd=work, env=dict(IMAGE_TAG="1.3.2", SDK_DOCS_DIGEST=pin))
                if target == "prod" and not pin:
                    self.assertNotEqual(result.returncode, 0)
                    continue
                result.check_returncode()
                image = "waltid/waltid-sdk-docs:1.3.2" + ("@" + digest if pin else "")
                self.assertIn(f"image: {image}\n", (Path(work) / "deployment_mod.yaml").read_text())

    def test_only_immutable_checksums_for_all_new_numbered_alphas(self):
        sites = versions["published_sites"]
        asset = dict(name="WalletSDK-1.4.0-alpha02-static-sites.tar.gz", digest="sha256:" + "a" * 64)
        release = dict(tag_name="walletcore-1.4.0-alpha02", draft=False, immutable=True, assets=[asset])
        skip = [dict(release, tag_name="walletcore-1.4.0-alpha01"), dict(release, draft=True),
                dict(release, tag_name="v1.3.2")]
        self.assertEqual(list(sites(skip + [release])), [("1.4.0-alpha02", "a" * 64)])
        for change in (dict(immutable=False), dict(assets=[]), dict(assets=[dict(asset, digest=None)])):
            with self.subTest(change=change), self.assertRaises(ValueError):
                list(sites([dict(release, **change)]))

    def test_restore_preserves_unversioned_and_historical_content(self):
        with tempfile.TemporaryDirectory() as work:
            root = Path(work)
            stable = root / "html/index.html"
            stable.parent.mkdir()
            stable.write_bytes(b"stable")
            archive = root / "sites.tar.gz"
            restore = versions["restore"]
            version = "1.4.0-alpha02"
            with tarfile.open(archive, "w:gz") as output:
                paths = [f"html/{version}/wallet-mobile/index.html", f"ios-html/{version}/index.html"]
                for module in ("walletsdk", "walletsdkkeychainrecovery", "walletsdkenterprisecustody"):
                    paths += [f"ios-html/{version}/documentation/{module}/index.html",
                              f"ios-html/{version}/data/documentation/{module}.json"]
                for name in paths:
                    info = tarfile.TarInfo(name)
                    info.size = 3
                    output.addfile(info, BytesIO(b"new"))
            digest = sha(archive.read_bytes())
            with self.assertRaisesRegex(ValueError, "checksum"):
                restore(archive, version, "0" * 64, root)
            with self.assertRaisesRegex(ValueError, "Unexpected reference bundle entry"):
                restore(archive, "1.4.0-alpha01", digest, root)
            restore(archive, version, digest, root)
            self.assertEqual(stable.read_bytes(), b"stable")
            self.assertEqual((root / paths[0]).read_bytes(), b"new")
            with self.assertRaisesRegex(ValueError, "overwrite"):
                restore(archive, version, digest, root)
