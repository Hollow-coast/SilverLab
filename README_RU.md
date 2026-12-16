<div align="center">

<img src="docs/assets/logo.svg" width="112" height="112" alt="Логотип SilverLab" />

# SilverLab

**Плёночная камера и карманная фотолаборатория для Android и iOS**

[![Release](https://img.shields.io/badge/release-v0.40.1--beta-E88D4F?style=for-the-badge)](https://github.com/Hollow-coast/SilverLab/releases/tag/v0.40.1)
[![Android](https://img.shields.io/badge/Android-10%2B%20(API%2029--35)-3DDC84?style=for-the-badge&logo=android&logoColor=white)](#совместимость-с-устройствами)
[![iOS](https://img.shields.io/badge/iOS-17%2B%20(Swift%20%2B%20Metal)-000000?style=for-the-badge&logo=apple&logoColor=white)](#версия-для-ios-swift--metal)
[![GPU](https://img.shields.io/badge/GPU-Vulkan%201.1%20%2F%20GLES%203.0%20%2F%20Metal-5586A4?style=for-the-badge&logo=vulkan&logoColor=white)](#алгоритм-обработки)
[![Tests](https://img.shields.io/badge/unit%20tests-108%20passing-26F7C7?style=for-the-badge)](#сборка-из-исходников)
[![License](https://img.shields.io/badge/code-MIT-blue?style=for-the-badge)](LICENSE)

<p>
  <a href="https://github.com/Hollow-coast/SilverLab/releases/tag/v0.40.1">
    <img src="https://img.shields.io/badge/⬇%20СКАЧАТЬ%20SILVERLAB%20(APK%20%2F%20IPA)-E88D4F?style=for-the-badge&logo=android&logoColor=141418" height="42" alt="Скачать SilverLab APK / IPA" />
  </a>
</p>

<p>
  <a href="README.md">🇺🇸 English</a> &nbsp;|&nbsp; <b>🇷🇺 Русский</b>
</p>

<p>
  <a href="#скриншоты">Скриншоты</a> •
  <a href="#примеры-снимков">Примеры</a> •
  <a href="#алгоритм-обработки">Пайплайн</a> •
  <a href="#возможности">Возможности</a> •
  <a href="#структура-проекта">Структура</a> •
  <a href="#инструменты-и-данные">Инструменты</a> •
  <a href="#совместимость-с-устройствами">Совместимость</a> •
  <a href="#сборка-из-исходников">Сборка</a> •
  <a href="#лицензии-и-источники">Лицензии</a>
</p>

</div>

---

Штатные камеры смартфонов перед сохранением 8-битного JPEG прогоняют кадр через агрессивный шумодав, перешарп и HDR-компрессию, а обычные «плёночные» приложения лишь накладывают цветовой фильтр и текстуру шума поверх готовой картинки. **SilverLab** обходит встроенную ISP-обработку смартфона, читает линейные 10–16-битные Bayer-данные `RAW_SENSOR` напрямую с матрицы и проявляет их на GPU (**Vulkan 1.1 Compute / OpenGL ES 3.0** на Android, **Apple Metal** на iOS) по физической модели галогенидосеребряной фотоплёнки.

**Как работает алгоритм:**
1. **Захват линейного RAW:** фиксирует баланс белого под плёнку (`5500 K` дневные / `3200 K` вольфрамовые), считает экспозицию от родного ISO плёнки с фиксированным RAW-запасом и ограничением `1/15 s` для съёмки с рук, затем снимает одиночный `RAW_SENSOR` кадр — либо выравнивает и объединяет до 6 быстрых Bayer-кадров (`Серия 6×`, 3-уровневая пирамида + Tukey-отсечение выбросов) — в 16-битный Adobe DNG. Двухосветительные матрицы `ColorMatrix1/2` и `ForwardMatrix1/2` интерполируются по CCT сцены (`StdA 2856 K ↔ D65 6504 K`).
2. **Физика эмульсии и оптики:** нормализованная карта виньетирования `LensShadingMap`, 10-полосная спектральная реконструкция (`410–680 нм`), **физическая 2D Radix-2 FFT галяция** (многомасштабное рассеяние от подложки вокруг ярких источников), табличные характеристические кривые H&D, **3D Boolean Poisson-зерно** галогенида серебра и матрица развязки оранжевой маски C-41 прямо в оптической плотности негатива.
3. **Лабораторное сканирование и печать:** инвертирует виртуальный негатив через выбранный сканер или калиброванный профиль фотобумаги (*Fuji Frontier SP-3000, Noritsu HS-1800, Kodak Endura Premier, Kodak Portra Endura, Kodak 2383, Ilford Multigrade FB*), опциональные `33³` тетраэдральные выходные LUT или 7-EV латентные таблицы, и сохраняет JPEG с EXIF (опционально с плёночным водяным знаком и 35-мм дата-штампом) либо **Ultra HDR (`Gainmap`)** на Android 14+.

Снимайте через минималистичный живой видоискатель с оптическим зумом и выдвижными панелями, собирайте кадры в виртуальные катушки по 36 экспозиций, сравнивайте **RAW и плёнку** шторкой `А│Б` при увеличении до `16×` в фотолаборатории или импортируйте DNG-файлы с любой другой камеры для офлайн-проявки.

> [!NOTE]
> SilverLab — проект с открытым исходным кодом в активной разработке (**v0.40.1 beta**). Готовые сборки для Android (`.apk`) и iOS (`.ipa`) прикреплены к [релизу v0.40.1](https://github.com/Hollow-coast/SilverLab/releases/tag/v0.40.1).

---

## Скриншоты

<div align="center">
<table>
  <tr>
    <td align="center" width="20%">
      <img src="docs/screenshots/01_viewfinder.jpg" width="165" alt="Живой видоискатель" /><br />
      <sub><b>Живой видоискатель</b><br />CineStill 800T, зум-пилюли, пузырь фокусных</sub>
    </td>
    <td align="center" width="20%">
      <img src="docs/screenshots/02_shooting_menu.jpg" width="165" alt="Верхнее меню съёмки" /><br />
      <sub><b>Меню съёмки</b><br />Плашка «задано плёнкой», выдержка, EV</sub>
    </td>
    <td align="center" width="20%">
      <img src="docs/screenshots/03_darkroom_sliders.jpg" width="165" alt="Darkroom — слайдеры" /><br />
      <sub><b>Darkroom · Слайдеры</b><br />Экспозиция, ББ сканера, push/pull, зерно</sub>
    </td>
    <td align="center" width="20%">
      <img src="docs/screenshots/04_darkroom_toggles.jpg" width="165" alt="Darkroom — переключатели" /><br />
      <sub><b>Darkroom · Переключатели</b><br />Ultra HDR, объектив 35 мм, водяной знак, Vulkan</sub>
    </td>
    <td align="center" width="20%">
      <img src="docs/screenshots/05_darkroom_recipes.jpg" width="165" alt="Darkroom — рецепты" /><br />
      <sub><b>Darkroom · Рецепты</b><br />Portra Daylight Lab, Night Neon 800</sub>
    </td>
  </tr>
  <tr>
    <td align="center" width="20%">
      <img src="docs/screenshots/06_grain_microscope.jpg" width="165" alt="3D-микроскоп зерна 4×" /><br />
      <sub><b>3D-микроскоп зерна (4×)</b><br />24 луча/HQ, перемещение пальцем</sub>
    </td>
    <td align="center" width="20%">
      <img src="docs/screenshots/07_hq3d_scanner.jpg" width="165" alt="HQ 3D Vulkan + сканер" /><br />
      <sub><b>HQ 3D · 12.0 млрд кристаллов</b><br />Вкладка «Сканер», Endura Premier</sub>
    </td>
    <td align="center" width="20%">
      <img src="docs/screenshots/08_hq3d_film.jpg" width="165" alt="HQ 3D Vulkan 35.9 млрд кристаллов" /><br />
      <sub><b>HQ 3D · 35.9 млрд кристаллов</b><br />Серия 6× RAW, вкладка «Плёнка»</sub>
    </td>
    <td align="center" width="20%">
      <img src="docs/screenshots/09_hq3d_recipes.jpg" width="165" alt="HQ 3D Vulkan 23.9 млрд кристаллов" /><br />
      <sub><b>HQ 3D · 23.9 млрд кристаллов</b><br />Рецепт Portra Daylight Lab</sub>
    </td>
    <td align="center" width="20%">
      <img src="docs/screenshots/10_rolls_archive.jpg" width="165" alt="Архив 35-мм катушек" /><br />
      <sub><b>Архив катушек 35 мм</b><br />Катушки по 36 кадров, контакт-листы</sub>
    </td>
  </tr>
</table>
</div>

---

## Примеры снимков

Неотредактированные экспорты прямо со смартфона (OnePlus 13, Camera2 `RAW_SENSOR`, v0.40.1):

<div align="center">
<table>
  <tr>
    <td align="center" width="33%">
      <img src="docs/samples/cinestill_800t_metro_halation.jpg" width="290" alt="CineStill 800T — галяция на эскалаторе метро" /><br />
      <sub><b>CineStill 800T · Noritsu HS-1800</b><br />Лайтбоксы эскалатора метро · тёплая галяция</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/samples/cinestill_800t_led_tube.jpg" width="290" alt="CineStill 800T — красная LED-трубка" /><br />
      <sub><b>CineStill 800T · Noritsu HS-1800</b><br />Красная LED-трубка в тёмной комнате · ореол галяции</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/samples/acros_100_ii_ilford_print.jpg" width="290" alt="Fujifilm Acros 100 II — печать Ilford Multigrade FB" /><br />
      <sub><b>Acros 100 II · Ilford Multigrade FB</b><br />Ч/б тёмнокомнатная печать (профиль PRINT)</sub>
    </td>
  </tr>
  <tr>
    <td align="center" width="33%">
      <img src="docs/samples/superia_400_frontier_lab.jpg" width="290" alt="Fujifilm Superia 400 — лаборатория" /><br />
      <sub><b>Fujifilm Superia 400 · Frontier SP-3000</b><br />Интерьер лаборатории при люминесцентном свете</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/samples/superia_400_frontier_wreath.jpg" width="290" alt="Fujifilm Superia 400 — тёплая стена" /><br />
      <sub><b>Fujifilm Superia 400 · Frontier SP-3000</b><br />Тёплый вольфрамовый свет, венок и дверная ручка</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/samples/gold_200_portra_endura_street.jpg" width="290" alt="Kodak Gold 200 — остановка" /><br />
      <sub><b>Kodak Gold 200 · Portra Endura LUT</b><br />Остановка за стеклом автобуса</sub>
    </td>
  </tr>
  <tr>
    <td align="center" width="33%">
      <img src="docs/samples/portra_400_endura_premier_subway.jpg" width="290" alt="Kodak Portra 400 — лампа в вагоне метро" /><br />
      <sub><b>Kodak Portra 400 · Endura Premier LUT</b><br />Потолок вагона метро · видимое зерно</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/samples/portra_400_endura_premier_dog_portrait.jpg" width="290" alt="Kodak Portra 400 — портрет собаки" /><br />
      <sub><b>Kodak Portra 400 · Endura Premier LUT</b><br />Портрет собаки при тёплом комнатном свете</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/samples/portra_400_endura_premier_dog.jpg" width="290" alt="Kodak Portra 400 — собака, шире" /><br />
      <sub><b>Kodak Portra 400 · Endura Premier LUT</b><br />Та же катушка, более широкий кадр</sub>
    </td>
  </tr>
</table>
</div>

---

## Алгоритм обработки

```mermaid
flowchart TD
    A["1. Захват · RAW_SENSOR (1× / Серия 6×) → 16-bit DNG<br/>Фиксированный AWB под плёнку · экспонометр по ISO плёнки"]
    B["2. Линейный RAW (RGBA16F)<br/>5×5 демозаик · LensShadingMap · CM1/2 + FM1/2 · 1/√N шумодав"]
    C["3. Физика эмульсии (Vulkan FP16 / GLES)<br/>10-полосный спектр · 2D FFT галяция · H&D · 32–64 луча 3D AgX + DIR"]
    D["4. Печать и цвет<br/>Развязка маски C-41 · бумага C1+C2 LUT · 33³ выходной LUT / 7-EV латент"]
    E["5. Экспорт<br/>JPEG + EXIF · Водяной знак · Дата-штамп · Android 14+ Ultra HDR"]

    A --> B --> C --> D --> E
```

---

## Возможности

### Съёмка и экспозиция
- **Чистый Camera2 `RAW_SENSOR`:** отключает `NOISE_REDUCTION_MODE` и `EDGE_MODE`, применяет нормализованную `STATISTICS_LENS_SHADING_CORRECTION_MAP` при демозаике и переводит в линейный sRGB через двухосветительную интерполяцию `ColorMatrix1/2` / `ForwardMatrix1/2` по CCT (`StdA 2856 K ↔ D65 6504 K`).
- **Экспонометр «Приоритет ISO плёнки»:** никакой скрытой пост-компенсации (`autoEv = 0.00` всегда). Выдержка считается физически от родного ISO заряженной плёнки (`100–800`) с запасом `2.2×` по RAW (`+1.14 EV`) и ограничением `1/15 s` для съёмки с рук; ISO сенсора поднимается только в темноте. Ручной режим `Av/M` и слайдер `EV` остаются доступны.
- **Фиксированный баланс белого под плёнку:** камера жёстко фиксируется на `DAYLIGHT` (`5500 K`) для дневных плёнок или `INCANDESCENT` (`3200 K`) для вольфрамовых (`CineStill 800T`, `Vision3 500T`) вместо плавающего авто-AWB.
- **Плоский LiveView:** `TONEMAP_MODE_GAMMA_VALUE 2.2`, шумоподавление и резкость отключены, та же `cos⁴`-виньетка `uVintageLens`, что и в шейдере Darkroom.
- **Burst RAW 2.0 (`Серия 6×`):** выравнивает до 6 Bayer-кадров 3-уровневой пирамидой (`±24 px шаг 8 → ±4 px шаг 4 → ±2 px шаг 2` с сохранением фазы CFA), `3×3` медианная регуляризация движения, параллельный Tukey/Cauchy-мердж с жёстким отсечением призраков `> 3.5σ`, результат архивируется как **16-битный несжатый Adobe DNG 1.4** (`DngWriter`).
- **Импорт DNG и архив 35-мм катушек:** открывает сторонние DNG (включая Lossless JPEG SOF3 tiled/stripped) и складывает снятые негативы в виртуальные катушки по 36 кадров.
- **Видоискатель и управление (раскладка v0.40.1):** чистый видоискатель 3:4 с компактной верхней панелью — селектор `[Плёнка ▾]`, шеврон `[⌄]` быстрого меню съёмки (переключатели плёнка / фокус-пикинг / гистограмма / `Av·M`, плашка `ЗАДАНО ПЛЁНКОЙ: ISO · K · процесс · формат`, живая выдержка `1/60s · EV +0.0`), переключатель `[Серия 6× / 1× RAW]`, `[⚙]` глубокие настройки приложения — оптические зум-пилюли (`0.7× / 1× / 3.3×` по `SENSOR_INFO_PHYSICAL_SIZE`) с пузырём фокусных расстояний, спуск кнопками **громкости**, нижняя кнопка `ДАРКУМ` и `КАТУШКИ` со счётчиком кадров (`03/36`), полная локализация **RU / EN**.
- **Глубокие настройки приложения (`⚙`):** язык, гид, диагностика и самотест, «о приложении и лицензии», а также глобальные переключатели: Vulkan FP16, винтажный объектив 35 мм, Ultra HDR, водяной знак, 35-мм дата-штамп.

### Эмульсия, оптика и экспорт
- **Vulkan 1.1 Compute «Ultra Lab» (Android):** нативный C++/SPIR-V движок (`libsilverlab_vk.so`, динамическая загрузка `libvulkan`, откат на GLES 3.0) с 4 compute-шейдерами в режиме HQ:
  - **Модуль A — 2D Radix-2 FFT галяция** (`fft_radix2.comp`, `halation_psf_mul.comp`, PSF `512×512`): узкое рассеяние эмульсии + среднее отражение от подложки + длинный экспоненциально-лоренцов хвост (сильнее всего в красном), добавляется до H&D-кривой.
  - **Модули B и C — 3D AgX зерно + DIR** (`ultra_grain_dir.comp`): тайловые 32–64 луча Соболя/R2 квази-Монте-Карло для двухслойных кристаллов + истощение проявителя DIR Эберхарда в `workgroupShared`, результат пишется как `RGBA16F`-модуляция плотности с нулевым средним и потребляется фрагментным шейдером эмульсии для 100% паритета Preview/HQ.
  - **Полный HQ-проход эмульсии** (`ultra_emulsion.comp`): самодостаточный тайловый проход на 32–64 лучах, объединяющий FFT-галяцию, DIR, 10-полосный спектр, табличные H&D, push/pull и инверсию сканера/бумаги.
  - **Нативный FP16** (`VK_KHR_shader_float16_int8` / `RGBA16F`) с FP32-аккумуляторами для `log10(E)` и сумм лучей; число лучей адаптируется к `DeviceTier` и термостату (`64 → 32 → 24`).
- **Сенситометрия и цвет:** 10-полосная спектральная реконструкция (`410–680 нм`, `SPECTRAL_MIX 0.50`) + матрица развязки оранжевой маски C-41 (суммы строк `1.000`, затухание до `0.82` у зеркальных бликов); **9 табличных H&D-профилей Fotufilm** (`SLFP`, C1-сплайны Эрмита, 483–963 узла на канал); **3 калиброванные пары бумажных LUT `C1+C2`** (`SLL1`: Kodak Endura Premier, Kodak Portra Endura, Kodak 2383) с виртуальным увеличителем (CMY printer lights + компенсация вуали бумаги); **11 пост-sRGB `33³` тетраэдральных выходных LUT** (`7 MIT` + `4 CC BY-SA`); **12 × 7-EV (`-4..+2 EV`) латентных спектральных таблиц с зерном** (`SLLT0001`).
- **Синтез зерна:** 3D Boolean Poisson модель галогенида серебра (Newson et al., IPOL 2017) в оптической плотности с яркостно-взвешенной цветностью; режим `PHYSICAL` (по умолчанию) или `TABLE` по латентным матрицам; селектор формата кадра (`35 мм`, `18×24`, `6×6`, `6×7`, `4×5`) физически масштабирует ячейки кристаллов; микронная MTF эмульсии (`6.5 µm` G / `13.5 µm` R / `28 µm` DIR-диффузия).
- **Физический Push / Pull:** меняет контраст проявки (`γ`), вуаль (`Dmin`), `Dmax` и слипание кристаллов с показом эффективного EI — без цифрового усиления экспозиции.
- **Управление сканером / бумагой:** слайдер авто-ББ сканера (`0 = оттенок плёнки`, `1 = нейтрально`; по умолчанию `0.38`, в рецептах `0.30–0.45`), контраст сканера/бумаги, галяция подложки, очистка цветного шума матрицы, оптическая экспозиция.
- **Винтажный 35-мм объектив:** опциональные виньетирование `cos⁴(θ)`, мягкость краёв кадра и деликатные латеральные хроматические аберрации.
- **Экспорт:** JPEG с EXIF (`Software`, `ImageDescription`: плёнка | сканер | процесс), опциональный водяной знак и 35-мм кварцевый дата-штамп; **Ultra HDR (Android 14+)** пишет JPEG с ISO 21496-1 `Gainmap` — тени и полутона остаются в `1.0×` SDR, а блики и галяция уходят в HDR-запас OLED-экрана, телеметрия (`vkMs=fft+grain | uhdr=1`) — в `EXIF UserComment`. Файлы сохраняются в `Pictures/SilverLab/` через MediaStore — без разрешений на хранилище.

<details>
<summary><b>Встроенные плёнки, сканеры и LUT-профили</b></summary>

- **10 фотоплёнок:** Kodak Portra 400, Portra 160, Gold 200, Vision3 500T (5219, ECN-2), CineStill 800T (C-41 без ремджета), Ektachrome E100 (слайд E-6), Tri-X 400, Ilford HP5 Plus 400, Fujifilm Superia X-TRA 400, Fujifilm Acros 100 II.
- **8 профилей сканеров и бумаг:** Fuji Frontier SP-3000, Noritsu HS-1800, Kodak Endura Premier (RA-4), Ilford Multigrade FB, ArrisCan / Cineon Log + бумажные профили на LUT: Kodak Endura Premier (LUT), Kodak Portra Endura (LUT), Kodak 2383 Print (LUT).
- **9 табличных H&D-профилей (`SLFP`):** `portra400`, `gold200`, `cinestill800t`, `vision500t`, `ektachromee100`, `superia400`, `trix400`, `hp5plus400`, `acros100` (Portra 160 использует аналитический fallback).
- **11 выходных 3D LUT (`33³`, тетраэдральная интерполяция):** 7 MIT `_sl` (`B18`, `C13`, `D12`, `D17`, `P06`, `P09`, `S11`) + 4 CC BY-SA `_sk` (`C13`, `D12`, `P06`, `P09`).
- **12 × 7-EV латентных профилей (`-4..+2 EV`):** `portrait400`, `portrait160`, `portrait800`, `golden200`, `cinema800t`, `cinema400d`, `ectochrome100`, `ekstar100`, `kodachrome64`, `pro400h`, `ultra400`, `velvet50`.

</details>

---

## Структура проекта

```text
SilverLab/
├── app/                                  # Android-приложение (Kotlin 2.0 + Jetpack Compose)
│   ├── src/main/java/com/silverlab/film/
│   │   ├── MainActivity.kt               # Оркестрация «Съёмка → Darkroom», права, экспорт
│   │   ├── camera/RawCameraController.kt # Camera2 RAW_SENSOR, Серия 6×, экспонометр по ISO плёнки, фиксированный AWB
│   │   ├── raw/                          # ColorScience, DngDecoder/Writer, LosslessJpegDecoder, RawFrame
│   │   ├── engine/                       # Sensitometry, FilmShaders, FilmGpuEngine, VulkanComputeBridge,
│   │   │                                 # FilmStock, ScannerProfile, LabRecipe, LutCube, Lut3DLoader,
│   │   │                                 # SampledCurve, LatentProfileLoader, FilmProfileCodec, DeviceTier
│   │   ├── ui/                           # CameraScreen, DarkroomScreen, GlViewfinderView, RollArchiveScreen,
│   │   │                                 # SplashOverlay, FilmVisualStyle, AppStrings (RU/EN)
│   │   ├── storage/                      # FilmRollManager, GalleryExporter (EXIF, Ultra HDR, водяной знак)
│   │   └── debug/DebugLogExporter.kt
│   ├── src/main/cpp/                     # Vulkan 1.1 compute (vulkan_engine.cpp, vulkan_jni.cpp)
│   │   └── shaders/                      # fft_radix2 · halation_psf_mul · ultra_emulsion · ultra_grain_dir
│   ├── src/main/assets/
│   │   ├── filmprofiles/                 # 9 табличных H&D-профилей (.slfp) + manifest
│   │   ├── paperluts/                    # 3 калиброванные пары бумажных C1+C2 LUT (.sllut) + manifest
│   │   ├── outputluts/                   # 11 пост-sRGB 33³ LUT (.sl3d) + manifest
│   │   ├── latentprofiles/               # 12 × 7-EV спектральных/зерновых таблиц (.bin/.json) + manifest
│   │   └── credits/                      # Лицензии, атрибуция и журнал изменений сторонних данных
│   └── src/test/                         # 12 JVM-классов тестов (108 тестов) + golden CSV Fotufilm
├── ios/                                  # iOS 17+ порт (SwiftUI + Metal)
│   ├── SilverLab.xcodeproj               # Ссылается на ../app/src/main/assets как folder reference
│   └── SilverLab/{Camera,Engine,Models,UI}
├── tools/                                # Python-конвертеры + скрипты golden-сравнения
├── docs/                                 # Скриншоты, примеры снимков, заметки по калибровке сканера
├── README.md / README_RU.md
└── LICENSE                               # MIT (код)
```

> `_devlog/` (локальный инженерный журнал, баг-трекер, QA-медиа) исключён из Git и не входит в репозиторий.

---

## Инструменты и данные

| Скрипт | Назначение |
|---|---|
| `tools/fotufilm_to_silverlab.py` | JSON-профили плёнок Fotufilm → `.slfp` табличные H&D-профили |
| `tools/fotufilm_golden.swift` | Извлечение эталонных кривых из Fotufilm Core (`fotufilm_curves.csv`, `fotufilm_white.csv`) |
| `tools/sflut_probe.py` | Pocket Spektra `.sflut` (SFL2) → калиброванные пары бумажных LUT `C1+C2` (`SLL1`) |
| `tools/opensourceluts_import.py` | OpenSourceLuts `_sl` (MIT) / `_sk` (CC BY-SA) → выходные LUT `SL_LUT3D` |
| `tools/cube_to_silverlab_lut.py` | Adobe `.cube` (33³ / 65³) → `SL_LUT3D` |
| `tools/latent_tables_import.py` | `latent-spectral-tables` → 7-EV латентные спектральные/зерновые таблицы (`SLLT0001`) |
| `tools/golden_compare_v35.py` | Golden-сравнение: точка белого L*, RMS RGB, CIE ΔE на серой шкале + 12 патчах |

Методические заметки по плотности Status M, матрицам плотностных перекрёстных связей и кривым бумаги — в [`docs/scanner_calibration_notes.md`](docs/scanner_calibration_notes.md). Ни один из встроенных профилей не заявляет универсальную калибровку под конкретный лабораторный сканер.

---

## Совместимость с устройствами

SilverLab работает на **Android 10+ (`minSdk 29`, `targetSdk 35`)** и автоматически подстраивает рабочее разрешение, число лучей и глубину серии через `DeviceTier`:

| Класс | Критерии | Превью | Экспорт | Лучи HQ | Серия RAW |
|---|---|---:|---:|---:|---:|
| **`HIGH`** | > 7.2 ГБ ОЗУ, > 4 ядер | `1280 px` | `4096 px` | `64 (VK) / 16 (GL)` | `6×` |
| **`MID`** | 4.6–7.2 ГБ ОЗУ | `1024 px` | `3072 px` | `32 (VK) / 10 (GL)` | `4×` |
| **`LOW`** | ≤ 4.6 ГБ ОЗУ, ≤ 4 ядер или low-RAM | `768 px` | `2048 px` | `24 (VK) / 6 (GL)` | `3×` |

- **Сенсоры 50–200 МП:** выбирает нативный биннинг `12–16 МП` `RAW_SENSOR`, предотвращая переполнение памяти при серийном стекинге.
- **Ограниченные Camera2 HAL и GPU:** `ImageReader` откатывается `8 → 4 → 2` буфера; неподдерживаемая серия — чистый переход на `1× RAW`; GPU без `RGBA16F` — на `RGBA8`.
- **Термотроттлинг:** число лучей Vulkan снижается `64 → 32 → 24` по статусу `PowerManager`.
- **Устройства без `RAW_SENSOR`:** устанавливаются и работают как офлайн-лаборатория через **Импорт DNG**.

> [!TIP]
> Откройте `⚙` → **Диагностика**, чтобы проверить статус Vulkan / GLES GPU, запустить встроенный **Самотест** (проверяет все встроенные ассеты: `9/9` профилей плёнок, `3/3` пары бумажных LUT, `11/11` выходных LUT, `12/12` латентных таблиц) или выгрузить **Экспорт логов** (`Downloads/SilverLab/`) для баг-репортов.

---

## Версия для iOS (Swift + Metal)

Нативный проект для iOS 17+ находится в [`ios/SilverLab.xcodeproj`](ios/SilverLab.xcodeproj) (`0.40.1`, сборка `44`), написан на SwiftUI, AVFoundation и Metal compute:

- `ios/SilverLab/Camera/RawCameraManager.swift` — съёмка 12-битного Bayer RAW и Apple ProRAW через AVFoundation.
- `ios/SilverLab/Engine/MetalFilmEngine.swift` + `FilmEmulsion.metal` — Metal compute-ядра: 10-полосная спектральная экспозиция, развязка маски C-41, галяция, push/pull, 3D Boolean Poisson-зерно, 6-тетраэдральный `33³` выходной LUT и 7-EV латентные таблицы.
- `ios/SilverLab/Engine/AssetLoaders.swift` — читает ту же папку `assets/` (`../app/src/main/assets`), что и Android; дублирования ассетов нет.
- `ios/SilverLab/UI/` — `CameraView`, `DarkroomView` (лупа зерна `4×`, вкладки рецепты / плёнка / сканер / LUT / слайдеры), `SplashView`.

**Область охвата:** iOS-порт — облегчённый компаньон: одиночный RAW-захват, без серии, без Vulkan FFT-галяции, без калиброванных бумажных LUT `C1+C2` и без экспорта Ultra HDR; использует те же выходные 3D LUT, латентные таблицы, плёнки и стиль интерфейса.

- **Сборка в Xcode:** откройте `ios/SilverLab.xcodeproj`, выберите свой Apple ID в *Signing & Capabilities* и запустите на iPhone.
- **Sideloading:** неподписанный `SilverLab-v0.40.1-ios.ipa` (для AltStore / SideStore / Sideloadly) прикреплён к [релизу v0.40.1](https://github.com/Hollow-coast/SilverLab/releases/tag/v0.40.1).

---

## Сборка из исходников

**Требования для Android:** JDK 17, Android SDK (API 35), Android NDK `27.2.12479018`, CMake `3.22.1`, Gradle 8.9 (wrapper), AGP 8.7.3, Kotlin 2.0.21. Задайте `ANDROID_HOME` или создайте `local.properties` с `sdk.dir=...`.

```bash
git clone https://github.com/Hollow-coast/SilverLab.git
cd SilverLab
./gradlew testDebugUnitTest lintDebug assembleDebug assembleRelease
```

Release-сборки выходят неподписанными (`app-release-unsigned.apk`); выровняйте через `zipalign -f -p 4` и подпишите `apksigner`.

**iOS:** откройте `ios/SilverLab.xcodeproj` в Xcode 16+, укажите команду подписи и запустите — либо соберите неподписанный `.ipa` для сайдлоада.

**JVM-тесты — 12 классов, 108 тестов:**

| Класс тестов | Тестов | Что проверяет |
|---|---:|---|
| `SampledProfileTest` | 21 | Ассеты `.slfp` / `.sllut` / `.sl3d`, C1-сплайны Эрмита, атрибуция и версии |
| `SensitometryTest` | 19 | H&D-кривая, константы push/pull, тень E-6, плотность → печать, спектральный микс |
| `ColorScienceTest` | 17 | Матрицы камеры, двухосветительная интерполяция, адаптация Брэдфорда, CCT |
| `DngDecoderTest` | 14 | Разбор DNG, упакованные биты, Predictor=2, ForwardMatrix1, round-trip |
| `OpenSourcesLutTest` | 11 | Декодирование LUT1/SL_LUT3D, B-fastest индексация `SLL1`, тетраэдральная интерполяция, проверки burst/DNG |
| `FilmStockTest` | 7 | Метаданные плёнок, балансовая CCT, ББ сканера, форматы кадра, валидность рецептов |
| `LosslessJpegDecoderTest` | 5 | Декодирование Lossless JPEG SOF3 (tiled/stripped) |
| `ExposureMatcherTest` | 3 | Вспомогательные функции медианной яркости линейного RAW |
| `FilmIsoPriorityMeterTest` | 3 | Монотонность экспонометра по ISO плёнки для ISO 100 / 400 / 800 |
| `GalleryExporterTest` | 3 | EXIF-телеметрия, нормализация LensShadingMap, склейка Ultra HDR Gainmap |
| `CfaPatternTest` | 3 | Вспомогательные функции шаблонов Bayer CFA |
| `BurstRawMergerTest` | 2 | Пирамидальное выравнивание и Tukey-мердж серии |

Golden-фикстуры: `app/src/test/resources/golden/fotufilm_curves.csv`, `fotufilm_white.csv`.

---

## Лицензии и источники

Исходный код SilverLab (Kotlin, C++, GLSL, Swift, Metal) распространяется по лицензии **[MIT License](LICENSE)**.
Встроенные сторонние датасеты профилей и LUT строго разделены по лицензиям; полные тексты и журналы изменений находятся в `app/src/main/assets/credits/`.

<details>
<summary><b>Таблица сторонних данных и лицензий</b></summary>

| Путь к файлам | Источник | Лицензия |
|---|---|---|
| `assets/outputluts/olut_*_sl.sl3d` | Jan Lohse ([`spectral_film_lut`](https://github.com/JanLohse/spectral_film_lut) через `Norton0924/OpenSourceLuts`) | **MIT** |
| `assets/filmprofiles/*.slfp` | Fotufilm (`© MUAStudio Inc.`, ревизия `b0fd4cf`) | **CC BY-SA 4.0** |
| `assets/paperluts/*.sllut` | [`spektrafilm`](https://github.com/andreavolpato/spektrafilm) (Andrea Volpato), через Pocket Spektra `.sflut` | **CC BY-SA 4.0** |
| `assets/outputluts/olut_*_sk.sl3d` и `assets/latentprofiles/*` | `spektrafilm` через `OpenSourceLuts` / [`latent-spectral-tables`](https://github.com/relaxer12/latent-spectral-tables) | **CC BY-SA 4.0** |

- Уведомления об атрибуции, полные тексты лицензий и журнал изменений: `app/src/main/assets/credits/` (`FOTUFILM_*`, `SPEKTRAFILM_*`, `SPECTRAL_FILM_LUT_*`, `LATENT_TABLES_*`, `CC-BY-SA-4.0.txt`, `CHANGELOG.md`).
- **Код под GPL** (включая исходники `spektrafilm`), код Fotufilm на Swift/Halide и ICC-профили сканеров не включены — только данные профилей/LUT и оригинальный код SilverLab.
- Готовые снимки, экспортированные SilverLab, под лицензии профилей не подпадают.
- Ни один из встроенных профилей не является универсальной калибровкой под конкретный лабораторный сканер.

</details>
