package com.readaloud.readaloud

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File

/** Tesseract OCR for Bengali, Hindi and English (language data bundled in assets/tessdata). */
class Ocr(private val ctx: Context) : AutoCloseable {
    private var tess: TessBaseAPI? = null
    private var langs = ""     // languages to use for the next image
    private var initLangs = "" // languages the engine is loaded with

    fun read(bitmap: Bitmap): String {
        val api = engine(langs.ifEmpty { ALL })
        api.setImage(bitmap)
        val text = api.getUTF8Text().orEmpty()
        api.clear()
        // After the first page, narrow to the script actually found: much faster.
        if (langs == ALL && ArticleLoader.isReadable(text)) {
            langs = when (ArticleLoader.detectLang(text)) { "bn" -> "ben+eng"; "hi" -> "hin+eng"; else -> "eng" }
        }
        return text
    }

    private fun engine(want: String): TessBaseAPI {
        tess?.let { if (initLangs == want) return it; it.recycle() }
        val dir = File(ctx.filesDir, "ocr")
        val tessdata = File(dir, "tessdata").apply { mkdirs() }
        for (l in listOf("ben", "hin", "eng")) {
            val f = File(tessdata, "$l.traineddata")
            if (!f.exists()) ctx.assets.open("tessdata/$l.traineddata").use { input -> f.outputStream().use { input.copyTo(it) } }
        }
        val api = TessBaseAPI()
        if (!api.init(dir.absolutePath, want)) { api.recycle(); throw IllegalStateException("OCR failed to start") }
        api.setPageSegMode(TessBaseAPI.PageSegMode.PSM_AUTO)
        tess = api
        langs = want
        initLangs = want
        return api
    }

    override fun close() { tess?.recycle(); tess = null }

    private companion object { const val ALL = "ben+hin+eng" }
}

/** Photos (camera, gallery, shared): each image is one page, read with OCR. */
class ImageText(private val ctx: Context, private val uris: List<Uri>) : PagedText {
    private val ocr = Ocr(ctx)
    override val pageCount get() = uris.size
    override fun needsOcr(i: Int) = true

    override fun page(i: Int): String {
        val bmp = decode(uris[i]) ?: return ""
        try { return ocr.read(bmp) } finally { bmp.recycle() }
    }

    /** Upright bitmap, at most [MAX_SIDE] px on its long side (enough for OCR, safe for memory). */
    private fun decode(uri: Uri): Bitmap? {
        val cr = ctx.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) } ?: return null
        val longSide = maxOf(bounds.outWidth, bounds.outHeight)
        if (longSide <= 0) return null
        var sample = 1
        while (longSide / (sample * 2) >= MAX_SIDE) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888 }
        var bmp = cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null

        val m = Matrix()
        val big = maxOf(bmp.width, bmp.height)
        if (big > MAX_SIDE) (MAX_SIDE.toFloat() / big).let { m.postScale(it, it) }
        // Camera photos are often stored sideways with an EXIF "rotate" tag
        val orientation = try {
            cr.openInputStream(uri)?.use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }
        } catch (e: Exception) { null } ?: ExifInterface.ORIENTATION_NORMAL
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
        }
        if (!m.isIdentity) {
            val out = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
            if (out !== bmp) bmp.recycle()
            bmp = out
        }
        return bmp
    }

    override fun close() = ocr.close()

    private companion object { const val MAX_SIDE = 2600 }
}
