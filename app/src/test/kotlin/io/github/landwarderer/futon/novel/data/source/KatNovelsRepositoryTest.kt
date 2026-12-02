package io.github.landwarderer.futon.novel.data.source

import io.github.landwarderer.futon.core.cache.MemoryContentCache
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaState
import org.koitharu.kotatsu.parsers.model.SortOrder
import org.mockito.Mockito.mock

class KatNovelsRepositoryTest {

	private val httpClient = OkHttpClient.Builder()
		.addInterceptor { chain ->
			val request = chain.request()
			val url = request.url.toString()
			val (contentType, responseBody) = when {
				url.contains("admin-ajax.php") -> {
					"application/json; charset=utf-8" to buildSearchJson()
				}
				url.contains("ajax/chapters/?t=2") -> {
					"text/html; charset=utf-8" to buildChaptersPage2Html()
				}
				url.contains("ajax/chapters") -> {
					"text/html; charset=utf-8" to buildChaptersPage1Html()
				}
				url.contains("/novels/dragons-bloodline/chapter-1/") -> {
					"text/html; charset=utf-8" to buildReaderChapterHtml()
				}
				url.contains("/novels/my-beautiful-wife-ntr/chapter-175/") -> {
					"text/html; charset=utf-8" to buildLockedReaderChapterHtml()
				}
				url.contains("/novels/dragons-bloodline/") -> {
					"text/html; charset=utf-8" to buildNovelDetailsHtml()
				}
				url.contains("?s=") -> {
					"text/html; charset=utf-8" to buildSearchHtml()
				}
				url.contains("/all-series/") -> {
					"text/html; charset=utf-8" to buildCatalogHtml()
				}
				else -> "text/html; charset=utf-8" to "<html><body></body></html>"
			}
			Response.Builder()
				.request(request)
				.protocol(Protocol.HTTP_1_1)
				.code(200)
				.message("OK")
				.body(responseBody.toResponseBody(contentType.toMediaType()))
				.build()
		}
		.build()

	private val cache = mock(MemoryContentCache::class.java)
	private val repository = KatNovelsRepository(cache, httpClient)

	@Test
	fun testGetList_catalog() = runBlocking {
		val novels = repository.getList(0, SortOrder.POPULARITY, null)
		assertTrue("Catalog should return items", novels.isNotEmpty())
		assertEquals(2, novels.size)

		val first = novels.first()
		assertEquals("Dragon's Bloodline", first.title)
		assertEquals("https://www.katnovels.com/novels/dragons-bloodline/", first.url)
		assertEquals("https://www.katnovels.com/wp-content/uploads/2025/11/Dragons-bloodline-110x150.webp", first.coverUrl)
		assertTrue("Description excerpt present", first.description?.contains("In the empire of Valtheris") == true)

		// Page 2 of catalog should be empty
		val page2 = repository.getList(20, SortOrder.POPULARITY, null)
		assertTrue("Page 2 of catalog should be empty", page2.isEmpty())
	}

	@Test
	fun testGetList_searchAjax() = runBlocking {
		val filter = MangaListFilter(query = "dragon")
		val novels = repository.getList(0, null, filter)
		assertTrue("Search should return items", novels.isNotEmpty())

		val first = novels.first()
		assertEquals("Dragon's Bloodline", first.title)
		assertEquals("https://www.katnovels.com/novels/dragons-bloodline/", first.url)
	}

	@Test
	fun testGetDetails() = runBlocking {
		val dummyManga = Manga(
			id = 46L,
			title = "Dragon's Bloodline",
			altTitles = emptySet(),
			url = "https://www.katnovels.com/novels/dragons-bloodline/",
			publicUrl = "https://www.katnovels.com/novels/dragons-bloodline/",
			rating = 0f,
			contentRating = null,
			coverUrl = "",
			tags = emptySet(),
			state = null,
			authors = emptySet(),
			largeCoverUrl = null,
			description = null,
			chapters = null,
			source = NovelParserSource.KATNOVELS,
		)

		val details = repository.getDetailsImpl(dummyManga)
		assertEquals("Dragon's Bloodline", details.title)
		assertTrue("Author should be Fyre", details.authors.contains("Fyre"))
		assertEquals(MangaState.ONGOING, details.state)
		assertEquals(5.0f, details.rating)
		assertTrue("Tags should contain Adventure", details.tags.any { it.title == "Adventure" })
		assertTrue("Tags should contain Fantasy", details.tags.any { it.title == "Fantasy" })
		assertNotNull("Description should be extracted", details.description)

		val chapters = details.chapters
		assertNotNull(chapters)
		assertTrue("Chapters must not be empty", chapters!!.isNotEmpty())
		assertEquals(4, chapters.size)

		// Verification of ascending order (Chapter 1 first, Chapter 4 last)
		assertEquals("Chapter 1: The Boy Who Dreamed of Fire", chapters[0].title)
		assertEquals(1.0f, chapters[0].number)
		assertFalse("Chapter 1 is free", chapters[0].scanlator?.contains("Locked") == true)

		assertEquals("Chapter 4: The Mark of Flame", chapters[3].title)
		assertEquals(4.0f, chapters[3].number)
		assertTrue("Chapter 4 is locked", chapters[3].scanlator?.contains("Locked") == true)
	}

	@Test
	fun testGetPages_freeChapter() = runBlocking {
		val chapter = MangaChapter(
			id = 900L,
			title = "Chapter 1",
			number = 1.0f,
			volume = 0,
			url = "https://www.katnovels.com/novels/dragons-bloodline/chapter-1/",
			uploadDate = 0L,
			source = NovelParserSource.KATNOVELS,
			scanlator = null,
			branch = null,
		)

		val pages = repository.getPagesImpl(chapter)
		assertEquals(1, pages.size)

		val html = pages.first().url
		assertTrue("Content must contain chapter body text", html.contains("Kael dreamed of burning again"))
		assertFalse("Non-content header should be removed", html.contains("cr-chapter-header"))
		assertFalse("Navigation bar should be removed", html.contains("novel-reading-nav-head"))
	}

	@Test
	fun testGetPages_lockedChapter() = runBlocking {
		val chapter = MangaChapter(
			id = 1432L,
			title = "Chapter 175",
			number = 175.0f,
			volume = 0,
			url = "https://www.katnovels.com/novels/my-beautiful-wife-ntr/chapter-175/",
			uploadDate = 0L,
			source = NovelParserSource.KATNOVELS,
			scanlator = "Locked (Coins Required)",
			branch = null,
		)

		val pages = repository.getPagesImpl(chapter)
		assertEquals(1, pages.size)

		val html = pages.first().url
		assertTrue("Locked chapter must show notification", html.contains("Locked Chapter"))
	}

	@Test
	fun testFreeChapterWithoutCoinBadgeIsNotLockedAndPostsOmitHardcodedUserAgent() = runBlocking {
		val seenPostUserAgents = mutableListOf<String?>()
		val client = OkHttpClient.Builder()
			.addInterceptor { chain ->
				val req = chain.request()
				if (req.method == "POST") {
					seenPostUserAgents.add(req.header("User-Agent"))
				}
				val body = when {
					req.url.toString().contains("ajax/chapters") -> """
						<ul class="main version-chap">
							<li class="wp-novel-chapter free-chap">
								<a href="https://www.katnovels.com/novels/test/chapter-1/">Chapter 1: No Coin Badge</a>
							</li>
						</ul>
					""".trimIndent()
					else -> buildNovelDetailsHtml()
				}
				Response.Builder()
					.request(req)
					.protocol(Protocol.HTTP_1_1)
					.code(200)
					.message("OK")
					.body(body.toResponseBody("text/html; charset=utf-8".toMediaType()))
					.build()
			}
			.build()

		val repo = KatNovelsRepository(cache, client)
		val seed = Manga(
			id = 1L,
			title = "Test",
			altTitles = emptySet(),
			url = "https://www.katnovels.com/novels/test/",
			publicUrl = "https://www.katnovels.com/novels/test/",
			rating = 0f,
			contentRating = null,
			coverUrl = "",
			tags = emptySet(),
			state = null,
			authors = emptySet(),
			largeCoverUrl = null,
			description = null,
			chapters = null,
			source = NovelParserSource.KATNOVELS,
		)
		val details = repo.getDetailsImpl(seed)
		assertEquals(1, details.chapters?.size)
		assertNull("Free chapter without .coin element must not be locked", details.chapters?.first()?.scanlator)
		assertTrue(seenPostUserAgents.isNotEmpty())
		assertTrue("POST requests must not hardcode User-Agent", seenPostUserAgents.all { it == null })
	}

	@Test
	fun testFailedTocPagePropagatesError() {
		val client = OkHttpClient.Builder()
			.addInterceptor { chain ->
				val url = chain.request().url.toString()
				if (url.contains("ajax/chapters/?t=2")) {
					Response.Builder()
						.request(chain.request())
						.protocol(Protocol.HTTP_1_1)
						.code(500)
						.message("Server Error")
						.body("error".toResponseBody("text/plain".toMediaType()))
						.build()
				} else {
					val body = if (url.contains("ajax/chapters")) buildChaptersPage1Html() else buildNovelDetailsHtml()
					Response.Builder()
						.request(chain.request())
						.protocol(Protocol.HTTP_1_1)
						.code(200)
						.message("OK")
						.body(body.toResponseBody("text/html; charset=utf-8".toMediaType()))
						.build()
				}
			}
			.build()

		val repo = KatNovelsRepository(cache, client)
		val seed = Manga(
			id = 1L,
			title = "Test",
			altTitles = emptySet(),
			url = "https://www.katnovels.com/novels/test/",
			publicUrl = "https://www.katnovels.com/novels/test/",
			rating = 0f,
			contentRating = null,
			coverUrl = "",
			tags = emptySet(),
			state = null,
			authors = emptySet(),
			largeCoverUrl = null,
			description = null,
			chapters = null,
			source = NovelParserSource.KATNOVELS,
		)
		assertThrows(RuntimeException::class.java) {
			runBlocking { repo.getDetailsImpl(seed) }
		}
	}

	private fun buildCatalogHtml(): String = """
		<html>
		<body>
		<div class="search-lists page-content-listing item-small_thumbnail">
			<div class="novel__item">
				<div class="novel__thumb">
					<div class="novel__thumb_item">
						<a href="https://www.katnovels.com/novels/dragons-bloodline/">
							<img src="https://www.katnovels.com/wp-content/uploads/2025/11/Dragons-bloodline-110x150.webp" />
						</a>
					</div>
				</div>
				<div class="novel__content">
					<div class="novel__content_item">
						<div class="post-title font-title">
							<h2>
								<a href="https://www.katnovels.com/novels/dragons-bloodline/">Dragon's Bloodline</a>
							</h2>
							<div class="novel-excerpt">
								<p>In the empire of Valtheris, dragons are extinct...</p>
							</div>
						</div>
					</div>
				</div>
			</div>
			<div class="novel__item">
				<div class="novel__thumb">
					<a href="https://www.katnovels.com/novels/shadows-of-epsilon/">
						<img src="https://www.katnovels.com/wp-content/uploads/2025/11/shadows-110x150.webp" />
					</a>
				</div>
				<div class="novel__content">
					<div class="post-title font-title">
						<h2>
							<a href="https://www.katnovels.com/novels/shadows-of-epsilon/">Shadows of Epsilon</a>
						</h2>
						<div class="novel-excerpt">
							<p>A sci-fi space adventure...</p>
						</div>
					</div>
				</div>
			</div>
		</div>
		</body>
		</html>
	""".trimIndent()

	private fun buildSearchJson(): String = """
		{
			"success": true,
			"data": [
				{
					"title": "Dragon's Bloodline",
					"url": "https://www.katnovels.com/novels/dragons-bloodline/",
					"type": "text"
				}
			]
		}
	""".trimIndent()

	private fun buildSearchHtml(): String = """
		<html>
		<body>
		<div class="search-lists">
			<div class="novel__item">
				<div class="post-title font-title">
					<h2><a href="https://www.katnovels.com/novels/dragons-bloodline/">Dragon's Bloodline</a></h2>
				</div>
			</div>
		</div>
		</body>
		</html>
	""".trimIndent()

	private fun buildNovelDetailsHtml(): String = """
		<html>
		<body>
		<div class="post-46 wp-novel">
			<div class="summary_image">
				<a href="https://www.katnovels.com/novels/dragons-bloodline/">
					<img src="https://www.katnovels.com/wp-content/uploads/2025/11/Dragons-bloodline.webp" />
				</a>
			</div>
			<div class="post-title">
				<h1>Dragon's Bloodline</h1>
			</div>
			<div class="genres-content">
				<a href="https://www.katnovels.com/novel-genre/adventure/">Adventure</a>
				<a href="https://www.katnovels.com/novel-genre/fantasy/">Fantasy</a>
			</div>
			<div class="rating novel-info-row">
				<span id="averagerate">5.0</span>
			</div>
			<div class="post-content_item">
				<div class="summary-heading"><h5>Author(s)</h5></div>
				<div class="summary-content">
					<div class="author-content">
						<a href="https://www.katnovels.com/novel-author/fyre/">Fyre</a>
					</div>
				</div>
			</div>
			<div class="post-content_item">
				<div class="summary-heading"><h5>Status</h5></div>
				<div class="summary-content">OnGoing</div>
			</div>
			<div class="tags-content">
				<a href="https://www.katnovels.com/novel-tag/magic/">Magic</a>
			</div>
			<div class="summary__content">
				<p>In the empire of Valtheris, dragons are extinct—slain centuries ago after they nearly burned the world to ash.</p>
			</div>
		</div>
		</body>
		</html>
	""".trimIndent()

	private fun buildChaptersPage1Html(): String = """
		<ul class="main version-chap no-volumn">
			<li class="wp-novel-chapter premium coin-5 premium-block">
				<span class="coin premium">5</span>
				<a href="https://www.katnovels.com/novels/dragons-bloodline/chapter-4/">Chapter 4: The Mark of Flame</a>
			</li>
			<li class="wp-novel-chapter free-chap">
				<span class="coin free">Free</span>
				<a href="https://www.katnovels.com/novels/dragons-bloodline/chapter-3/">Chapter 3: The Ember Covenant</a>
			</li>
		</ul>
		<div class="pagination">
			<span class="page current page-1">1</span>
			<span class="page page-2"><a href="/?t=2" data-page="2">2</a></span>
		</div>
	""".trimIndent()

	private fun buildChaptersPage2Html(): String = """
		<ul class="main version-chap no-volumn">
			<li class="wp-novel-chapter free-chap">
				<span class="coin free">Free</span>
				<a href="https://www.katnovels.com/novels/dragons-bloodline/chapter-2/">Chapter 2: Embers</a>
			</li>
			<li class="wp-novel-chapter free-chap">
				<span class="coin free">Free</span>
				<a href="https://www.katnovels.com/novels/dragons-bloodline/chapter-1/">Chapter 1: The Boy Who Dreamed of Fire</a>
			</li>
		</ul>
	""".trimIndent()

	private fun buildReaderChapterHtml(): String = """
		<html>
		<body>
		<header class="cr-chapter-header">
			<h1 id="chapter-heading">Chapter 1: The Boy Who Dreamed of Fire</h1>
		</header>
		<div id="novel-reading-nav-head">Navigation links</div>
		<article class="cr-content-area" id="cr-reading-content">
			<div class="text-left">
				<p>Kael dreamed of burning again.</p>
				<p>&nbsp;</p>
				<p>He stood on the edge of a cliff overlooking a city he did not recognize.</p>
			</div>
		</article>
		<nav class="cr-bottom-nav">Pills</nav>
		</body>
		</html>
	""".trimIndent()

	private fun buildLockedReaderChapterHtml(): String = """
		<html>
		<body>
		<article class="cr-content-area" id="cr-reading-content">
			<div class="premium coin-5 content-blocked premium-block">This chapter is locked! <a href="#">Buy it?</a></div>
		</article>
		</body>
		</html>
	""".trimIndent()
}
