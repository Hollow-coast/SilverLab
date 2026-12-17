"""Generate compact grain kernels from the single-pass HP5 EI1600 profile."""
import json, sys
import numpy as np

d = json.load(open(sys.argv[1]))
assert (d['name'], d['n_frames'], d['pixel_pitch_um']) == ('hp5-plus-ei1600-1pass', 114, 6.35)
rows = []
for r in d['per_bin']:
    if min(r.get('corr_rg', 0), r.get('corr_gb', 0)) < 0.9:
        break
    assert abs(r['d_mid'] - (len(rows) * 0.1 + .05)) < 1e-6
    coefficients = []
    for axis in ['x', 'y']:
        ac = r['autocorr_' + axis]
        # Spectral factor of measured axial covariance, truncated at two
        # scanner samples either side. GLSL normalises variance after mixing.
        ac = np.array(ac + [0.] * 15 + ac[:0:-1])
        spectrum = np.fft.fft(ac).real.clip(0)
        taps = np.fft.ifft(np.sqrt(spectrum)).real[:3]
        coefficients.extend(taps[1:] / taps[0])
    rows.append((r['sigma_grain_common'], *coefficients))
assert len(rows) == 22
print('const float HP5_SIGMA[22] = float[22](\n    ' + ', '.join('%.7f'%v[0] for v in rows) + ');')
print('const vec4 HP5_TAPS[22] = vec4[22](\n    ' + ',\n    '.join(
    'vec4(%.7f, %.7f, %.7f, %.7f)' % v[1:] for v in rows) + ');')
