import copy
import hashlib
import unittest

import v042_grain_a1 as a


class GrainA1Tests(unittest.TestCase):
    def records(self):
        def row(i,pitch,stock,mode,condition,value,push,seed,roi):
            return dict(case=f"scene-{i:03d}-{pitch}",stock=stock,profile=a.PROFILES[stock],
                        mode=mode,condition=condition,setting=value,push=push,seed=str(seed),roi=roi,
                        pitch=pitch,side=384//pitch,rays=16,phase=int(seed>=0),seedSHA="-" if seed<0
                        else hashlib.sha256((a.SEED_DOMAIN+str(seed)).encode()).hexdigest())
        scenes=[(s,"PHYSICAL","slope-logH",ev,0,-1,0) for s in a.PROFILES for ev in (-2,0,2)]
        for s in ("fuji_velvia_50","kodak_tmax_100"):
            for roi in range(4):
                for seed in (-1,17,29):
                    if s=="fuji_velvia_50":
                        scenes.append((s,"RMS_48","absolute-1",1,0,seed,roi))
                    scenes.append((s,"RMS_48","net-1",1,0,seed,roi))
        scenes.extend((("kodak_vision3_500t","SCAN_16","slope-logH",0,0,-1,0),
                       ("ilford_hp5_400","PHYSICAL","scanner-pushed",0,2,-1,0),
                       ("kodak_portra_400","PHYSICAL","zero",0,0,-1,0)))
        return [row(i,p,*descriptor) for i,descriptor in enumerate(scenes) for p in (3,6)]

    def test_fractional_aperture_and_fft(self):
        a.selfcheck()

    def test_complete_run(self):
        a.schema(self.records())

    def test_partial_run(self):
        with self.assertRaisesRegex(ValueError,"all 114"):
            a.schema(self.records()[:-2])

    def test_duplicate_case_name(self):
        rows=self.records()
        rows[-1]=copy.copy(rows[0])
        with self.assertRaisesRegex(ValueError,"duplicate case"):
            a.schema(rows)

    def test_matching_dimensions_not_enough(self):
        rows=self.records()
        rows[1]["setting"]=1
        with self.assertRaisesRegex(ValueError,"scene pairing"):
            a.schema(rows)

    def test_wrong_seed_or_phase(self):
        rows=self.records()
        for row in rows:
            if row["phase"]==1:
                row["seedSHA"]="-"
                break
        with self.assertRaisesRegex(ValueError,"phase identity"):
            a.schema(rows)


if __name__=="__main__":
    unittest.main()
