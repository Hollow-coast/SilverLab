# Scanner & Print Density Calibration Notes (SilverLab v3.5)

> Methodology reference compiled from open-source film-scanning research:
> - **DiVERE-Negative** (MIT License) — Status M density workflow, density crosstalk matrix, optical paper curve structure.
> - **NegICC** (study/methodology reference only; no GPL code copied) — IT8 transmission target profiling, triband filter crosstalk, dark/light reference procedure.
>
> **Important:** SilverLab does **not** claim universal calibration to any physical lab scanner. Hardware scanner ICC/cLUT profiles are strictly tied to a specific light source, lens, sensor, and operator workflow.

---

## 1. Dark / Light Reference Transmittance Procedure

To convert raw scanner sensor counts $S$ into analytical optical density $D_{\text{scan}}$:

1. Capture a **dark frame** $S_{\text{dark}}$ (lamp off / shutter closed) to measure sensor black floor.
2. Capture a **clear-base / open-gate light frame** $S_{\text{light}}$ (unexposed film base or empty gate).
3. Compute linear transmittance and raw optical density per channel:
   $$T = \text{clamp}\!\left(\frac{S - S_{\text{dark}}}{S_{\text{light}} - S_{\text{dark}}},\; 10^{-4},\; 1.0\right), \qquad D_{\text{scan}} = -\log_{10}(T)$$

## 2. Crosstalk Matrix (Status M → Print / Analytical Density)

Because C-41 / ECN-2 cyan, magenta, and yellow dyes have overlapping spectral absorption tails (unwanted secondary absorptions) and real scanner LED/CCD channels have finite bandwidth, raw measured densities $D_{\text{scan}}$ exhibit cross-channel leakage:

$$D_{\text{print}} = \mathbf{M}_{\text{density}} \cdot D_{\text{scan}} + \mathbf{b}_{\text{offset}}$$

Where $\mathbf{M}_{\text{density}}$ is a $3 \times 3$ **Status M → Print Density crosstalk matrix** (diagonal $> 1.0$, negative off-diagonals removing unwanted dye absorption crosstalk, stored optionally in `ScannerProfile.densityMatrix`).

## 3. Optical Paper Curve Format (Endura-like RA-4)

Following the density-domain inversion stage, optical photographic paper responds to log-exposure $\log_{10}(E_{\text{paper}}) = -D_{\text{print}} + E_{\text{bias}}$ via a steep, S-shaped characteristic curve (typical RA-4 contrast $\gamma_{\text{paper}} \approx 2.2\text{–}2.8$ in density vs $\log_{10} E$, with deep organic $D_{\max} \approx 2.3\text{–}2.5$ and creamy baryta/RC paper white $D_{\min}$).

In SilverLab `ScannerProfile`:
- `densityMatrix: FloatArray?` — optional 3×3 Status M / crosstalk matrix applied in density space.
- `paperCurveId: String?` — optional identifier of the optical paper characteristic curve (e.g. `endura_premier_ra4`, `ilford_multigrade_fb`).
- `calibrationNote: String?` — explicit provenance note clarifying whether the profile is an idealized model or derived from published open-source spectral tables (never claiming universal real-lab calibration).
