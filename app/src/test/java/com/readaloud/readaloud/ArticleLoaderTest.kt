package com.readaloud.readaloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArticleLoaderTest {

    private val para = "The monsoon reached Kerala three days early this year, bringing heavy rain to coastal districts. "

    @Test fun findsUrlInsideSharedText() {
        // Typical share from news apps: title, then link. The old code only handled text *starting* with http.
        val shared = "Monsoon arrives early in Kerala\nhttps://example.com/news/monsoon-kerala?id=12."
        assertEquals("https://example.com/news/monsoon-kerala?id=12", ArticleLoader.findUrl(shared))
        assertTrue(ArticleLoader.isLinkShare(shared))
    }

    @Test fun longTextWithALinkIsReadAsText() {
        val shared = para.repeat(5) + " Source: https://example.com/a"
        assertFalse(ArticleLoader.isLinkShare(shared))
        assertNull(ArticleLoader.findUrl("no link here"))
    }

    @Test fun extractsArticleNotMenus() {
        val html = """
            <html><head><title>Monsoon arrives | Daily News</title></head><body>
              <nav><ul><li>Home</li><li>Sports</li><li>Business</li></ul></nav>
              <div class="sidebar"><p>Trending: cricket</p></div>
              <article>
                <h1>Monsoon arrives</h1>
                <p>${para.repeat(3)}</p>
                <p>Advertisement</p>
                <p>${para.repeat(3)}</p>
              </article>
              <footer><p>Copyright 2026 Daily News. All rights reserved.</p></footer>
            </body></html>
        """.trimIndent()
        val a = ArticleLoader.extract(html)
        assertEquals("Monsoon arrives", a.title)
        assertTrue(a.text.contains("monsoon reached Kerala"))
        assertFalse(a.text.contains("Sports"))
        assertFalse(a.text.contains("Copyright"))
        assertFalse(a.text.contains("Advertisement"))
    }

    @Test fun fallsBackToDensestParagraphBlock() {
        val html = "<html><body><div id=menu><a>Login</a></div><div class=x>" +
            "<p>${para.repeat(3)}</p><p>${para.repeat(3)}</p></div><div><p>Short.</p></div></body></html>"
        assertTrue(ArticleLoader.extract(html).text.startsWith("The monsoon"))
    }

    @Test fun usesJsonLdArticleBodyForScriptRenderedPages() {
        val html = """<html><head><title>T</title><script type="application/ld+json">
            {"@type":"NewsArticle","articleBody":"First line.\nSecond \"quoted\" line — with a dash."}
            </script></head><body><div id="root"></div></body></html>"""
        val text = ArticleLoader.extract(html).text
        assertTrue(text, text.contains("Second \"quoted\" line — with a dash."))
    }

    @Test fun chunksStayUnderTtsLimitAndKeepAllText() {
        val long = (para.repeat(80) + "\n\n" + "word ".repeat(900)).trim()
        val chunks = ArticleLoader.chunk(long, 600).map { it.text }
        assertTrue(chunks.size > 10)
        assertTrue(chunks.all { it.length <= 600 })
        val norm = { s: String -> s.replace(Regex("\\s+"), "") }
        assertEquals(norm(long), norm(chunks.joinToString(" ")))
    }

    @Test fun tidyRemovesUrlsAndSymbols() {
        assertEquals("Read this, now and then", ArticleLoader.tidyForSpeech("Read **this** — now & then https://x.y/z"))
    }

    @Test fun detectsScripts() {
        assertEquals("en", ArticleLoader.detectLang("The weather is pleasant today."))
        assertEquals("hi", ArticleLoader.detectLang("आज मौसम बहुत सुहावना है।"))
        assertEquals("bn", ArticleLoader.detectLang("আজ আবহাওয়া খুব মনোরম।"))
        assertEquals("bn", ArticleLoader.detectLang("আমি office যাচ্ছি।"))
    }

    @Test fun mixedTextIsSplitByLanguage() {
        val text = "Good morning. আজ আবহাওয়া খুব মনোরম। আমরা বাইরে যাব। आज मौसम अच्छा है। Have a nice day.\n\nNew paragraph."
        val chunks = ArticleLoader.chunk(text)
        assertEquals(listOf("en", "bn", "hi", "en", "en"), chunks.map { it.lang })
        assertEquals("আজ আবহাওয়া খুব মনোরম। আমরা বাইরে যাব।", chunks[1].text)
        assertEquals(listOf(true, false, false, false, true), chunks.map { it.paraStart })
    }

    @Test fun readableTextPassesAndPdfGarbageFails() {
        assertTrue(ArticleLoader.isReadable("আজ আবহাওয়া খুব মনোরম। আমরা বাইরে যাব।"))
        assertTrue(ArticleLoader.isReadable(para))
        assertFalse(ArticleLoader.isReadable("   \n  12  \n")) // scanned page
        assertFalse(ArticleLoader.isReadable("\uE001\uE002\uE003 \uE004\uE005 ".repeat(10))) // private-use glyphs
        // Bijoy/SutonnyMJ-encoded Bengali comes out as Latin letters and symbols
        assertFalse(ArticleLoader.isReadable("Avgvi †mvbvi evsjv, Avwg †Zvgvq fvjevwm| wPiw`b †Zvgvi AvKvk"))
    }

    @Test fun repairsVisualOrderIndicText() {
        // PDF text in drawing order puts the vowel sign before its consonant
        assertEquals("কি", ArticleLoader.fixIndicOrder("িক"))
        assertEquals("আমি", ArticleLoader.fixIndicOrder("আিম"))
        assertEquals("কো", ArticleLoader.fixIndicOrder("েকা"))
        assertEquals("স্কি", ArticleLoader.fixIndicOrder("িস্ক"))
        assertEquals("हिन्दी", ArticleLoader.fixIndicOrder("िहन्दी"))
        // Correct text is left alone
        assertEquals("আমি বাংলায় গান গাই", ArticleLoader.fixIndicOrder("আমি বাংলায় গান গাই"))
        assertEquals("हिन्दी किताब", ArticleLoader.fixIndicOrder("हिन्दी किताब"))
    }

    @Test fun pageChunksCarryPageNumbers() {
        val chunks = ArticleLoader.chunkPage("First sentence here. Second one.", 7)
        assertTrue(chunks.isNotEmpty())
        assertTrue(chunks.all { it.page == 7 })
        assertTrue(chunks.first().paraStart)
    }

    @Test fun garbledIndicTextIsNotReadable() {
        // Correct Bengali, including অ্যা and র্য, passes
        assertTrue(ArticleLoader.isReadable("খাওয়ার পরে আমরা সবাই মিলে পুরনো ছবির অ্যালবাম দেখলাম। কার্যালয়ে বিজ্ঞান ও স্বাস্থ্য নিয়ে আলোচনা হল।"))
        assertEquals(0, ArticleLoader.brokenIndic("हिन्दी भारत की राजभाषा है। क्षत्रिय, ज्ञान, श्री, कृष्ण, प्रधानमंत्री।"))
        // Letters dropped by a bad PDF font leave vowel signs and hasantas with nothing to attach to
        val broken = "আমােদর গ্রােমর পাশ িদেয় একিট েছাট নদী ্ বেয় েগেছ া"
        assertTrue(ArticleLoader.brokenIndic(broken) >= 5)
        assertFalse(ArticleLoader.isReadable(broken))
    }
}
