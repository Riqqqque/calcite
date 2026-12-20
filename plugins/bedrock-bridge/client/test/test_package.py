"""Test the package guard with inert byte strings. No guest is executed."""
from contextlib import redirect_stdout
from io import StringIO
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

import check


class PackageTests(unittest.TestCase):
    def setUp(self):
        sandbox = TemporaryDirectory(dir=check.HERE, prefix="test-shape-")
        self.addCleanup(sandbox.cleanup)
        self.work = Path(sandbox.name)
        self.out = self.work / "output"
        self.native = self.work / "bedclient.dll"
        self.wasm = self.work / "bedclient.wasm"
        self.manifest = self.work / "bedclient" / check.SIDE
        self.manifest.parent.mkdir()
        self.manifest.write_bytes(check.checked_source(check.HERE / "src/bedclient" / check.SIDE))
        markers = b" calcite_v1_on_call calcite_v1_on_load calcite_v1_on_unload calcite_v1_plugin_abi"
        self.native.write_bytes(b"MZ" + markers)
        self.wasm.write_bytes(b"\0asm\1\0\0\0" + markers)

    def stage(self):
        with redirect_stdout(StringIO()):
            check.package(self.out, self.native, self.wasm)
            check.verify(self.out)

    def test_both_platform_formats(self):
        self.stage()
        self.out = self.work / "linux"
        self.native = self.work / "bedclient.so"
        self.native.write_bytes(b"\x7fELF\x02" + self.wasm.read_bytes()[8:])
        self.stage()

    def test_reject_overwrite(self):
        self.stage()
        with self.assertRaisesRegex(ValueError, "new directory"):
            self.stage()

    def test_reject_mixed_variants(self):
        self.stage()
        (self.out / "native/plugins/bedclient.wasm").write_bytes(self.wasm.read_bytes())
        with self.assertRaisesRegex(ValueError, "exactly one binary"):
            check.verify(self.out)

    def test_reject_changed_bytes(self):
        self.stage()
        (self.out / "wasm/plugins/bedclient.wasm").write_bytes(self.wasm.read_bytes() + b"!")
        with self.assertRaisesRegex(ValueError, "digest mismatch"):
            check.verify(self.out)

    def test_reject_modified_capabilities(self):
        self.manifest.write_bytes(self.manifest.read_bytes() + b'grant = ["files"]\n')
        with self.assertRaisesRegex(ValueError, "manifest"):
            self.stage()
        self.assertFalse(self.out.exists())

    def test_reject_invalid_wasm(self):
        self.wasm.write_bytes(b"\0asm\1\0\0\0")
        with self.assertRaisesRegex(ValueError, "plugin format"):
            self.stage()
        self.assertFalse(self.out.exists())

    def test_reject_embedded_profile(self):
        if len(str(Path.home())) <= 3:
            self.skipTest("No distinct profile directory")
        data = self.wasm.read_bytes()
        for encoding in ("utf8", "utf-16le"):
            with self.subTest(encoding=encoding):
                self.wasm.write_bytes(data + Path.home().as_posix().encode(encoding))
                with self.assertRaisesRegex(ValueError, "neutral"):
                    self.stage()
                self.assertFalse(self.out.exists())
