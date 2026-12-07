import json
from pathlib import Path
import tempfile
import unittest

from wallet_docc import check_archive, public_declarations


class IOSReferenceTest(unittest.TestCase):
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
