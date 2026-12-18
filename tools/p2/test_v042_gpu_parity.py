import csv
from pathlib import Path
import struct
import tempfile
import unittest

import v042_gpu_parity as parity


def bits(x):
    return struct.pack(">f",x).hex()


class ParityTester(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root=Path(self.temp.name).resolve()
        self.trace=self.root/"trace.csv"
        self.gles=self.root/"gles.csv"
        self.vk=self.root/"vk.csv"

    def write_trace(self,*,y=449,g=449,raw=-0.002,remove=None,repeated=False):
        with self.trace.open("w",newline="") as f:
            writer=csv.writer(f)
            writer.writerow(("x","yTop","yGL","stage","channel","bits"))
            for c in range(3):
                q=-8/4096
                rows={"norm":.25,"input":.25,"half":.25,"gles-raw":raw,"vk-raw":raw,
                      "gles-q":q,"vk-q":q,"gles-coordinate":(17.5,g+0.5,1.0)[c]}
                for key,val in rows.items():
                    if (c,key)==remove: continue
                    writer.writerow((17,y,g,key,c,bits(val)))
            if repeated:
                writer.writerow((17,y,g,"norm",0,bits(.25)))

    def write_rgb(self,where,patch=False):
        with where.open("w",newline="") as f:
            writer=csv.writer(f)
            writer.writerow(("x","yTop","yGL","r","g","b","vkQR","vkQG","vkQB"))
            writer.writerow((17,449,449,14441,46322,442 if patch else 441,
                             *(bits((-7 if patch else -8)/4096),bits(-8/4096),bits(-8/4096))))

    def test_native_rows_repeat_and_false_mirror(self):
        self.write_trace()
        got=parity.compare(self.trace)
        self.assertEqual(got["points"],1)
        self.assertEqual(got["observed_differences"]["raw_bits"],0)
        self.write_trace(g=3495-449)
        with self.assertRaisesRegex(ValueError,"offscreen export"):
            parity.compare(self.trace)
        self.write_trace(repeated=True)
        with self.assertRaisesRegex(ValueError,"repeated stage"):
            parity.compare(self.trace)

    def test_missing_channel(self):
        self.write_trace(remove=(2,"half"))
        with self.assertRaisesRegex(ValueError,"incomplete"):
            parity.compare(self.trace)

    def test_control_artifact_preserves_exact_mismatch(self):
        self.write_trace()
        self.write_rgb(self.gles)
        self.write_rgb(self.vk)
        got=parity.compare(self.trace,self.gles,self.vk)
        self.assertEqual(got["observed_differences"]["untouched_vk_residual_bits"],0)
        self.assertEqual(got["observed_differences"]["rgb16_pixels"],0)
        self.write_rgb(self.vk,True)
        got=parity.compare(self.trace,self.gles,self.vk)
        self.assertEqual(got["observed_differences"]["untouched_vk_residual_bits"],1)
        self.assertEqual(got["observed_differences"]["rgb16_pixels"],1)

    def test_scratch_is_new_external_absolute_path(self):
        checkout=self.root/"checkout"; checkout.mkdir()
        with self.assertRaisesRegex(ValueError,"exists|must not exist"):
            parity.validate_destination(checkout,checkout)
        with self.assertRaisesRegex(ValueError,"within"):
            parity.validate_destination(checkout,checkout/"new")
        with self.assertRaisesRegex(ValueError,"absolute"):
            parity.validate_destination(checkout,Path("not-absolute"))
        outside=self.root/"new"
        self.assertEqual(parity.validate_destination(checkout,outside),outside)
        outside.symlink_to(self.root/"missing",target_is_directory=True)
        with self.assertRaisesRegex(ValueError,"must not exist"):
            parity.validate_destination(checkout,outside)

    def test_unknown_dng_refused(self):
        test=self.root/"not-approved.dng"
        test.write_bytes(b"synthetic test impostor")
        with self.assertRaisesRegex(ValueError,"only the documented public"):
            parity.verify_raw(test)

    def test_point_list_is_bounded_and_new(self):
        inp=self.root/"archive.csv"; out=self.root/"targets.csv"
        inp.write_text("x,y\n"+"".join(f"{i},0\n" for i in range(111)))
        parity.make_points(inp,out)
        self.assertEqual(len(out.read_text().splitlines()),124)
        with self.assertRaises(FileExistsError): parity.make_points(inp,out)


if __name__=="__main__":
    unittest.main()
