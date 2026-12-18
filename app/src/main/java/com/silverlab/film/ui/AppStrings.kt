package com.silverlab.film.ui

import java.util.Locale

/**
 * Bilingual Russian / English UI string table for SilverLab v3.8.
 * Defaults automatically to Russian when the device locale is "ru", and can be toggled live.
 */
object AppStrings {
    @Volatile
    var isRussian: Boolean = Locale.getDefault().language.equals("ru", ignoreCase = true)

    fun tr(en: String, ru: String): String = if (isRussian) ru else en

    fun customRecipeTitle(name: String) = tr("Custom recipe: $name", "Свой рецепт: $name")

    // Tabs
    val tabRecipes get() = tr("★ RECIPES", "★ РЕЦЕПТЫ")
    val tabFilm get() = tr("FILM", "ПЛЁНКА")
    val tabScanner get() = tr("SCANNER", "СКАНЕР")
    val tabSliders get() = tr("SLIDERS", "НАСТРОЙКИ")

    // Camera HUD
    val burst6 get() = tr("BURST 6×", "СЕРИЯ 6×")
    val singleRaw get() = tr("1× RAW", "1× RAW")
    val filmVf get() = tr("FILM VF", "ПЛЁНКА")
    val rawVf get() = tr("RAW VF", "RAW")
    val peak get() = tr("PEAK", "ФОКУС")
    val hist get() = tr("HIST", "ГИСТ")
    val importDng get() = tr("IMPORT DNG", "ИМПОРТ DNG")
    val rolls35mm get() = tr("35MM ROLLS", "КАТУШКИ")

    // Darkroom pills & headers
    val negative get() = tr("NEGATIVE", "НЕГАТИВ")
    val positive get() = tr("POSITIVE", "ПОЗИТИВ")
    val grainPrefix get() = tr("GRAIN", "ЗЕРНО")
    val hqOn get() = tr("HQ 3D ON", "HQ 3D ВКЛ")
    val hqOff get() = tr("HQ 3D OFF", "HQ 3D ВЫКЛ")
    val latentPreview get() = tr("LATENT PREVIEW...", "ПРОЯВКА ПРЕВЬЮ...")
    val filmGateHeader get() = tr("FILM GATE / GRAIN SIZE", "ФОРМАТ КАДРА / РАЗМЕР ЗЕРНА")
    val outputLutHeader get() = tr("OUTPUT 3D LUT (POST-sRGB • TETRAHEDRAL 33³)", "ВЫХОДНОЙ 3D LUT (POST-sRGB • 33³)")
    val none get() = tr("NONE", "НЕТ")
    val on get() = tr("ON", "ВКЛ")
    val off get() = tr("OFF", "ВЫКЛ")

    // Darkroom sliders
    val slExposure get() = tr("OPTICAL EXPOSURE BIAS", "ОПТИЧЕСКАЯ ЭКСПОЗИЦИЯ")
    val slScannerWb get() = tr("SCANNER AUTO-WB (0=FILM CAST, 1=NEUTRAL)", "АВТО-ББ СКАНЕРА (0=ПЛЁНКА, 1=НЕЙТР.)")
    fun slPush(effIso: Int) = tr(
        "TANK PUSH / PULL (γ & GRAIN → EI $effIso)",
        "ПУШ / ПУЛЛ В БАЧКЕ (γ И ЗЕРНО → EI $effIso)"
    )
    val slGrainScale get() = tr("SILVER HALIDE CRYSTAL SCALE", "РАЗМЕР КРИСТАЛЛОВ СЕРЕБРА")
    fun slGrainMode(ready: Boolean) = if (ready) {
        tr("GRAIN MODE (LATENT TABLE READY)", "РЕЖИМ ЗЕРНА (ТАБЛИЦА ДОСТУПНА)")
    } else {
        tr("GRAIN MODE (PHYSICAL DEFAULT)", "РЕЖИМ ЗЕРНА (ФИЗИЧЕСКОЕ)")
    }
    val slUltraHdr get() = tr("ULTRA HDR EXPORT (OLED GAIN MAP)", "ЭКСПОРТ ULTRA HDR (OLED GAIN MAP)")
    val slVintageLens get() = tr("VINTAGE 35MM LENS (COS⁴ + CA)", "ВИНТАЖНЫЙ 35ММ ОБЪЕКТИВ (COS⁴ + ХА)")
    val slWatermark get() = tr("FILM WATERMARK STRIP (LOGO + EXIF)", "ВОДЯНОЙ ЗНАК (ЛОГО + ПАРАМЕТРЫ)")
    val slDateStamp get() = tr("35MM QUARTZ DATE STAMP ('26 12 16)", "35ММ ДАТА-ШТАМП ('26 12 16)")
    val compare get() = tr("COMPARE", "СРАВНИТЬ")
    val slHalation get() = tr("ANTI-HALATION BASE BOUNCE", "ОРЕОЛ ГАЛЯЦИИ ПОДЛОЖКИ")
    val slPrintContrast get() = tr("SCANNER / PAPER GRADE CONTRAST", "КОНТРАСТ СКАНЕРА / БУМАГИ")
    val slChromaDenoise get() = tr("CMOS SENSOR CHROMA NOISE CLEAN", "ОЧИСТКА ЦВЕТНОГО ШУМА МАТРИЦЫ")

    // Permission screen
    val grantCameraDesc get() = tr(
        "Camera access is needed to capture 16-bit RAW_SENSOR data directly from your device's camera sensor.",
        "Доступ к камере нужен для съёмки сырых 16-битных RAW-данных напрямую с матрицы смартфона."
    )
    val grantCameraBtn get() = tr("GRANT CAMERA ACCESS", "РАЗРЕШИТЬ КАМЕРУ")
    val orImportDng get() = tr("OR OPEN RAW / DENSITY NEGATIVE", "ИЛИ ОТКРЫТЬ RAW / НЕГАТИВ ПЛОТНОСТИ")

    // Export menu (roadmap 1.2)
    val exportMenuTitle get() = tr("Export image", "Экспорт снимка")
    val exportJpeg get() = tr("JPEG (quality 97)", "JPEG (качество 97)")
    val exportJpegUltraHdr get() = tr("JPEG • Ultra HDR", "JPEG • Ultra HDR")
    val exportPng16 get() = tr("PNG 16-bit (lossless)", "PNG 16 бит (без потерь)")
    val exportTiff16 get() = tr("TIFF 16-bit (print master)", "TIFF 16 бит (мастер для печати)")
    val exportHiBitNote get() = tr("print master • no watermark/date", "мастер для печати • без водяного знака и даты")

    fun exportHiBitUnavailable(retryable: Boolean): String =
        if (retryable) tr(
            "16-bit export failed on the GPU. No file was saved. Try again or choose JPEG.",
            "Не удалось сохранить 16 бит: ошибка GPU. Файл не сохранён. Повторите попытку или выберите JPEG."
        ) else tr(
            "16-bit export isn't available on this GPU for this frame. No file was saved. Choose JPEG instead.",
            "GPU не может сохранить этот кадр в 16 бит. Файл не сохранён. Выберите JPEG."
        )

    // Contact sheet export
    val exportSheet get() = tr("SHEET", "ЛИСТ")
    val exportSheetBusy get() = tr("Exporting contact sheet…", "Сохранение контакт-листа…")
    fun exportSheetSaved(filename: String): String =
        tr("Contact sheet saved: Pictures/SilverLab/$filename", "Контакт-лист сохранён: Pictures/SilverLab/$filename")
    fun exportSheetFailed(reason: String): String =
        tr("Contact sheet export failed: $reason", "Ошибка экспорта контакт-листа: $reason")

    // Save banner
    fun savedMsg(samplesB: Float, filename: String): String =
        if (samplesB > 0f) {
            if (isRussian) String.format(Locale.US, "Сохранено (%.1fB сэмплов зерна): %s", samplesB, filename)
            else String.format(Locale.US, "Saved (%.1fB grain samples): Pictures/SilverLab/%s", samplesB, filename)
        } else {
            if (isRussian) "Сохранено: $filename" else "Saved: Pictures/SilverLab/$filename"
        }
}
