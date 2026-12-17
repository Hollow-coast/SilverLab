package com.silverlab.film.storage

/**
 * Darkroom export formats (roadmap 1.2).
 *
 * [JPEG] covers both regular 8-bit JPEG and Ultra HDR gain-map JPEG (when the settings toggle is
 * enabled and the device runs Android 14+). [PNG16] and [TIFF16] are clean 16-bit print masters:
 * rendered through the RGBA16F pipeline, without watermark or date stamp, with EXIF + sRGB ICC.
 */
enum class ExportFormat(val ext: String, val isHiBit: Boolean) {
    JPEG("jpg", false),
    PNG16("png", true),
    TIFF16("tif", true);

    val mimeType: String
        get() = if (this == TIFF16) "image/tiff" else "image/png"

    /** Stable key for persisting the user's last chosen format (SharedPreferences / intents). */
    val key: String
        get() = name

    companion object {
        fun fromKey(key: String?): ExportFormat =
            entries.firstOrNull { it.key == key } ?: JPEG
    }
}
