package com.readaloud.readaloud

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.BreakIterator
import java.util.Locale

/** Pure-JVM helpers (no Android APIs) so they can be unit-tested. */
object ArticleLoader {

    data class Article(val title: String, val text: String) {
        fun forSpeech(): String = if (title.isBlank() || text.startsWith(title)) text else "$title.\n\n$text"
    }

    // Real mobile Chrome UA: many sites return 403 to a bare "Mozilla/5.0".
    const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private val URL_RE = Regex("""https?://[^\s<>"']+""", RegexOption.IGNORE_CASE)

    /** First URL anywhere in shared text, e.g. "Great read! https://x.com/a" -> "https://x.com/a". */
    fun findUrl(text: String): String? =
        URL_RE.find(text)?.value?.trimEnd('.', ',', ')', ']', '!', '?', ';', ':', '"', '\'')

    /** True when shared text is basically a link plus a title, so the page should be fetched. */
    fun isLinkShare(text: String): Boolean {
        val url = findUrl(text) ?: return false
        return text.replace(url, "").trim().length < 300
    }

    fun fetch(url: String): Article {
        val doc = Jsoup.connect(url)
            .userAgent(USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "en-IN,en;q=0.9,hi;q=0.8")
            .referrer("https://www.google.com/")
            .followRedirects(true)
            .maxBodySize(0)
            .timeout(20000)
            .get()
        return extract(doc)
    }

    fun extract(html: String, baseUrl: String = ""): Article = extract(Jsoup.parse(html, baseUrl))

    fun extract(doc: Document): Article {
        val title = doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?.takeIf { it.isNotEmpty() } ?: doc.title().trim()
        val ldBody = jsonLdArticleBody(doc) // read before scripts are removed

        doc.select(
            "script, style, noscript, nav, footer, header, aside, form, iframe, svg, button, " +
                "[role=navigation], [role=banner], [role=contentinfo], [aria-hidden=true], " +
                ".ad, .ads, .advert, .advertisement, .share, .social, .related, .comments, #comments, " +
                ".newsletter, .subscribe, .breadcrumb, .tags, .author-bio"
        ).remove()

        val root = bestRoot(doc)
        val domText = root?.let { paragraphs(it) }.orEmpty()
        val body = if (ldBody.length > domText.length) ldBody else domText
        val text = body.ifBlank {
            doc.selectFirst("meta[name=description], meta[property=og:description]")?.attr("content").orEmpty()
        }
        return Article(cleanTitle(title), text.trim())
    }

    private fun bestRoot(doc: Document): Element? {
        val known = doc.select(
            "[itemprop=articleBody], article, main, [role=main], .article-body, .articlebody, .story-body, " +
                ".post-content, .entry-content, .article-content, .story-content, .story_details, " +
                "#article-body, #content-body, .content"
        )
        val bestKnown = known.maxByOrNull { pTextLength(it) }
        if (bestKnown != null && pTextLength(bestKnown) >= 400) return bestKnown
        // Fallback: the element whose direct <p> children hold the most text.
        return doc.select("p").mapNotNull { it.parent() }.distinct()
            .maxByOrNull { el -> el.children().filter { it.tagName() == "p" }.sumOf { it.text().length } }
            ?: doc.body()
    }

    private fun pTextLength(el: Element) = el.select("p").sumOf { it.text().length }

    private val JUNK_LINE = Regex(
        "^(advertisement|also read|read more|read also|subscribe|click here|sign up|follow us|" +
            "share this|download the app|recommended|trending)\\b.*",
        RegexOption.IGNORE_CASE
    )

    private fun paragraphs(root: Element): String {
        val lines = mutableListOf<String>()
        for (el in root.select("h1, h2, h3, p, li, blockquote")) {
            if (el.tagName() != "p" && el.select("p").isNotEmpty()) continue // avoid reading nested text twice
            val t = el.text().trim()
            val isHeading = el.tagName().startsWith("h")
            if (t.isEmpty() || JUNK_LINE.matches(t)) continue
            if (!isHeading && t.length < 25 && el.tagName() != "p") continue // stray menu items
            if (lines.lastOrNull() != t) lines += t
        }
        return lines.joinToString("\n\n")
    }

    private val LD_BODY = Regex(""""articleBody"\s*:\s*"((?:\\.|[^"\\])*)"""")

    private fun jsonLdArticleBody(doc: Document): String =
        doc.select("script[type=application/ld+json]")
            .mapNotNull { LD_BODY.find(it.data())?.groupValues?.get(1) }
            .map { unescapeJson(it) }
            .maxByOrNull { it.length }
            ?.let { Jsoup.parse(it).text() } // some sites put HTML inside articleBody
            .orEmpty()

    private fun unescapeJson(s: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (val n = s[i + 1]) {
                    'n' -> sb.append('\n')
                    't' -> sb.append(' ')
                    'r' -> {}
                    'u' -> if (i + 5 < s.length) {
                        s.substring(i + 2, i + 6).toIntOrNull(16)?.let { sb.append(it.toChar()) }
                        i += 4
                    }
                    else -> sb.append(n)
                }
                i += 2
            } else { sb.append(c); i++ }
        }
        return sb.toString()
    }

    /** "Story title | Site Name" -> "Story title". */
    private fun cleanTitle(t: String) = t.split(" | ", " - ", " – ", " — ").first().trim()

    /** Make text sound less robotic: drop URLs and symbols the TTS reads literally. */
    fun tidyForSpeech(text: String): String = text
        .replace(URL_RE, "")
        .replace(Regex("[*_#|•►▶→]+"), " ")
        .replace(Regex("\\s*[—–]\\s*"), ", ")
        .replace("&", " and ")
        .replace(Regex("[ \\t]+"), " ")
        .replace(Regex("\\n{3,}"), "\n\n")
        .trim()

    /**
     * Split into sentence-aligned chunks no longer than [maxLen].
     * Android TTS rejects input over getMaxSpeechInputLength() (~4000 chars), which is why
     * long articles used to never play. Small chunks also let pause/resume continue mid-article.
     */
    fun chunk(text: String, maxLen: Int = 600): List<String> {
        val out = mutableListOf<String>()
        for (para in text.split(Regex("\\n\\s*\\n"))) {
            val p = para.replace(Regex("\\s+"), " ").trim()
            if (p.isEmpty()) continue
            val it = BreakIterator.getSentenceInstance(Locale("en", "IN"))
            it.setText(p)
            val cur = StringBuilder()
            var start = it.first()
            var end = it.next()
            while (end != BreakIterator.DONE) {
                val sentence = p.substring(start, end)
                if (cur.length + sentence.length > maxLen && cur.isNotEmpty()) {
                    out += cur.toString().trim(); cur.clear()
                }
                if (sentence.length > maxLen) out += hardSplit(sentence, maxLen) else cur.append(sentence)
                start = end
                end = it.next()
            }
            if (cur.isNotBlank()) out += cur.toString().trim()
        }
        return out
    }

    private fun hardSplit(s: String, maxLen: Int): List<String> {
        val out = mutableListOf<String>()
        var rest = s.trim()
        while (rest.length > maxLen) {
            val cut = rest.lastIndexOfAny(charArrayOf(',', ';', ' '), maxLen - 1).takeIf { it > maxLen / 2 } ?: (maxLen - 1)
            out += rest.substring(0, cut + 1).trim()
            rest = rest.substring(cut + 1).trim()
        }
        if (rest.isNotEmpty()) out += rest
        return out
    }
}
