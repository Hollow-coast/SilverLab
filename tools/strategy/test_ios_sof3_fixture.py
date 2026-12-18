import hashlib
import json
from pathlib import Path
import tempfile
import unittest

from ios_raw_code_fixture import verify
from ios_sof3_fixture import make


class SOF3FixtureTests(unittest.TestCase):
    def test_independent_pairs_match_known_active_codes_and_sites(self):
        for depth in (12, 16):
            stream, sm = make(f"native{depth}")
            plain, pm = make(f"plain{depth}")
            self.assertNotEqual(stream, plain)
            self.assertEqual(hashlib.sha256(stream).hexdigest(), sm["originalSHA256"])
            self.assertEqual(hashlib.sha256(plain).hexdigest(), pm["originalSHA256"])
            self.assertEqual(sm["activeSHA256"], pm["activeSHA256"])
            val = sm["visible"]
            self.assertEqual(val, pm["visible"])
            self.assertEqual((val["width"], val["height"], sm["nativeRender"]), (381, 255, [253, 377]))
            self.assertEqual([val["sites"][s]["samples"] for s in ("R","G_R","G_B","B")],
                             [24448,24320,24257,24130])
            self.assertEqual(val["white"], 55000 >> (16-depth))
            self.assertEqual(val["sites"]["B"]["clipped"], 24130)

    def test_visible_contract_requires_independent_numbers_or_exact_refusal(self):
        for name in ("native12","plain16","incomplete","multi"):
            _, m = make(name)
            oracle = m["visible"]
            with tempfile.TemporaryDirectory() as d:
                p = Path(d)/"visible.json"
                values = dict(oracle)
                if "sites" in values:
                    values["sites"] = [dict(v,site=k) for k,v in values["sites"].items()]
                p.write_text(json.dumps(values))
                verify(p, oracle)
                if "sites" in values:
                    values["sites"][0]["p999"] += 1
                else:
                    self.assertEqual(values["reason"],"storage")
                    values["state"] = "ready"
                    values["sites"] = []
                p.write_text(json.dumps(values))
                with self.assertRaises(AssertionError):
                    verify(p,oracle)
