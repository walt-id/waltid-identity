from io import BytesIO
from pathlib import Path
import runpy
import tarfile
import tempfile
import unittest

from maven import sha

versions = runpy.run_path(str(Path(__file__).resolve().parents[2] / "docs/mobile-sdk-api/versions.py"))


class SiteAssemblyTest(unittest.TestCase):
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
