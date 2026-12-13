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
            .header("Accept-Language", "en-IN,en;q=0.9,hi;q=0.8,bn;q=0.8")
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
            .maxByOrNull { el -> el.select("> p").sumOf { it.text().length } }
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
     * One piece of speech: [lang] is "en", "hi" or "bn"; [paraStart] marks a new paragraph;
     * [page] is the 1-based PDF page, or 0 when the text has no pages.
     */
    data class Chunk(val text: String, val lang: String, val paraStart: Boolean, val page: Int = 0)

    /** Chunks for one PDF page; its first chunk always starts a paragraph. */
    fun chunkPage(pageText: String, page: Int): List<Chunk> =
        chunk(tidyForSpeech(pageText)).mapIndexed { j, c -> c.copy(page = page, paraStart = c.paraStart || j == 0) }

    /**
     * Is extracted PDF text worth reading? Pages from scans come out empty, and Bengali PDFs whose
     * fonts lack a Unicode map come out as symbols or private-use characters, and Bijoy/SutonnyMJ fonts
     * store Bengali as Latin letters and symbols ("Avgvi †mvbvi evsjv"). Those go to OCR instead.
     */
    fun isReadable(t: String): Boolean {
        var nonSpace = 0; var letters = 0; var junk = 0; var bijoy = 0; var indic = 0
        for (c in t) {
            if (c.isWhitespace()) continue
            nonSpace++
            when (c) {
                in 'a'..'z', in 'A'..'Z' -> letters++
                in '\u0900'..'\u097F', in '\u0980'..'\u09FF' -> { letters++; indic++ }
                '\uFFFD', in '\uE000'..'\uF8FF', in '\u0000'..'\u001F' -> junk++
                in BIJOY_MARKS -> bijoy++
            }
        }
        val looksBijoy = indic == 0 && bijoy >= 3 && bijoy >= nonSpace * 0.01
        return nonSpace >= 20 && letters >= nonSpace * 0.6 && junk <= nonSpace * 0.02 && !looksBijoy &&
            (indic == 0 || brokenIndic(t) * 200 <= indic) // more than 0.5% impossible letter sequences: garbled
    }

    // Vowel signs and the hasanta (virama) must follow a consonant. When a PDF's font maps glyphs badly,
    // letters drop out and these marks end up after spaces, vowels or each other: that can't be spoken right.
    private const val BN_CONS = "\\u0995-\\u09B9\\u09CE\\u09DC-\\u09DF\\u09BC"
    private const val HI_CONS = "\\u0915-\\u0939\\u0958-\\u095F\\u093C"
    private val BAD_INDIC = Regex(
        "(?<![$BN_CONS\\u200D])[\\u09BE-\\u09CC\\u09D7]" +                  // Bengali vowel sign without a consonant
            "|(?<![$BN_CONS\\u200D\\u0985\\u098F])\\u09CD" +                 // hasanta without one (অ্যা, এ্যা are fine)
            "|\\u09CD(?![$BN_CONS\\u200C\\u200D])" +               // hasanta not joining a consonant
            "|(?<![$HI_CONS])[\\u093E-\\u094D]"                      // Hindi sign without a consonant
    )

    /** Number of impossible Bengali/Hindi letter sequences in [t]. */
    fun brokenIndic(t: String): Int = BAD_INDIC.findAll(t).count()

    // Symbols that Bijoy/SutonnyMJ-encoded Bengali is full of, but normal English text almost never uses.
    private const val BIJOY_MARKS = "\u2020\u2021\u02C6\u2030\u0160\u2039\u0152\u00A8\u00A9\u00AA\u00AB\u00AF\u00B0\u00B1\u00B2\u00B3\u00B4\u00B5\u00B6\u00B8\u00B9\u00BA\u00BB\u00BC\u00BD\u00BE\u00BF\u00D6\u00D7\u00D8\u00DA\u00DB\u00DC\u00DD\u00DE"

    private const val BN_C = "[\\u0995-\\u09B9\\u09CE\\u09DC-\\u09DF]\\u09BC?"
    private const val HI_C = "[\\u0915-\\u0939\\u0958-\\u095F]\\u093C?"
    // A pre-base vowel sign (ি ে ৈ / ि) not preceded by a consonant can only come from text extracted in
    // visual order (as drawn), so move it after the consonant cluster it belongs to.
    private val BN_VISUAL = Regex("(?<![\\u0995-\\u09B9\\u09CE\\u09DC-\\u09DF\\u09BC\\u09CD])([\\u09BF\\u09C7\\u09C8])((?:$BN_C\\u09CD)*$BN_C)")
    private val HI_VISUAL = Regex("(?<![\\u0915-\\u0939\\u0958-\\u095F\\u093C\\u094D])(\\u093F)((?:$HI_C\\u094D)*$HI_C)")

    /** Repair Bengali/Hindi text that a PDF stored in visual order, e.g. "িক" -> "কি", "েকা" -> "কো". */
    fun fixIndicOrder(t: String): String = t
        .replace(BN_VISUAL, "$2$1")
        .replace(HI_VISUAL, "$2$1")
        .replace("\u09C7\u09BE", "\u09CB") // ে + া = ো
        .replace("\u09C7\u09D7", "\u09CC") // ে + ৗ = ৌ

    /** Script-based language guess: Bengali and Devanagari letters vs Latin letters. */
    fun detectLang(s: String): String {
        var bn = 0; var hi = 0; var latin = 0
        for (c in s) when (c) {
            in '\u0980'..'\u09FF' -> bn++
            in '\u0900'..'\u097F' -> hi++
            in 'a'..'z', in 'A'..'Z' -> latin++
        }
        return when {
            bn + hi == 0 || bn + hi < latin / 2 -> "en"
            bn >= hi -> "bn"
            else -> "hi"
        }
    }

    private val DANDA_SPLIT = Regex("(?<=[\u0964\u0965])\\s*")

    private fun sentences(p: String): List<String> {
        val out = mutableListOf<String>()
        val bi = BreakIterator.getSentenceInstance(Locale("en", "IN"))
        bi.setText(p)
        var start = bi.first()
        var end = bi.next()
        while (end != BreakIterator.DONE) {
            // JDK doesn't treat the Hindi/Bengali danda (।) as a sentence end, so split on it too.
            p.substring(start, end).split(DANDA_SPLIT).filter { it.isNotBlank() }.forEach { out += "$it " }
            start = end
            end = bi.next()
        }
        return out
    }

    /**
     * Split into sentence-aligned chunks no longer than [maxLen], never mixing languages in one chunk,
     * so each chunk can be spoken by the right voice.
     * Android TTS rejects input over getMaxSpeechInputLength() (~4000 chars), which is why
     * long articles used to never play. Small chunks also let pause/resume continue mid-article.
     */
    fun chunk(text: String, maxLen: Int = 600): List<Chunk> {
        val out = mutableListOf<Chunk>()
        for (para in text.split(Regex("\\n\\s*\\n"))) {
            val p = para.replace(Regex("\\s+"), " ").trim()
            if (p.isEmpty()) continue
            var first = true
            val cur = StringBuilder()
            var curLang = ""
            fun flush() {
                if (cur.isNotBlank()) { out += Chunk(cur.toString().trim(), curLang, first); first = false }
                cur.clear()
            }
            for (sentence in sentences(p)) {
                val lang = detectLang(sentence).let { if (it == "en" && sentence.none { c -> c.isLetter() }) curLang.ifEmpty { it } else it }
                if (cur.isNotEmpty() && (lang != curLang || cur.length + sentence.length > maxLen)) flush()
                curLang = lang
                if (sentence.length > maxLen) {
                    hardSplit(sentence, maxLen).forEach { cur.append(it); flush() }
                } else cur.append(sentence)
            }
            flush()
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
