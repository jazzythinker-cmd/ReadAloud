package com.readaloud.readaloud

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File

/**
 * Text of a PDF, page by page.
 * 1. Embedded text via PDFBox (fast). Bengali/Hindi letter order is repaired.
 * 2. Pages with no usable text (scans, or fonts that hide the real letters, common in Bengali PDFs)
 *    are rendered and read with Tesseract OCR (Bengali, Hindi, English).
 */
class PdfText(private val ctx: Context, private val file: File) : PagedText {

    companion object {
        /** Copy first: PdfRenderer needs a seekable file, and some share providers only give a stream. */
        fun fromUri(ctx: Context, uri: Uri): PdfText {
            val f = File(ctx.cacheDir, "current.pdf")
            ctx.contentResolver.openInputStream(uri)?.use { input -> f.outputStream().use { input.copyTo(it) } }
                ?: throw IllegalStateException("Cannot open the PDF")
            return PdfText(ctx, f)
        }
    }

    private val embedded: List<String?>
    override val pageCount: Int
    private var renderer: PdfRenderer? = null
    private var tess: TessBaseAPI? = null
    private var tessLangs = ""     // languages to use for the next page
    private var tessInitLangs = "" // languages the engine is loaded with

    init {
        embedded = try {
            com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(ctx.applicationContext)
            com.tom_roush.pdfbox.pdmodel.PDDocument.load(file).use { doc ->
                val stripper = com.tom_roush.pdfbox.text.PDFTextStripper()
                (1..doc.numberOfPages).map { p ->
                    try {
                        stripper.startPage = p
                        stripper.endPage = p
                        ArticleLoader.fixIndicOrder(stripper.getText(doc)).takeIf { ArticleLoader.isReadable(it) }
                    } catch (e: Exception) { null } // a broken font on one page shouldn't sink the whole PDF
                }
            }
        } catch (e: Exception) {
            emptyList() // PDFBox couldn't open it at all: OCR every page below
        }
        pageCount = if (embedded.isNotEmpty()) embedded.size else openRenderer().pageCount
        if (pageCount == 0) throw IllegalStateException("This PDF has no pages")
    }

    /** True when page [i] (0-based) needs OCR, which takes a few seconds. */
    override fun needsOcr(i: Int) = embedded.getOrNull(i) == null

    /** Text of page [i] (0-based); empty if nothing readable was found. */
    override fun page(i: Int): String {
        embedded.getOrNull(i)?.let { return it }
        return try { ocr(i) } catch (e: Exception) { "" }
    }

    private fun openRenderer(): PdfRenderer = renderer ?: PdfRenderer(
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    ).also { renderer = it }

    private fun ocr(i: Int): String {
        val r = openRenderer()
        val bitmap = r.openPage(i).use { page ->
            // ~200 dpi, capped so big pages don't run out of memory
            val scale = minOf(200f / 72f, 2200f / page.width)
            val bmp = Bitmap.createBitmap((page.width * scale).toInt(), (page.height * scale).toInt(), Bitmap.Config.ARGB_8888)
            bmp.eraseColor(Color.WHITE)
            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
            bmp
        }
        try {
            val api = tessFor(tessLangs.ifEmpty { "ben+hin+eng" })
            api.setImage(bitmap)
            val text = api.getUTF8Text().orEmpty()
            api.clear()
            // After the first page, narrow to the script actually found: much faster.
            if (tessLangs == "ben+hin+eng" && ArticleLoader.isReadable(text)) {
                tessLangs = when (ArticleLoader.detectLang(text)) { "bn" -> "ben+eng"; "hi" -> "hin+eng"; else -> "eng" }
            }
            return text
        } finally {
            bitmap.recycle()
        }
    }

    private fun tessFor(langs: String): TessBaseAPI {
        tess?.let { if (tessInitLangs == langs) return it; it.recycle() }
        val dir = File(ctx.filesDir, "ocr")
        val tessdata = File(dir, "tessdata").apply { mkdirs() }
        for (l in listOf("ben", "hin", "eng")) {
            val f = File(tessdata, "$l.traineddata")
            if (!f.exists()) ctx.assets.open("tessdata/$l.traineddata").use { input -> f.outputStream().use { input.copyTo(it) } }
        }
        val api = TessBaseAPI()
        if (!api.init(dir.absolutePath, langs)) { api.recycle(); throw IllegalStateException("OCR failed to start") }
        api.setPageSegMode(TessBaseAPI.PageSegMode.PSM_AUTO)
        tess = api
        tessLangs = langs
        tessInitLangs = langs
        return api
    }

    override fun close() {
        tess?.recycle(); tess = null
        renderer?.close(); renderer = null
    }
}

/** A document read page by page (PDF, archive.org book). Pages are 0-based here. */
interface PagedText : AutoCloseable {
    val pageCount: Int
    /** True when page [i] takes seconds to prepare (OCR). */
    fun needsOcr(i: Int): Boolean = false
    fun page(i: Int): String
    override fun close() {}
}

/** Pages already in memory. */
class TextPages(private val pages: List<String>) : PagedText {
    override val pageCount get() = pages.size
    override fun page(i: Int) = pages[i]
}
