package io.github.landwarderer.futon.novel.data.source

import io.github.landwarderer.futon.core.cache.MemoryContentCache
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaState
import org.koitharu.kotatsu.parsers.model.SortOrder
import org.mockito.Mockito.mock

class NovelNukuRepositoryTest {

	private var requestedUrl: String? = null

	private val httpClient = OkHttpClient.Builder()
		.addInterceptor { chain ->
			val url = chain.request().url.toString()
			requestedUrl = url
			val responseBody = when {
				url.contains("?s=") || (url.contains("/page/") && url.contains("?s=")) -> buildSearchHtml()
				url.contains("page=2") -> buildCatalogPage2Html()
				url.contains("/series/the-way-to-protect") -> buildNovelDetailsHtml()
				url.contains("/series/") -> buildCatalogHtml()
				url.contains("chapter-") -> buildReaderChapterHtml()
				else -> "<html><body></body></html>"
			}
			Response.Builder()
				.request(chain.request())
				.protocol(Protocol.HTTP_1_1)
				.code(200)
				.message("OK")
				.body(responseBody.toResponseBody("text/html; charset=utf-8".toMediaType()))
				.build()
		}
		.build()

	private val cache = mock(MemoryContentCache::class.java)
	private val repository = NovelNukuRepository(cache, httpClient)

	@Test
	fun testGetList_catalogUpdated() = runBlocking {
		val novels = repository.getList(0, SortOrder.UPDATED, null)
		assertTrue("Catalog should return items", novels.isNotEmpty())
		assertEquals(2, novels.size)

		val first = novels.first()
		assertEquals("A Child Who Resembles Me [EN]", first.title)
		assertEquals("https://novelnuku.com/series/a-child-who-resembles-me-en/", first.url)
		assertEquals("https://novelnuku.com/wp-content/uploads/2025/02/a-child-who-resembles-me.jpg", first.coverUrl)
		assertTrue("Tags should contain Childcare", first.tags.any { it.title == "Childcare" })
		assertTrue("Tags should contain Drama", first.tags.any { it.title == "Drama" })
		assertTrue("Description should be present", first.description?.contains("Seven years have passed") == true)
	}

	@Test
	fun testGetList_paginationPage2() = runBlocking {
		val novels = repository.getList(30, SortOrder.UPDATED, null)
		assertTrue("Page 2 should return items", novels.isNotEmpty())
		assertTrue("Requested URL must include page=2", requestedUrl?.contains("page=2") == true)
		val first = novels.first()
		assertEquals("Return of the Mount Hua Sect [EN]", first.title)
		assertEquals("https://novelnuku.com/series/return-of-the-mount-hua-sect-en/", first.url)
	}

	@Test
	fun testGetList_search() = runBlocking {
		val filter = MangaListFilter(query = "protect")
		val novels = repository.getList(0, null, filter)
		assertTrue("Search should return items", novels.isNotEmpty())
		assertTrue("Requested URL should contain search query", requestedUrl?.contains("s=protect") == true)
		val first = novels.first()
		assertEquals("The Way To Protect The Female Lead’S Older Brother [EN]", first.title)
		assertEquals("https://novelnuku.com/series/the-way-to-protect-the-female-leads-older-brother-en/", first.url)
	}

	@Test
	fun testGetDetailsImpl() = runBlocking {
		val seed = Manga(
			id = 125123L,
			title = "The Way To Protect The Female Lead’S Older Brother [EN]",
			altTitles = emptySet(),
			url = "https://novelnuku.com/series/the-way-to-protect-the-female-leads-older-brother-en/",
			publicUrl = "https://novelnuku.com/series/the-way-to-protect-the-female-leads-older-brother-en/",
			rating = 0f,
			contentRating = null,
			coverUrl = "",
			tags = emptySet(),
			state = null,
			authors = emptySet(),
			largeCoverUrl = null,
			description = null,
			chapters = null,
			source = NovelParserSource.NOVELNUKU,
		)

		val details = repository.getDetailsImpl(seed)

		assertEquals("The Way To Protect The Female Lead’S Older Brother [EN]", details.title)
		assertEquals("https://novelnuku.com/wp-content/uploads/2025/04/the-way-to-protect-the-female-leads-older-brother.jpg", details.coverUrl)
		assertEquals(MangaState.FINISHED, details.state)
		assertTrue("Authors should include 킨", details.authors.any { it.contains("킨") })
		assertTrue("Tags should contain Fantasy", details.tags.any { it.title == "Fantasy" })
		assertTrue("Tags should contain Korean", details.tags.any { it.title == "Korean" })
		assertTrue("AltTitles should contain alt text", details.altTitles.any { it.contains("Roxana") })
		assertTrue("Description should contain synopsis", details.description?.contains("Roxana Agriche") == true)

		// Verify chapters reverse ordering: Ch 1 must be first, Ch 253 last
		val chapters = details.chapters
		assertNotNull("Chapters should not be null", chapters)
		assertEquals(3, chapters!!.size)

		val ch1 = chapters.first()
		assertEquals(1.0f, ch1.number)
		assertTrue("Ch 1 title should contain Ch. 1", ch1.title?.contains("Ch. 1") == true)
		assertEquals("https://novelnuku.com/the-way-to-protect-the-female-leads-older-brother-en-chapter-1/", ch1.url)

		val chLast = chapters.last()
		assertEquals(253.0f, chLast.number)
		assertTrue("Ch last title should contain Ch. 253", chLast.title?.contains("Ch. 253") == true)
		assertEquals("https://novelnuku.com/the-way-to-protect-the-female-leads-older-brother-en-chapter-253/", chLast.url)
	}

	@Test
	fun testGetPagesImpl() = runBlocking {
		val chapter = MangaChapter(
			id = 999L,
			title = "Chapter 253",
			number = 253f,
			volume = 0,
			url = "https://novelnuku.com/the-way-to-protect-the-female-leads-older-brother-en-chapter-253/",
			uploadDate = 0L,
			source = NovelParserSource.NOVELNUKU,
			scanlator = null,
			branch = null,
		)

		val pages = repository.getPagesImpl(chapter)
		assertEquals(1, pages.size)
		val html = pages.first().url
		assertTrue("Should contain paragraph text", html.contains("Special Extra 4"))
		assertTrue("Should not contain ads or navigation", !html.contains("bottomnav") && !html.contains("naveps"))
	}

	private fun buildCatalogHtml(): String = """
		<div class="listupd">
			<article class="maindet" itemscope="itemscope" itemtype="http://schema.org/CreativeWork">
				<div class="inmain">
					<div class="mdthumb">
						<a href="https://novelnuku.com/series/a-child-who-resembles-me-en/" title="A Child Who Resembles Me [EN]" class="tip" rel="56667">
							<img data-lazyloaded="1" src="data:image/gif;base64,R0lGODdhAQABAPAAAMPDwwAAACwAAAAAAQABAAACAkQBADs=" data-src="https://i1.wp.com/novelnuku.com/wp-content/uploads/2025/02/a-child-who-resembles-me.jpg?resize=151,215" class="ts-post-image" />
						</a>
					</div>
					<div class="mdinfo">
						<span class="mdgenre"><a href="https://novelnuku.com/genre/childcare/"># Childcare</a> <a href="https://novelnuku.com/genre/drama/"># Drama</a></span>
						<h2 itemprop="headline"><a href="https://novelnuku.com/series/a-child-who-resembles-me-en/">A Child Who Resembles Me [EN]</a></h2>
						<div class="contexcerpt"><p>Seven years have passed since Jung Ji-heon lost his memory...</p></div>
					</div>
				</div>
			</article>
			<article class="maindet" itemscope="itemscope" itemtype="http://schema.org/CreativeWork">
				<div class="inmain">
					<div class="mdthumb">
						<a href="https://novelnuku.com/series/all-master-player-of-the-academy-en/" title="All-Master Player Of The Academy [EN]" class="tip" rel="124521">
							<img src="https://novelnuku.com/wp-content/uploads/2025/04/all-master.jpg" class="ts-post-image" />
						</a>
					</div>
					<div class="mdinfo">
						<span class="mdgenre"><a href="https://novelnuku.com/genre/academy/"># Academy</a></span>
						<h2 itemprop="headline"><a href="https://novelnuku.com/series/all-master-player-of-the-academy-en/">All-Master Player Of The Academy [EN]</a></h2>
						<div class="contexcerpt"><p>Academy prodigy awakens...</p></div>
					</div>
				</div>
			</article>
		</div>
	""".trimIndent()

	private fun buildCatalogPage2Html(): String = """
		<div class="listupd">
			<article class="maindet">
				<div class="inmain">
					<div class="mdthumb">
						<a href="https://novelnuku.com/series/return-of-the-mount-hua-sect-en/">
							<img data-src="https://novelnuku.com/wp-content/uploads/2025/01/mount-hua.jpg" />
						</a>
					</div>
					<div class="mdinfo">
						<h2><a href="https://novelnuku.com/series/return-of-the-mount-hua-sect-en/">Return of the Mount Hua Sect [EN]</a></h2>
					</div>
				</div>
			</article>
		</div>
	""".trimIndent()

	private fun buildSearchHtml(): String = """
		<div class="listupd">
			<article class="maindet">
				<div class="inmain">
					<div class="mdthumb">
						<a href="https://novelnuku.com/series/the-way-to-protect-the-female-leads-older-brother-en/">
							<img src="https://novelnuku.com/wp-content/uploads/2025/04/the-way-to-protect.jpg" />
						</a>
					</div>
					<div class="mdinfo">
						<h2><a href="https://novelnuku.com/series/the-way-to-protect-the-female-leads-older-brother-en/">The Way To Protect The Female Lead’S Older Brother [EN]</a></h2>
					</div>
				</div>
			</article>
		</div>
	""".trimIndent()

	private fun buildNovelDetailsHtml(): String = """
		<article id="post-125123" class="post-125123 hentry">
			<div class="sertobig">
				<div class="insertobig">
					<div class="sertothumb">
						<img data-src="https://i2.wp.com/novelnuku.com/wp-content/uploads/2025/04/the-way-to-protect-the-female-leads-older-brother.jpg?resize=370,500" class="ts-post-image" />
					</div>
					<div class="sertoinfo">
						<div class="sertostat">
							<span class="Completed">Completed</span>
						</div>
						<h1 class="entry-title" itemprop="name">The Way To Protect The Female Lead’S Older Brother [EN]</h1>
						<span class="alter">How to Protect the Heroine's Older Brother Roxana 여주인공의 오빠를 지키는 방법</span>
						<div class="sertoauth">
							<div class="serl"><span class="sername">Native Language</span><span class="serval">Korean</span></div>
							<div class="serl"><span class="sername">Author</span><span class="serval"><a href="https://novelnuku.com/writer/%ed%82%a8/" rel="tag">킨</a></span></div>
						</div>
						<div class="sersysn">
							<div class="sersys entry-content" itemprop="description">
								<p>Roxana Agriche finds herself trapped within the pages of a 19+ reverse harem novel.</p>
							</div>
						</div>
						<div class="sertogenre">
							<a href="https://novelnuku.com/genre/fantasy/" rel="tag">Fantasy</a>
							<a href="https://novelnuku.com/genre/korean/" rel="tag">Korean</a>
						</div>
					</div>
				</div>
			</div>
			<div class="eplister eplisterfull">
				<ul>
					<li data-ID="125630">
						<a href="https://novelnuku.com/the-way-to-protect-the-female-leads-older-brother-en-chapter-253/">
							<div class="epl-num">Ch. 253</div>
							<div class="epl-title">Special Extra 4. IF Roxana Fedelian x Cassis Agrice</div>
							<div class="epl-date">April 11, 2025</div>
						</a>
					</li>
					<li data-ID="125125">
						<a href="https://novelnuku.com/the-way-to-protect-the-female-leads-older-brother-en-chapter-2/">
							<div class="epl-num">Ch. 2</div>
							<div class="epl-title">Chapter 2</div>
							<div class="epl-date">April 11, 2025</div>
						</a>
					</li>
					<li data-ID="125124">
						<a href="https://novelnuku.com/the-way-to-protect-the-female-leads-older-brother-en-chapter-1/">
							<div class="epl-num">Ch. 1</div>
							<div class="epl-title">Let's start by planting a death flag.</div>
							<div class="epl-date">April 11, 2025</div>
						</a>
					</li>
				</ul>
			</div>
		</article>
	""".trimIndent()

	private fun buildReaderChapterHtml(): String = """
		<div class="entry-header">
			<h1 class="entry-title">Chapter 253</h1>
		</div>
		<div class="centernav">Navigation</div>
		<div class="epcontent entry-content" itemprop="text">
			<div class="naveps">Nav buttons</div>
			<p>Special Extra 4. IF Roxana Fedelian x Cassis Agrice</p>
			<p>‘Damn it, that rotten Lant Agrice!’</p>
			<p>Roxana spat blood-tinged saliva onto the filthy floor.</p>
			<div class="bottomnav"><a rel="prev" href="#">Prev</a></div>
		</div>
	""".trimIndent()
}
