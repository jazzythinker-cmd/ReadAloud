package com.readaloud.readaloud

import java.net.URI

/** archive.org helpers that need no Android, so they can be unit-tested. */
object ArchiveOrg {

    /** An archive.org item: [id] is its identifier, [startPage] the 1-based page the link points at (0 = none). */
    data class Item(val id: String, val startPage: Int)

    private val ITEM_PATH = Regex("^/(?:details|stream|download|embed)/([A-Za-z0-9._-]+)(/.*)?$")
    private val LEAF = Regex("/page/n(\\d+)")

    /** The book/item a link points at, e.g. https://archive.org/details/someBook/page/n12/mode/2up. */
    fun parseItem(url: String): Item? {
        val u = try { URI(url.trim()) } catch (e: Exception) { return null }
        val host = u.host?.lowercase() ?: return null
        if (host != "archive.org" && host != "www.archive.org") return null
        val m = ITEM_PATH.find(u.path ?: return null) ?: return null
        // BookReader's "n12" is the 0-based page (leaf) index
        val leaf = LEAF.find(m.groupValues[2])?.groupValues?.get(1)?.toIntOrNull()
        return Item(m.groupValues[1], if (leaf != null) leaf + 1 else 0)
    }

    private val WAYBACK = Regex("^https?://web\\.archive\\.org/web/(\\d+)[a-z_]*/(.+)$", RegexOption.IGNORE_CASE)

    /**
     * Wayback Machine snapshot link -> the same snapshot without the Wayback toolbar and rewritten links
     * ("id_" asks for the page exactly as it was saved). Null for other links.
     */
    fun waybackRaw(url: String): String? =
        WAYBACK.find(url.trim())?.let { "https://web.archive.org/web/${it.groupValues[1]}id_/${it.groupValues[2]}" }

    private val PAGE_RANGE = Regex("\\[\\s*(\\d+)\\s*,\\s*(\\d+)")

    /**
     * Split archive.org's OCR text (`*_hocr_searchtext.txt`) into pages using its page index
     * (`*_hocr_pageindex.json`: one `[start, end, ...]` character range per page).
     */
    fun splitPages(searchText: String, pageIndexJson: String): List<String> =
        PAGE_RANGE.findAll(pageIndexJson).map { m ->
            val start = m.groupValues[1].toInt().coerceIn(0, searchText.length)
            val end = m.groupValues[2].toInt().coerceIn(start, searchText.length)
            joinLines(searchText.substring(start, end))
        }.toList()

    private val HYPHEN_BREAK = Regex("(\\p{L})-\\n(\\p{Ll})")
    private val LINE_BREAK = Regex("[ \\t]*\\n[ \\t]*")
    private val SPACES = Regex("[ \\t]{2,}")

    /** OCR lines -> running text: re-join words split by a hyphen at the line end, lines become spaces. */
    fun joinLines(t: String): String = t
        .replace(HYPHEN_BREAK, "$1$2")
        .replace(LINE_BREAK, " ")
        .replace(SPACES, " ")
        .trim()
}
