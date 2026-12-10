from io import BytesIO
from pathlib import Path
import tempfile
import unittest
from zipfile import ZIP_DEFLATED, ZipFile

from check_paths import check_paths


def archive(name, contents):
    data = BytesIO()
    with ZipFile(data, "w", ZIP_DEFLATED) as output:
        output.writestr(name, contents)
    return data.getvalue()


class PathScanTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.repo = Path(temp.name)

    def test_klib_ir_distinguishes_neutral_and_personal_sources(self):
        klib = self.repo / "library.klib"
        member = "default/ir/strings.knt"
        klib.write_bytes(archive(member, b"\x00/tmp/walt-wallet-stage/waltid-identity/File.kt\xff"))
        check_paths(self.repo)
        klib.write_bytes(archive(member, b"\x00/Users/another-developer/work/File.kt\xff"))
        with self.assertRaisesRegex(ValueError, member):
            check_paths(self.repo)

    def test_nested_android_bytecode_and_plain_metadata(self):
        jar = archive("Example.class", b"C:\\Users\\developer\\File.kt")
        (self.repo / "library.aar").write_bytes(archive("classes.jar", jar))
        (self.repo / "library.module").write_text('{"url":"file:///home/developer/project"}')
        with self.assertRaises(ValueError) as error:
            check_paths(self.repo)
        self.assertIn("library.aar!classes.jar!Example.class", str(error.exception))
        self.assertIn("library.module", str(error.exception))

    def test_no_pass_for_missing_or_unreadable_inputs(self):
        with self.assertRaisesRegex(ValueError, "no Maven archives"):
            check_paths(self.repo)
        (self.repo / "library.aar").write_bytes(archive("classes.jar", b"truncated"))
        with self.assertRaisesRegex(ValueError, "library.aar!classes.jar"):
            check_paths(self.repo)
