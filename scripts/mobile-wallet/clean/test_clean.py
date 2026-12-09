from io import BytesIO
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from zipfile import ZIP_DEFLATED, ZipFile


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

    def scan(self):
        return subprocess.run(
            [sys.executable, Path(__file__).with_name("check_paths.py"), self.repo],
            capture_output=True, text=True,
        )

    def test_klib_ir_distinguishes_neutral_and_personal_sources(self):
        klib = self.repo / "library.klib"
        member = "default/ir/strings.knt"
        klib.write_bytes(archive(member, b"\x00/tmp/walt-wallet-stage/waltid-identity/File.kt\xff"))
        result = self.scan()
        self.assertEqual(result.returncode, 0, result.stderr)
        klib.write_bytes(archive(member, b"\x00/Users/another-developer/work/File.kt\xff"))
        result = self.scan()
        self.assertEqual(result.returncode, 1)
        self.assertIn(member, result.stderr)

    def test_nested_android_bytecode_and_plain_metadata(self):
        jar = archive("Example.class", b"C:\\Users\\developer\\File.kt")
        (self.repo / "library.aar").write_bytes(archive("classes.jar", jar))
        (self.repo / "library.module").write_text('{"url":"file:///home/developer/project"}')
        result = self.scan()
        self.assertEqual(result.returncode, 1)
        self.assertIn("library.aar!classes.jar!Example.class", result.stderr)
        self.assertIn("library.module", result.stderr)

    def test_no_pass_for_missing_or_unreadable_inputs(self):
        self.assertNotEqual(self.scan().returncode, 0)
        (self.repo / "library.aar").write_bytes(archive("classes.jar", b"truncated"))
        result = self.scan()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("library.aar!classes.jar", result.stderr)


if __name__ == "__main__":
    unittest.main()
