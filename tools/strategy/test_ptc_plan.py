import json
from pathlib import Path
import tempfile
import unittest

import ptc
from ptc_plan import plan


class PlanTest(unittest.TestCase):
    def draft(self, repeats=1, iso=100):
        return plan("wide", "single", "locked", iso, .01, [64, 64, 128, 128], repeats)

    def test_partition(self):
        pairs = self.draft(8)["pairs"]
        self.assertEqual(len(pairs), 72)
        self.assertEqual(len({f for p in pairs for f in p["files"]}), 144)
        self.assertEqual({p["level"] for p in pairs if p["kind"] == "holdout"},
                         {"flat-03", "flat-06"})
        self.assertEqual(sum(p["kind"] == "dark" for p in pairs), 8)

    def test_requires_attestation(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "draft.json"
            path.write_text(json.dumps(self.draft()))
            with self.assertRaisesRegex(ptc.RawError, "attest"):
                ptc.manifest(path)

    def test_limits(self):
        for count in (0, 34):
            with self.assertRaises(ValueError):
                self.draft(count)
        with self.assertRaises(ptc.RawError):
            self.draft(iso=0)
