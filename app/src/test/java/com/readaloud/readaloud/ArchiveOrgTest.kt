package com.readaloud.readaloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ArchiveOrgTest {

    @Test fun parsesItemLinks() {
        assertEquals(ArchiveOrg.Item("alicesadventures00carrrich", 0),
            ArchiveOrg.parseItem("https://archive.org/details/alicesadventures00carrrich"))
        // BookReader "n12" is 0-based, so page 13
        assertEquals(ArchiveOrg.Item("in.ernet.dli.2015.123", 13),
            ArchiveOrg.parseItem("https://www.archive.org/details/in.ernet.dli.2015.123/page/n12/mode/2up?q=x"))
        assertEquals("book_1", ArchiveOrg.parseItem("http://archive.org/stream/book_1/book_1_djvu.txt")?.id)
        assertNull(ArchiveOrg.parseItem("https://archive.org/search?query=tagore"))
        assertNull(ArchiveOrg.parseItem("https://example.com/details/x"))
        assertNull(ArchiveOrg.parseItem("https://web.archive.org/web/2020/https://example.com/"))
    }

    @Test fun waybackLinksLoseTheToolbar() {
        assertEquals("https://web.archive.org/web/20200101000000id_/https://example.com/a?b=1",
            ArchiveOrg.waybackRaw("https://web.archive.org/web/20200101000000/https://example.com/a?b=1"))
        assertEquals("https://web.archive.org/web/2019id_/http://x.org/",
            ArchiveOrg.waybackRaw("https://web.archive.org/web/2019im_/http://x.org/"))
        assertNull(ArchiveOrg.waybackRaw("https://archive.org/details/x"))
    }

    @Test fun splitsOcrTextIntoPages() {
        val text = "Title\nPage\nIt was a won-\nderful day.\nThe end.\n"
        val index = "[[0, 11, 0, 5], [11, 37, 5, 9], [37, 37, 9, 9], [37, 46, 9, 12]]"
        assertEquals(listOf("Title Page", "It was a wonderful day.", "", "The end."),
            ArchiveOrg.splitPages(text, index))
    }
}
