package com.silverlab.film.storage

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

internal data class NegativePreview(val meta: NegativeArchive.Metadata, val image: Bitmap)

internal object NegativeFiles {
    /** Only the validated metadata and bounded rendered transmission are retained after opening. */
    fun openIfNegative(context: Context, uri: Uri): NegativePreview? {
        val resolver = context.contentResolver
        val byType = resolver.getType(uri) == NegativeArchive.MIME
        val name = runCatching {
            resolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull()
        val expected = byType || name?.endsWith(".${NegativeArchive.EXT}",ignoreCase=true)==true
        val archive=resolver.openInputStream(uri)?.buffered()?.use { input ->
            val mark=ByteArray(4)
            input.mark(4)
            var n=0
            while (n<4) {
                val k=input.read(mark,n,4-n)
                if (k<=0) break
                n+=k
            }
            input.reset()
            if (!expected && (n!=4 || !NegativeArchive.matchesMagic(mark))) return null
            NegativeArchive.read(input)
        } ?: return null
        val m=archive.meta
        val scale=minOf(1.0,1600.0/maxOf(m.width,m.height))
        val width=(m.width*scale).roundToInt().coerceAtLeast(1)
        val height=(m.height*scale).roundToInt().coerceAtLeast(1)
        val bmp=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888)
        val row=IntArray(width)
        val levels=NegativeArchive.displayGray
        for (y in 0 until height) {
            val sy=((2*y+1).toLong()*m.height/(2*height)).toInt().coerceAtMost(m.height-1)
            for (x in 0 until width) {
                val sx=((2*x+1).toLong()*m.width/(2*width)).toInt().coerceAtMost(m.width-1)
                val v=levels[archive.codeAt(sx,sy)]
                row[x]=0xff000000.toInt() or (v shl 16) or (v shl 8) or v
            }
            bmp.setPixels(row,0,width,0,y,width,1)
        }
        return NegativePreview(m,bmp)
    }

    /** User-requested local document save. Other apps cannot observe an incomplete archive. */
    fun saveToDownloads(context: Context, archive: NegativeArchive): String {
        val file="SilverLab-D76-${SimpleDateFormat("yyyyMMdd-HHmmss-SSS",Locale.US).format(Date())}.${NegativeArchive.EXT}"
        val resolver=context.contentResolver
        val values=ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME,file)
            put(MediaStore.MediaColumns.MIME_TYPE,NegativeArchive.MIME)
            put(MediaStore.MediaColumns.RELATIVE_PATH,"${Environment.DIRECTORY_DOWNLOADS}/SilverLab")
            put(MediaStore.MediaColumns.IS_PENDING,1)
        }
        val uri=resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,values)
            ?: error("Could not create the Downloads document")
        var published=false
        try {
            val stream=resolver.openOutputStream(uri,"w") ?: error("Cannot open the Downloads document")
            stream.buffered().use(archive::write)
            val done=ContentValues().apply {put(MediaStore.MediaColumns.IS_PENDING,0)}
            check(resolver.update(uri,done,null,null)==1) { "Could not publish the Downloads document" }
            published=true
            return file
        } finally {
            if (!published) runCatching {resolver.delete(uri,null,null)}
        }
    }
}
