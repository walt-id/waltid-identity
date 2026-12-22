import json
import tempfile
from pathlib import Path
import unittest

from references import prepare


class ReferenceTest(unittest.TestCase):
    def test_self_links_are_versioned_without_changing_other_releases_or_guides(self):
        with tempfile.TemporaryDirectory() as work:
            root = Path(work)
            version = "1.4.0-alpha02"
            kotlin = root / "html" / version / "wallet-mobile/index.html"
            kotlin.parent.mkdir(parents=True)
            kotlin.write_text("https://sdk.docs.walt.id/wallet-mobile/wallet.html#open")
            swift = root / "ios-html" / version
            for module in ("walletsdk", "walletsdkkeychainrecovery", "walletsdkenterprisecustody"):
                index = swift / "documentation" / module / "index.html"
                index.parent.mkdir(parents=True)
                index.touch()
                page = swift / "data/documentation" / (module + ".json")
                page.parent.mkdir(parents=True, exist_ok=True)
                page.write_text('{"metadata":{"platforms":[{"name":"iOS","introducedAt":"18.5"}]},'
                                '"links":["https://ios-sdk.docs.walt.id/documentation/walletsdk/",'
                                '"https://ios-sdk.docs.walt.id/1.4.0-alpha01/documentation/walletsdk/",'
                                '"https://docs.walt.id/community-stack/mobile-wallet/"]}')
            provider = swift / "data/documentation/provider.json"
            provider.write_text(
                r'{"references":{"https://ios-sdk.docs.walt.id/documentation/walletsdkkeychainrecovery/":{'
                r'"identifier":"https:\/\/ios-sdk.docs.walt.id\/documentation\/walletsdkkeychainrecovery\/",'
                r'"url":"https:\/\/ios-sdk.docs.walt.id\/documentation\/walletsdkkeychainrecovery\/"}}}')
            prepare(root, version)
            keychain = "https://ios-sdk.docs.walt.id/1.4.0-alpha02/documentation/walletsdkkeychainrecovery/"
            self.assertEqual(json.loads(provider.read_text())["references"],
                             {keychain: {"identifier": keychain, "url": keychain}})
            self.assertEqual(kotlin.read_text(), "https://sdk.docs.walt.id/1.4.0-alpha02/wallet-mobile/wallet.html#open")
            self.assertEqual(page.read_text(), '{"metadata":{"platforms":[{"name":"iOS","introducedAt":"18.5"}]},'
                             '"links":["https://ios-sdk.docs.walt.id/1.4.0-alpha02/documentation/walletsdk/",'
                             '"https://ios-sdk.docs.walt.id/1.4.0-alpha01/documentation/walletsdk/",'
                             '"https://docs.walt.id/community-stack/mobile-wallet/"]}')
            page.write_text(page.read_text().replace("18.5", "15.4"))
            with self.assertRaisesRegex(ValueError, "minimum for walletsdkenterprisecustody"):
                prepare(root, version)
            page.unlink()
            with self.assertRaisesRegex(ValueError, "walletsdkenterprisecustody"):
                prepare(root, version)
