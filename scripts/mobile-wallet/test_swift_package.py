import unittest

from maven import sha
from swift_package import DISTRIBUTION, check_distribution_paths, manifest


class SwiftManifestTest(unittest.TestCase):
    def test_release_excludes_checkout_and_dependency_source_paths(self):
        resource = b"/Users/runner/.conan2/p/b/opense54d0c42c01bd/p/res"
        check_distribution_paths("WalletCore", resource + b'/cert.pem\0')
        for name, value in (("WalletCore", resource + b"/Sources/file.kt\0"),
                            ("WalletCore", resource + b"\0/home/dev/lib.kt"),
                            ("WalletCore", b"/private/tmp/wallet-swift.run/identity"),
                            ("Module.swiftinterface", resource + b"\0")):
            with self.subTest(value=value), self.assertRaisesRegex(ValueError, "Development path"):
                check_distribution_paths(name, value)

    def test_published_alpha01_manifest_is_reproduced_byte_for_byte(self):
        # walt-id/waltid-wallet-sdk-ios at tag 1.4.0-alpha01, commit 7a9dc43e58.
        swift = manifest("1.4.0-alpha01", "05172e9f03370a7eb8b4c053be0eb2cd2fc58ac9f0dcb50cfb153c8a053b1be6",
                         "4.19.0", DISTRIBUTION)
        self.assertEqual(sha(swift.encode()), "6f7a90c5048111e3eef6cfe199ac30f5113e876f3f6cd5c014dbe989c8a7533e")

    def test_future_versions_keep_the_package_identity_and_pin_their_own_binary(self):
        swift = manifest("1.4.0-alpha03", "c" * 64, "4.20.0", DISTRIBUTION)
        self.assertIn("https://github.com/walt-id/waltid-wallet-sdk-ios/releases/download/"
                      "walletcore-1.4.0-alpha03/WalletCore.zip", swift)
        self.assertIn('checksum: "' + "c" * 64 + '"', swift)
        self.assertIn('exact: "4.20.0"', swift)
        for marker in ("Fixtures", "path:", "testTarget", "swift-docc-plugin", "alpha01"):
            self.assertNotIn(marker, swift)
        with self.assertRaisesRegex(ValueError, "repository"):
            manifest("1.4.0-alpha02", "c" * 64, "4.19.0", "walt-id/waltid-identity")
