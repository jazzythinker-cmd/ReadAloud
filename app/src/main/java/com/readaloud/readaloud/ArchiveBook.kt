package com.readaloud.readaloud

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.zip.GZIPInputStream

/**
 * Opens an archive.org book (item) for reading:
 * 1. archive.org's own OCR text, split into pages with its page index (small download, instant).
 * 2. Otherwise the item's PDF, read with [PdfText] (which OCRs Bengali/Hindi/English pages if needed).
 */
object ArchiveBook {

    private const val MAX_PDF_BYTES = 200L * 1024 * 1024

    /** [progress] gets the book title and status messages while loading. */
    fun open(ctx: Context, id: String, progress: (title: String?, msg: String?) -> Unit): PagedText {
        val meta = JSONObject(String(get("https://archive.org/metadata/$id").use { it.readBytes() }, Charsets.UTF_8))
        val md = meta.optJSONObject("metadata") ?: throw IOException("archive.org item not found")
        md.optString("title").takeIf { it.isNotBlank() }?.let { progress(it, null) }
        val mediatype = md.optString("mediatype")
        if (mediatype.isNotEmpty() && mediatype != "texts") throw IOException("This archive.org item is $mediatype, not a book or text")

        val files = meta.optJSONArray("files") ?: throw IOException("archive.org item has no files")
        val names = mutableMapOf<String, JSONObject>() // public files only
        var restricted = false
        for (i in 0 until files.length()) {
            val f = files.getJSONObject(i)
            if (f.optBoolean("private") || f.optString("private") == "true") restricted = true
            else names[f.getString("name")] = f
        }
        fun url(name: String) = "https://archive.org/download/" + enc(id) + "/" + name.split('/').joinToString("/") { enc(it) }

        // 1. OCR text + page index
        val search = names.keys.filter { it.endsWith("_hocr_searchtext.txt.gz") }
            .sortedByDescending { it.startsWith(id) }
        for (s in search) {
            val index = s.removeSuffix("_hocr_searchtext.txt.gz") + "_hocr_pageindex.json.gz"
            if (index !in names) continue
            progress(null, "Downloading the book's text…")
            val text = GZIPInputStream(get(url(s))).use { String(it.readBytes(), Charsets.UTF_8) }
            val idx = GZIPInputStream(get(url(index))).use { String(it.readBytes(), Charsets.UTF_8) }
            val pages = ArchiveOrg.splitPages(text, idx)
            // archive.org's own OCR is poor for some Bengali/Hindi scans: then prefer the PDF + our OCR
            if (pages.isNotEmpty() && ArticleLoader.isReadable(pages.joinToString(" ").take(20_000)))
                return TextPages(pages)
        }

        // 2. PDF
        // Borrow-only books also list an "ACS Encrypted PDF" that can't be opened
        val pdf = names.entries.filter { it.key.endsWith(".pdf", true) && !it.value.optString("format").contains("Encrypted") }
            .sortedWith(compareByDescending<Map.Entry<String, JSONObject>> { it.value.optString("format") == "Text PDF" }
                .thenBy { it.value.optString("size").toLongOrNull() ?: Long.MAX_VALUE })
            .firstOrNull()
        if (pdf != null) {
            val size = pdf.value.optString("size").toLongOrNull() ?: 0L
            if (size > MAX_PDF_BYTES) throw IOException("The book's PDF is ${size / 1_048_576} MB, too large to download")
            val mb = if (size > 0) " (${(size + 524_288) / 1_048_576} MB)" else ""
            progress(null, "Downloading the book's PDF$mb…")
            val f = File(ctx.cacheDir, "current.pdf")
            get(url(pdf.key)).use { input -> f.outputStream().use { input.copyTo(it) } }
            return PdfText(ctx, f)
        }

        // 3. Plain text without pages
        names.keys.firstOrNull { it.endsWith("_djvu.txt") }?.let { t ->
            progress(null, "Downloading the book's text…")
            return TextPages(listOf(get(url(t)).use { String(it.readBytes(), Charsets.UTF_8) }))
        }
        throw IOException(
            if (restricted) "This book can only be borrowed on archive.org, so its text can't be downloaded"
            else "No text or PDF found in this archive.org item"
        )
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    /** GET following redirects (archive.org sends downloads to its storage servers). */
    private fun get(url: String): InputStream {
        var u = URL(url)
        repeat(6) {
            val c = u.openConnection() as HttpURLConnection
            c.connectTimeout = 20_000
            c.readTimeout = 60_000
            c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", ArticleLoader.USER_AGENT)
            when (val code = c.responseCode) {
                in 200..299 -> return c.inputStream
                in 300..399 -> { u = URL(u, c.getHeaderField("Location")); c.disconnect() }
                403 -> throw IOException("archive.org refused access (this book may be borrow-only)")
                else -> throw IOException("archive.org returned HTTP $code")
            }
        }
        throw IOException("Too many redirects")
    }
}
