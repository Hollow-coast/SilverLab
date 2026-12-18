from array import array
from pathlib import Path
import tempfile
import unittest

from ptc_fixture import dng, W, H
from ptc_dng import NativeDng, RawError, IDENTITY_WARP


class OpcodeTest(unittest.TestCase):
    def test_exact_identity_only(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "raw.dng"
            def write(data):
                path.write_bytes(dng(array("H", [400]) * (W * H), 100, opcode3=data))
            write(None)
            with NativeDng(path) as d:
                expected = d.digests()[1]
            write(IDENTITY_WARP)
            with NativeDng(path) as d:
                self.assertEqual(expected, d.digests()[1])
            for data in (IDENTITY_WARP[:-1], IDENTITY_WARP + b"x",
                         IDENTITY_WARP.replace(b"\x3f\xf0", b"\x3f\xe0")):
                write(data)
                with self.assertRaises(RawError):
                    NativeDng(path)
