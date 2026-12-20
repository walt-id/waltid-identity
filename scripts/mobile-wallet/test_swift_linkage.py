from pathlib import Path
import plistlib
import tempfile
import unittest
from unittest.mock import patch

from qualification.swift_linkage import check_linkage


class LinkageTest(unittest.TestCase):
    def test_check_symbols_instead_of_counting_framework_filenames(self):
        with tempfile.TemporaryDirectory() as work:
            app = Path(work)
            for name in ("WalletSDK", "WalletSDKShared", "WalletSDKKeychainRecovery", "WalletCore"):
                (app / f"Frameworks/{name}.framework").mkdir(parents=True)
            extension = app / "Extensions/IdentityDocumentProvider.appex"
            extension.mkdir(parents=True)
            for path in (app, app / "Frameworks/WalletSDK.framework", extension):
                (path / "Info.plist").write_bytes(plistlib.dumps(
                    {"MinimumOSVersion": "26.0" if path == extension else "18.5"}))
            owners = {"WalletSDK"}
            missing = set()

            def tool(command, **kwargs):
                name = command[-1].name
                if command[1] == "otool":
                    return "" if name in missing else "@rpath/WalletSDK.framework/WalletSDK (compatibility version 1)"
                return b"_OBJC_CLASS_$_WalletCoreWallet\n" if name in owners else b"_other\n"

            with patch("qualification.swift_linkage.subprocess.check_output", side_effect=tool):
                self.assertEqual(check_linkage(app)["walletCoreOwner"], "Frameworks/WalletSDK.framework/WalletSDK")
                owners.add("IdentityDocumentProvider")
                with self.assertRaisesRegex(ValueError, "only in the shared facade"):
                    check_linkage(app)
                owners.clear()
                with self.assertRaisesRegex(ValueError, "only in the shared facade"):
                    check_linkage(app)
                owners.add("WalletSDK")
                missing.add("IdentityDocumentProvider")
                with self.assertRaisesRegex(ValueError, "must link"):
                    check_linkage(app)
                (extension / "Info.plist").write_bytes(plistlib.dumps({"MinimumOSVersion": "18.5"}))
                with self.assertRaisesRegex(ValueError, "minimum iOS version"):
                    check_linkage(app)
