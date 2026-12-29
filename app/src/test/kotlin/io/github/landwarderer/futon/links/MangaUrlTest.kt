package io.github.landwarderer.futon.links

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MangaUrlTest {
    private val id = "01234567-89ab-cdef-1234-56789abcdef0"

    @Test
    fun normalizeTitleBeforeLookup() {
        val canonical = "https://mangadex.org/title/$id"
        for (url in listOf(canonical, "http://www.mangadex.org/title/${id.uppercase()}/slug/?x=1#fragment")) {
            val title = requireNotNull(MangaUrl.parse(url, "MangaDex"))
            assertEquals(canonical, title.url.toString())
            assertEquals(id, title.key)
            assertNull(title.chapter)
        }
    }

    @Test
    fun chapterPagesAreZeroBased() {
        val url = "https://mangadex.org/chapter/$id"
        val chapter = requireNotNull(MangaUrl.parse("$url/7?lang=fr", "MangaDex"))
        assertEquals(id, chapter.chapter)
        assertEquals(6, chapter.page)
        assertEquals(0, MangaUrl.parse(url, "MangaDex")?.page)
        assertEquals(2, MangaUrl.parse("$url?page=3", "MangaDex")?.page)
    }

    @Test
    fun rejectNonTitlePagesAndMalformedInput() {
        for (path in listOf("author/$id", "title/123", "title/$id/a/b", "chapter/$id/0", "chapter/$id/xyz")) {
            assertNull(MangaUrl.parse("https://mangadex.org/$path", "MangaDex"))
        }
        assertNull(MangaUrl.parse("https://user@mangadex.org/title/$id", "MangaDex"))
        assertNull(MangaUrl.parse("https://mangadex.org:8080/title/$id", "MangaDex"))
    }

    @Test
    fun sharingExtractsDistinctUrls() {
        val url = "https://mangadex.org/title/$id"
        assertEquals(listOf(url), MangaUrl.shared("Read ($url).\n$url!").toList())
    }

    @Test
    fun genericLinksRemoveTrackingWithoutRewritingFunctionalParameters() {
        val base = "https://example.org/series/1"
        val link = MangaUrl.parse("$base?UTM_source=x&id=1&fbclid=y&id=2&tag=a%2Fb&flag&gclid=z#read", "")
        assertEquals("$base?id=1&id=2&tag=a%2Fb&flag", link?.url.toString())
        assertEquals("/series/1?id=1&id=2&tag=a%2Fb&flag", link?.key)
        assertEquals("/series/1", MangaUrl.parse("$base?utm_medium=x&%66bclid=a", "")?.key)
    }

    @Test
    fun webtoonsRejectsNonSeriesPaths() {
        for (path in listOf("en/search", "en/a/b/c/list", "en/a/b/c/d/viewer", "en//b/list")) {
            assertNull(MangaUrl.parse("https://webtoons.com/$path?title_no=1", "Webtoons"))
        }
        assertNull(MangaUrl.parse("https://webtoons.com/en/a/b/list", "Webtoons"))
    }

    @Test
    fun normalizeSeriesLinks() {
        val webtoon = MangaUrl.parse("https://www.webtoons.com/en/drama/a/b/viewer?title_no=21&episode_no=5", "Webtoons")
        assertEquals("https://www.webtoons.com/en/drama/a/list?title_no=21", webtoon?.url.toString())
        assertEquals("a-title", MangaUrl.parse("https://comick.live/comic/a-title/123", "ComicK")?.key)
        assertNull(MangaUrl.parse("https://comick.live/search", "ComicK"))
    }
}
