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

class LightNovelWorldRepositoryTest {

	private var requestedUrl: String? = null

	private val httpClient = OkHttpClient.Builder()
		.addInterceptor { chain ->
			val url = chain.request().url.toString()
			requestedUrl = url
			val responseBody = when {
				url.contains("?s=") || url.contains("/page/") && url.contains("/?s=") -> buildSearchHtml()
				url.contains("page=2") -> buildCatalogPage2Html()
				url.contains("/novel/?") || url.contains("/novel?order=") || url.endsWith("/novel") || url.endsWith("/novel/") -> buildCatalogHtml()
				url.contains("/novel/") -> buildNovelDetailsHtml()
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
	private val repository = LightNovelWorldRepository(cache, httpClient)

	@Test
	fun testGetList_catalogPopular() = runBlocking {
		val novels = repository.getList(0, SortOrder.POPULARITY, null)
		assertTrue("Catalog should return items", novels.isNotEmpty())
		assertEquals(2, novels.size)

		val first = novels.first()
		assertEquals("86-EIGHTY-SIX", first.title)
		assertEquals("https://lightnovelworld.net/novel/86-eighty-six/", first.url)
		assertEquals("https://lightnovelworld.net/wp-content/uploads/2026/03/86-EIGHTY-SIX.webp", first.coverUrl)
		assertEquals(9.2f, first.rating)
		assertTrue("Tags should contain Action", first.tags.any { it.title == "Action" })
		assertTrue("Tags should contain Drama", first.tags.any { it.title == "Drama" })
		assertTrue("Description should be present", first.description?.contains("A War Without Casualties") == true)
	}

	@Test
	fun testGetList_paginationPage2() = runBlocking {
		val novels = repository.getList(20, SortOrder.POPULARITY, null)
		assertTrue("Page 2 should return items", novels.isNotEmpty())
		assertTrue("Requested URL must include page=2", requestedUrl?.contains("page=2") == true)
		val first = novels.first()
		assertEquals("The Path of Ascension", first.title)
		assertEquals("https://lightnovelworld.net/novel/the-path-of-ascension/", first.url)
	}

	@Test
	fun testGetList_search() = runBlocking {
		val filter = MangaListFilter(query = "demon prince")
		val novels = repository.getList(0, null, filter)
		assertTrue("Search should return items", novels.isNotEmpty())
		assertTrue("Requested URL should contain search query", requestedUrl?.contains("s=demon+prince") == true || requestedUrl?.contains("s=demon%20prince") == true)
		val first = novels.first()
		assertEquals("Demon Prince Goes to the Academy", first.title)
		assertEquals("https://lightnovelworld.net/novel/demon-prince-goes-to-the-academy/", first.url)
	}

	@Test
	fun testGetDetailsImpl() = runBlocking {
		val seed = Manga(
			id = 12345L,
			title = "A Knight Who Eternally Regresses",
			altTitles = emptySet(),
			url = "https://lightnovelworld.net/novel/a-knight-who-eternally-regresses/",
			publicUrl = "https://lightnovelworld.net/novel/a-knight-who-eternally-regresses/",
			rating = 9.4f,
			contentRating = null,
			coverUrl = "https://lightnovelworld.net/wp-content/uploads/2026/06/placeholder.webp",
			tags = emptySet(),
			state = null,
			authors = emptySet(),
			largeCoverUrl = null,
			description = null,
			chapters = null,
			source = NovelParserSource.LIGHTNOVELWORLD,
		)

		val details = repository.getDetailsImpl(seed)

		assertEquals("A Knight Who Eternally Regresses", details.title)
		assertEquals("https://lightnovelworld.net/wp-content/uploads/2026/06/a-knight-who-eternally-regresses.webp", details.coverUrl)
		assertEquals(MangaState.ONGOING, details.state)
		assertTrue("Authors should include Soul Pung", details.authors.any { it.contains("Soul Pung") })
		assertTrue("Tags should contain Action", details.tags.any { it.title == "Action" })
		assertTrue("Tags should contain Web Novel (KR)", details.tags.any { it.title == "Web Novel (KR)" })
		assertTrue("AltTitles should contain Korean title", details.altTitles.any { it.contains("오늘만 사는 기사") })
		assertTrue("Description should contain synopsis text", details.description?.contains("He does not remember") == true)

		// Verify chapters reverse ordering: Ch 1 must be first, Ch 863 last
		val chapters = details.chapters
		assertNotNull("Chapters should not be null", chapters)
		assertEquals(3, chapters?.size)
		assertEquals(1.0f, chapters?.get(0)?.number)
		assertEquals("Vol. 1 Ch. 1", chapters?.get(0)?.title)
		assertEquals("https://lightnovelworld.net/a-knight-who-eternally-regresses-chapter-1/", chapters?.get(0)?.url)

		assertEquals(862.0f, chapters?.get(1)?.number)
		assertEquals("Vol. 1 Ch. 862", chapters?.get(1)?.title)

		assertEquals(863.0f, chapters?.get(2)?.number)
		assertEquals("Vol. 1 Ch. 863", chapters?.get(2)?.title)
		assertEquals("https://lightnovelworld.net/a-knight-who-eternally-regresses-chapter-863/", chapters?.get(2)?.url)
	}

	@Test
	fun testGetPagesImpl() = runBlocking {
		val chapter = MangaChapter(
			id = 99999L,
			title = "Chapter 861",
			number = 861.0f,
			volume = 0,
			url = "https://lightnovelworld.net/a-knight-who-eternally-regresses-chapter-861/",
			uploadDate = 0L,
			source = NovelParserSource.LIGHTNOVELWORLD,
			scanlator = null,
			branch = null,
		)

		val pages = repository.getPagesImpl(chapter)
		assertEquals(1, pages.size)

		val content = pages.first().url
		assertTrue("Content should contain chapter text", content.contains("The monsters truly never stopped coming"))
		assertTrue("Content should strip navigation", !content.contains("bottomnav") && !content.contains("aria-label=\"prev\""))
		assertTrue("Content should strip ads and scripts", !content.contains("ad-box") && !content.contains("<script"))
	}

	private fun buildCatalogHtml(): String = """
		<!DOCTYPE html>
		<html>
		<head><title>Series Archive - LightNovelworld</title></head>
		<body>
		<div class="listupd">
			<article class="maindet" itemscope="itemscope" itemtype="http://schema.org/CreativeWork">
				<div class="inmain">
					<div class="mdthumb">
						<a href="https://lightnovelworld.net/novel/86-eighty-six/" title="86-EIGHTY-SIX" class="tip" rel="94849">
							<img src="https://lightnovelworld.net/wp-content/uploads/2026/03/86-EIGHTY-SIX.webp" class="ts-post-image wp-post-image" width="408" height="612"/>
						</a>
					</div>
					<div class="mdinfo">
						<span class="mdgenre"><a href="https://lightnovelworld.net/genre/action/"># Action</a> <a href="https://lightnovelworld.net/genre/drama/"># Drama</a></span>
						<h2 itemprop="headline"><a href="https://lightnovelworld.net/novel/86-eighty-six/" title="86-EIGHTY-SIX" class="tip" rel="94849">86-EIGHTY-SIX</a></h2>
						<div class="contexcerpt"><p>Synopsis A War Without Casualties. The Republic of San Magnolia has long been under attack...</p></div>
						<div class="mdinfodet">
							<span class="mdminf"><i class="fas fa-star"></i> 9.2</span>
							<span class="nchapter"><a href="https://lightnovelworld.net/86-eighty-six-chapter-31/">Vol. 1 Ch. 31</a></span>
						</div>
					</div>
				</div>
			</article>
			<article class="maindet" itemscope="itemscope" itemtype="http://schema.org/CreativeWork">
				<div class="inmain">
					<div class="mdthumb">
						<a href="https://lightnovelworld.net/novel/omniscient-readers-viewpoint/" title="Omniscient Reader's Viewpoint" class="tip" rel="5275">
							<img src="https://lightnovelworld.net/wp-content/uploads/2025/08/orv.webp" class="ts-post-image wp-post-image" width="151" height="215"/>
						</a>
					</div>
					<div class="mdinfo">
						<span class="mdgenre"><a href="https://lightnovelworld.net/genre/action/"># Action</a></span>
						<h2 itemprop="headline"><a href="https://lightnovelworld.net/novel/omniscient-readers-viewpoint/" title="Omniscient Reader's Viewpoint" class="tip">Omniscient Reader's Viewpoint</a></h2>
						<div class="contexcerpt"><p>Synopsis Kim Dokja does not consider himself the protagonist...</p></div>
						<div class="mdinfodet">
							<span class="mdminf"><i class="fas fa-star"></i> 9.8</span>
						</div>
					</div>
				</div>
			</article>
		</div>
		<div class="hpage">
			<a href="?page=2" class="r">Next</a>
		</div>
		</body>
		</html>
	""".trimIndent()

	private fun buildCatalogPage2Html(): String = """
		<!DOCTYPE html>
		<html>
		<head><title>Series Archive - Page 2 - LightNovelworld</title></head>
		<body>
		<div class="listupd">
			<article class="maindet">
				<div class="inmain">
					<div class="mdthumb">
						<a href="https://lightnovelworld.net/novel/the-path-of-ascension/" title="The Path of Ascension" class="tip">
							<img src="https://lightnovelworld.net/wp-content/uploads/2026/03/poa.webp" class="ts-post-image" />
						</a>
					</div>
					<div class="mdinfo">
						<h2 itemprop="headline"><a href="https://lightnovelworld.net/novel/the-path-of-ascension/" title="The Path of Ascension">The Path of Ascension</a></h2>
						<div class="contexcerpt"><p>Synopsis The story follows Matt...</p></div>
						<div class="mdinfodet"><span class="mdminf">8.8</span></div>
					</div>
				</div>
			</article>
		</div>
		</body>
		</html>
	""".trimIndent()

	private fun buildSearchHtml(): String = """
		<!DOCTYPE html>
		<html>
		<head><title>Search Results - LightNovelworld</title></head>
		<body>
		<div class="listupd">
			<article class="maindet">
				<div class="inmain">
					<div class="mdthumb">
						<a href="https://lightnovelworld.net/novel/demon-prince-goes-to-the-academy/" title="Demon Prince Goes to the Academy">
							<img src="https://lightnovelworld.net/wp-content/uploads/2025/10/dp.webp" class="ts-post-image" />
						</a>
					</div>
					<div class="mdinfo">
						<h2 itemprop="headline"><a href="https://lightnovelworld.net/novel/demon-prince-goes-to-the-academy/">Demon Prince Goes to the Academy</a></h2>
						<div class="contexcerpt"><p>Synopsis Transmigrated into the body of the Demon Prince...</p></div>
						<div class="mdinfodet"><span class="mdminf">9.0</span></div>
					</div>
				</div>
			</article>
		</div>
		</body>
		</html>
	""".trimIndent()

	private fun buildNovelDetailsHtml(): String = """
		<!DOCTYPE html>
		<html>
		<head>
			<title>Read A Knight Who Eternally Regresses - LightNovelworld</title>
		</head>
		<body>
		<div class="seriestucontent">
			<div class="seriestucontentr">
				<div class="serlestheader">
					<h1 class="entry-title" itemprop="name">A Knight Who Eternally Regresses</h1>
					<div class="alttitle">Eternally Regressing Knight, 오늘만 사는 기사</div>
				</div>
				<div class="sertothumb" itemprop="image">
					<img src="https://lightnovelworld.net/wp-content/uploads/2026/06/a-knight-who-eternally-regresses.webp" class="ts-post-image" />
				</div>
				<div class="sersys entry-content" itemprop="description">
					<p class="ds-markdown-paragraph">He does not remember how many times he has died. The number has faded like an old scar, present but unreadable.</p>
					<p class="ds-markdown-paragraph">What he remembers is the weight of his sword.</p>
				</div>
				<div class="serl"><span class="sername">Author</span><span class="serval"><a href="https://lightnovelworld.net/writer/soul-pung/">Soul Pung</a>, <a href="https://lightnovelworld.net/writer/kr/">소울풍</a></span></div>
				<div class="serl"><span class="sername">Artist</span><span class="serval"><a href="https://lightnovelworld.net/artist/c-seryl/">c.seryl</a></span></div>
				<div class="serl"><span class="sername">Type</span><span class="serval"><a href="https://lightnovelworld.net/type/web-novel-kr/">Web Novel (KR)</a></span></div>
				<div class="sertostat">Ongoing</div>
				<div class="sertogenre"><a href="https://lightnovelworld.net/genre/action/" rel="tag">Action</a> <a href="https://lightnovelworld.net/genre/fantasy/" rel="tag">Fantasy</a></div>
			</div>
			<div class="ts-chl-collapsible-content">
				<div class="eplister eplisterfull">
					<ul>
						<li data-ID="398165">
							<a href="https://lightnovelworld.net/a-knight-who-eternally-regresses-chapter-863/">
								<div class="epl-num">Vol. 1 Ch. 863</div>
								<div class="epl-title">[ ... words ]</div>
								<div class="epl-date">June 9, 2026</div>
							</a>
						</li>
						<li data-ID="398163">
							<a href="https://lightnovelworld.net/a-knight-who-eternally-regresses-chapter-862/">
								<div class="epl-num">Vol. 1 Ch. 862</div>
								<div class="epl-title">[ ... words ]</div>
								<div class="epl-date">June 9, 2026</div>
							</a>
						</li>
						<li data-ID="398161">
							<a href="https://lightnovelworld.net/a-knight-who-eternally-regresses-chapter-1/">
								<div class="epl-num">Vol. 1 Ch. 1</div>
								<div class="epl-title">[ ... words ]</div>
								<div class="epl-date">June 9, 2026</div>
							</a>
						</li>
					</ul>
				</div>
			</div>
		</div>
		</body>
		</html>
	""".trimIndent()

	private fun buildReaderChapterHtml(): String = """
		<!DOCTYPE html>
		<html>
		<head><title>A Knight Who Eternally Regresses Chapter 861</title></head>
		<body>
		<div class="ts-breadcrumb bixbox">Breadcrumb</div>
		<div class="naveps"><div class="nvs"><a aria-label="prev" href="...">Prev</a></div></div>
		<div class="epheader"><h1 class="entry-title">Chapter 861</h1></div>
		<div class="epcontent entry-content" itemprop="text">
			<script>console.log("bad ad script");</script>
			<style>.ad { display: block; }</style>
			<h2>A Knight Who Eternally Regresses Chapter 861</h2>
			<div class="novel-content">
				<p class="chapter-paragraph">The monsters truly never stopped coming.</p>
				<p class="chapter-paragraph">What new vow had Cypress, the Master, engraved upon his heart?</p>
			</div>
		</div>
		<div class="bottomnav">
			<a aria-label="prev" href=".../chapter-860/" rel="prev">Prev</a>
			<a aria-label="next" href=".../chapter-862/" rel="next">Next</a>
		</div>
		</body>
		</html>
	""".trimIndent()
}
