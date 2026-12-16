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
  <a href="#совместимость-с-устройствами">Совместимость</a> •
  <a href="#сборка-из-исходников">Сборка</a> •
  <a href="#лицензии-и-источники">Лицензии</a>
</p>

</div>

---

Штатные камеры смартфонов перед сохранением 8-битного JPEG прогоняют кадр через агрессивный шумодав, перешарп и HDR-компрессию, а обычные «плёночные» приложения лишь накладывают цветовой фильтр и текстуру шума поверх готовой картинки. **SilverLab** обходит встроенную ISP-обработку смартфона, читает линейные 10–16-битные Bayer-данные `RAW_SENSOR` напрямую с матрицы и проявляет их на GPU (**Vulkan 1.1 Compute / OpenGL ES 3.0** на Android, **Apple Metal** на iOS) по физической модели галогенидосеребряной фотоплёнки.

**Как работает алгоритм:**
1. **Захват линейного RAW:** делает одиночный снимок `RAW_SENSOR` — либо снимает серию до 6 быстрых Bayer-кадров с поблочным выравниванием (`64×64`) для естественного подавления ночного шума без цифрового «мыла», архивируя результат в 16-битный Adobe DNG.
2. **Физика эмульсии и оптики:** применяет карту виньетирования `LensShadingMap`, 10-полосную спектральную реконструкцию (`410–680 нм`), физическую **2D Radix-2 FFT галяцию** (рассеяние света от подложки вокруг ярких источников), характеристические кривые H&D из лабораторных замеров и **3D Boolean Poisson-зерно** непосредственно в оптической плотности негатива.
3. **Лабораторное сканирование и печать:** инвертирует виртуальный негатив через выбранный профиль сканера или фотобумаги (*Fuji Frontier SP-3000, Noritsu HS-1800, Kodak Endura RA-4, Ilford Multigrade FB*), опциональные `33³` тетраэдральные 3D LUT и сохраняет результат в JPEG или **Android 14+ Ultra HDR (`Gainmap`)**.

Снимайте через минималистичный живой видоискатель с оптическим зумом и выдвижными панелями, собирайте кадры в виртуальные катушки по 36 экспозиций, сравнивайте **Оригинал RAW и проявку** при увеличении до `16×` в фотолаборатории или импортируйте DNG-файлы с любой другой камеры для офлайн-проявки.

> [!NOTE]
> SilverLab — проект с открытым исходным кодом в активной разработке (**v0.40.1 beta**). Готовые сборки для Android (`.apk`) и iOS (`.ipa`) доступны на странице [Releases](https://github.com/Hollow-coast/SilverLab/releases/tag/v0.40.1).

---

## 📱 Скриншоты

<div align="center">
<table>
  <tr>
    <td align="center" width="25%">
      <img src="docs/screenshots/01_viewfinder.jpg" width="210" alt="Живой видоискатель" /><br />
      <sub><b>Живой GL-видоискатель</b><br />Оптический зум, Burst 6×, RU/EN</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/screenshots/02_darkroom.jpg" width="210" alt="Фотолаборатория Darkroom" /><br />
      <sub><b>GPU-фотолаборатория</b><br />Рецепты, плёнки, сканеры, 3D LUT</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/screenshots/03_grain_microscope.jpg" width="210" alt="Микроскоп зерна 4x" /><br />
      <sub><b>Микроскоп зерна (4×)</b><br />3D Boolean Poisson кристаллы</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/screenshots/04_diagnostics.jpg" width="210" alt="Диагностика и самотест" /><br />
      <sub><b>Диагностика и самотест</b><br />Vulkan/GLES, RAW-линзы, логи</sub>
    </td>
  </tr>
</table>
</div>

---

## 📸 Примеры снимков

Неотредактированные экспорты прямо со смартфона (OnePlus 13, Camera2 `RAW_SENSOR`):

<div align="center">
<table>
  <tr>
    <td align="center" width="50%">
      <img src="docs/samples/cinestill_800t_courier_snow.jpg" width="380" alt="CineStill 800T — Ночной курьер на снегу" /><br />
      <sub><b>CineStill 800T · Noritsu HS-1800</b><br />Серия 6× RAW · Ultra HDR · Ореол от фары на снегу</sub>
    </td>
    <td align="center" width="50%">
      <img src="docs/samples/cinestill_800t_lamp_halation.jpg" width="380" alt="CineStill 800T — Яркая лампа и красная галяция" /><br />
      <sub><b>CineStill 800T · Noritsu HS-1800</b><br />Яркий LED-источник · Физическая красная галяция</sub>
    </td>
  </tr>
</table>
</div>

---

## 🔬 Алгоритм обработки

```mermaid
flowchart TD
    A["1. Захват<br/>RAW_SENSOR (1× / Серия 6×) → 16-bit DNG"]
    B["2. Линейный RAW (RGBA16F)<br/>5×5 демозаик · LensShadingMap · 1/√N шумодав"]
    C["3. Физика эмульсии (Vulkan FP16 / GLES)<br/>10-полосный спектр · 2D FFT PSF галяция · H&D · 64 луча 3D AgX + DIR"]
    D["4. Печать и цвет<br/>Бумага / Сканер (C1+C2) → 33³ тетраэдральный LUT"]
    E["5. Экспорт<br/>JPEG + EXIF · Android 14+ Ultra HDR Gainmap"]

    A --> B --> C --> D --> E
```

---

## 🎞️ Возможности

### Съёмка и работа с RAW
- **Чистый Camera2 `RAW_SENSOR`:** отключает аппаратные `NOISE_REDUCTION_MODE` и `EDGE_MODE`, применяет `STATISTICS_LENS_SHADING_CORRECTION_MAP` при демозаике и использует `SENSOR_FORWARD_MATRIX1` для калиброванного перевода в линейный sRGB.
- **Серийный Burst 6× RAW:** снимает до 6 быстрых Bayer-кадров, выравнивает каждый тайл `64×64` с чётным шагом (сохраняя фазу CFA), объединяет с отсечением выбросов (Huber/Cauchy) и сохраняет чистый негатив как стандартный **16-битный несжатый Adobe DNG 1.4** (`DngWriter`).
- **Импорт DNG и архив 35-мм катушек:** открывает сторонние DNG (включая Lossless JPEG SOF3) и складывает снятые негативы в виртуальные катушки по 36 кадров для повторной проявки в любой момент.
- **Минималистичный интерфейс и управление:** чистый видоискатель 3:4 с всплывающими поверх кадра (без сдвига картинки) верхней панелью инструментов (`⚙️`) и нижней панелью плёнок/рецептов (цветные катушки 35 мм, кинобобины и иконки сканеров), калиброванный по `SENSOR_INFO_PHYSICAL_SIZE` переключатель зума (`0.7× / 1× / 3.3×`) с компактным «пузырём» фокусных расстояний (`15mm / 22mm / 73mm`), спуск по кнопкам громкости, сравнение с **Оригиналом RAW (`ОРИГ`)**, перемещаемый микроскоп зерна `4×–16×` и полная локализация **RU / EN**.

### Эмульсия, оптика и экспорт
- **Vulkan 1.1 Compute «Ultra Lab» (Android):** нативный C++/SPIR-V compute-движок (`libsilverlab_vk.so`) с тремя физическими модулями в режиме HQ: (А) **многомасштабная 2D Radix-2 FFT физическая галяция** (узкое рассеяние эмульсии + длинный экспоненциально-лоренцов хвост отражения от подложки ДО H&D-кривой), (Б) **тайловая трассировка 32–64 квазислучайных лучей (Соболь + Blue-Noise R2)** для двухслойных крупных/мелких 3D-кристаллов AgX с расчётом истощения проявителя **DIR Эберхарда** в `workgroupShared`-памяти, (В) **нативный FP16 (`VK_KHR_shader_float16_int8` / `RGBA16F`) с 32-битным аккумулятором** (`log10(E)` и сумма 64 лучей) без бандинга в тенях и автоматическим откатом на OpenGL ES 3.0.
- **Сенситометрия и цвет:** 10-полосная спектральная реконструкция (`410–680 нм`), 9 табличных H&D-профилей Fotufilm (`SLFP`), 3 пары бумажных LUT `C1+C2` (`SLL1`), 11 пост-sRGB `33³` тетраэдральных 3D LUT (`7 MIT` + `4 CC BY-SA`) и все **12 × 7-EV (`-4..+2 EV`)** латентных спектральных таблиц с зерном (`SLLT0001`).
- **Синтез зерна:** 3D Boolean Poisson модель галогенида серебра (Newson et al., IPOL 2017) в пространстве оптической плотности с яркостно-взвешенной цветностью (без цифрового RGB-конфетти) + опциональные табличные матрицы `9³×7×9`.
- **Физический Push / Pull:** меняет контраст проявки (`γ`), плотность вуали (`Dmin`), `Dmax` и слипание кристаллов без искусственного цифрового усиления яркости.
- **Винтажный 35-мм объектив:** опциональное виньетирование `cos⁴(θ)`, мягкость краёв кадра и деликатные латеральные хроматические аберрации.
- **Экспорт Ultra HDR (Android 14+):** сохраняет JPEG с ISO 21496-1 `Gainmap` — тени и полутона остаются строго в `1.0×` SDR, а яркие источники света и ореол галяции светятся в HDR-диапазоне OLED-экрана.

<details>
<summary><b>Встроенные плёнки, сканеры и LUT-профили</b></summary>

- **10 фотоплёнок:** Kodak Portra 400, Portra 160, Gold 200, Vision3 500T (5219), CineStill 800T, Ektachrome E100 (слайд E-6), Tri-X 400, Ilford HP5 Plus 400, Fujifilm Superia X-TRA 400, Neopan Acros 100 II.
- **8 сканеров и фотобумаг:** Fuji Frontier SP-3000, Noritsu HS-1800, Kodak Endura Premier RA-4, Ilford Multigrade FB, Cineon Flat Log + табличные бумажные LUT (Kodak Endura Premier, Kodak Portra Endura, Kodak 2383).
- **11 пост-sRGB 3D LUT (`33³`, тетраэдральная интерполяция):** 7 MIT (`_sl`, `spectral_film_lut` Jan Lohse) + 4 CC BY-SA 4.0 (`_sk`, `spektrafilm`).
- **12 × 7-EV латентных профилей (`-4..+2 EV`):** `portrait400`, `portrait160`, `portrait800`, `golden200`, `cinema800t`, `cinema400d`, `ectochrome100`, `ekstar100`, `kodachrome64`, `pro400h`, `ultra400`, `velvet50`.

</details>

---

## ⚙️ Совместимость с устройствами

SilverLab работает на **Android 10–17 (`minSdk 29`, `targetSdk 35`)** и автоматически подстраивает рабочее разрешение, число лучей и глубину серии через `DeviceTier`:

| Класс | Критерии | Превью | Экспорт | Лучи HQ | Серия RAW |
|---|---|---:|---:|---:|---:|
| **`HIGH`** | ≥ 8 ГБ ОЗУ, ≥ 8 ядер | `1280 px` | `4096 px` | `64 (VK) / 16 (GL)` | `6×` |
| **`MID`** | 5–7 ГБ ОЗУ | `1024 px` | `3072 px` | `48 (VK) / 10 (GL)` | `4×` |
| **`LOW`** | ≤ 4.5 ГБ ОЗУ / low-RAM | `768 px` | `2048 px` | `32 (VK) / 6 (GL)` | `3×` |

- **Сенсоры 50–200 МП:** автоматически выбирает нативный биннинг `12–16 МП` `RAW_SENSOR`, предотвращая переполнение памяти при серийном стекинге.
- **Ограниченные Camera2 HAL и GPU:** `ImageReader` откатывается `8 → 4 → 2` буфера; при отсутствии поддержки серий — чистый переход на `1× RAW`; GPU без `RGBA16F` переходят на `RGBA8`.
- **Устройства без `RAW_SENSOR`:** приложение устанавливается и работает как офлайн-лаборатория через **Импорт DNG**.

> [!TIP]
> Откройте панель **`⚙️`** в видоискателе и нажмите **ДИАГНОСТИКА**, чтобы проверить статус Vulkan / GLES GPU, запустить встроенный **Самотест** всех профилей и LUT или выгрузить **Экспорт логов** (`Downloads/SilverLab/`) для баг-репортов.

---

## 🍎 Версия для iOS (Swift + Metal)

Нативный проект для iOS находится в [`ios/SilverLab.xcodeproj`](ios/SilverLab.xcodeproj) (iOS 17+, SwiftUI, AVFoundation 12-bit Bayer RAW и Apple ProRAW, compute-шейдеры Apple Metal в `FilmEmulsion.metal`) и использует те же профили и LUT из `app/src/main/assets/` без дублирования.

- **Сборка в Xcode:** откройте `ios/SilverLab.xcodeproj`, выберите свой Apple ID в *Signing & Capabilities* и запустите на iPhone.
- **Sideloading:** неподписанный `SilverLab-v0.40.1-ios.ipa` (для AltStore / SideStore / Sideloadly) прикреплён на странице [Releases](https://github.com/Hollow-coast/SilverLab/releases/tag/v0.40.1).

---

## 🧪 Сборка из исходников

**Требования:** JDK 17, Android SDK (API 35), Android NDK `27.2.12479018`, CMake `3.22.1`, Gradle 8.9.

```bash
git clone https://github.com/Hollow-coast/SilverLab.git
cd SilverLab
./gradlew testDebugUnitTest lintDebug assembleDebug assembleRelease
```

Набор JVM-тестов (**108 юнит- и регрессионных тестов**) проверяет Bayer-демозаик, декодирование Lossless JPEG SOF3, цикл `DngWriter → DngDecoder`, поблочный Burst RAW стекинг, C1-сплайны Fotufilm, 6-тетраэдральную интерполяцию 3D LUT, 7-EV таблицы и целостность лицензионной атрибуции.

---

## 📄 Лицензии и источники

Исходный код SilverLab (Kotlin, C++, GLSL, Swift, Metal) распространяется по лицензии **[MIT License](LICENSE)**.
Встроенные сторонние датасеты профилей и LUT строго разделены по лицензиям; полные тексты и журналы изменений находятся в `app/src/main/assets/credits/`.

<details>
<summary><b>Таблица сторонних данных и лицензий</b></summary>

| Путь к файлам | Источник | Лицензия |
|---|---|---|
| `assets/outputluts/olut_*_sl.sl3d` | Jan Lohse ([`spectral_film_lut`](https://github.com/JanLohse/spectral_film_lut) через `Norton0924/OpenSourceLuts`) | **MIT** |
| `assets/filmprofiles/*.slfp` | Fotufilm (`© MUAStudio Inc.`) | **CC BY-SA 4.0** |
| `assets/paperluts/*.sllut` | [`spektrafilm`](https://github.com/andreavolpato/spektrafilm) (Andrea Volpato) | **CC BY-SA 4.0** |
| `assets/outputluts/olut_*_sk.sl3d` и `assets/latentprofiles/*.bin` | `spektrafilm` через `OpenSourceLuts` / [`latent-spectral-tables`](https://github.com/relaxer12/latent-spectral-tables) | **CC BY-SA 4.0** |

Код под лицензией GPL, а также исходники Swift / Halide / `spektrafilm` не включены. Встроенные профили не являются универсальной калибровкой под конкретный лабораторный сканер.

</details>
