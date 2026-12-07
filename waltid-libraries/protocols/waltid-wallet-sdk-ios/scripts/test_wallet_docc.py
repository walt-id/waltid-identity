import json
from pathlib import Path
import tempfile
import unittest

from wallet_docc import check_archive, install_archive, public_declarations


class IOSReferenceTest(unittest.TestCase):
    def test_failed_install_preserves_last_generated_archive(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            archive = root / "WalletSDK.doccarchive"
            page = archive / "data/documentation/walletsdk.json"
            page.parent.mkdir(parents=True)
            page.write_text("previous")
            with self.assertRaises(FileNotFoundError):
                install_archive(root / "absent", archive)
            self.assertEqual("previous", page.read_text())

            link = root / "linked"
            link.symlink_to(archive, target_is_directory=True)
            with self.assertRaises(SystemExit):
                install_archive(root / "absent", link)
            self.assertEqual("previous", page.read_text())

    def test_compiled_member_missing_from_both_graph_and_archive(self):
        # The old gate passed this shape because all the pages DocC received had coverage.
        module = {"children": [
            {"declKind": "Struct", "printedName": "Store", "usr": "store", "children": [
                {"declKind": "Func", "printedName": "save()", "usr": "save"},
            ]},
            {"declKind": "Class", "printedName": "Bridge", "usr": "spi", "declAttributes": ["SPIAccessControl"]},
        ]}
        minimum = (15, 4, 0)
        declarations = dict(public_declarations(module, minimum))
        with tempfile.TemporaryDirectory() as directory:
            archive = Path(directory)
            pages = archive / "data/documentation"
            pages.mkdir(parents=True)
            (pages / "store.json").write_text(json.dumps({
                "metadata": {"externalID": "store", "title": "Store",
                             "platforms": [{"name": "iOS", "introducedAt": "15.4"}]},
                "identifier": {"url": "store"},
                "abstract": [{"text": "A store."}],
            }))
            (archive / "documentation-coverage.json").write_text(json.dumps([
                {"referencePath": "store", "hasAbstract": True},
            ]))
            with self.assertRaises(SystemExit) as failure:
                check_archive(archive, minimum, {"store": {}}, declarations)
            self.assertEqual(str(failure.exception).splitlines()[1:], ["Missing iOS symbol page for Store.save() (save)"])


if __name__ == "__main__":
    unittest.main()
