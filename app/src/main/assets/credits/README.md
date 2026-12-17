# SilverLab credits and third-party data

SilverLab v3.6 bundles four clearly separated sets of third-party derived data,
with MIT and CC BY-SA 4.0 assets strictly isolated and attributed separately:

## MIT License
1. Spectral Film LUT (_sl Output 3D LUTs, Jan Lohse via Norton0924/OpenSourceLuts)
   -> `SPECTRAL_FILM_LUT_LICENSE.txt`, `SPECTRAL_FILM_LUT_ATTRIBUTION.txt`,
      data in `assets/outputluts/olut_*_sl.sl3d`.

## CC BY-SA 4.0
2. Fotufilm film profiles (MUAStudio Inc.)
   -> `FOTUFILM_ATTRIBUTION.txt`, `FOTUFILM_FILM-PROFILES.txt`,
      data in `assets/filmprofiles/*.slfp`.
3. spektrafilm / Pocket Spektra paper LUT pairs (Andrea Volpato)
   -> `SPEKTRAFILM_ATTRIBUTION.txt`, `SPEKTRAFILM_LICENSE.txt`,
      data in `assets/paperluts/*.sllut`.
4. spektrafilm-derived 7-EV latent spectral & grain tables (relaxer12/latent-spectral-tables)
   and _sk Output 3D LUTs (Norton0924/OpenSourceLuts)
   -> `LATENT_TABLES_ATTRIBUTION.txt`, `SPEKTRAFILM_LICENSE.txt`,
      data in `assets/latentprofiles/*.bin` and `assets/outputluts/olut_*_sk.sl3d`.

`CC-BY-SA-4.0.txt` is the full legal text of CC BY-SA 4.0.
`CHANGELOG.md` records every modification made to the source data.

None of these data sets constitute a universal calibration to a real laboratory scanner.
No GPL, Swift, Halide, or spektrafilm source code is included in SilverLab.
