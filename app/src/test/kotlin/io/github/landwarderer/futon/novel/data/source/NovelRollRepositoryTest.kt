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
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaState
import org.koitharu.kotatsu.parsers.model.MangaTag
import org.koitharu.kotatsu.parsers.model.SortOrder
import org.mockito.Mockito.mock

class NovelRollRepositoryTest {

	private val httpClient = OkHttpClient.Builder()
		.addInterceptor { chain ->
			val url = chain.request().url.toString()
			val responseHtml = when {
				url.contains("/book?") && url.contains("q=shadow") -> buildSearchHtml()
				url.contains("/genre/fantasy") -> buildGenreHtml()
				url.contains("/book?") && url.contains("page=2") -> buildCatalogPage2Html()
				url.contains("/book?") -> buildCatalogPage1Html()
				url.contains("/book/peerless-martial-soul/chapter-1-shou-tomb") -> buildReaderChapterHtml()
				url.contains("/book/peerless-martial-soul") && url.contains("page=2") -> buildTocPage2Html()
				url.contains("/book/peerless-martial-soul") && url.contains("toc") -> buildTocPage1Html()
				url.contains("/book/peerless-martial-soul") -> buildNovelDetailsHtml()
				else -> "<html><body></body></html>"
			}
			Response.Builder()
				.request(chain.request())
				.protocol(Protocol.HTTP_1_1)
				.code(200)
				.message("OK")
				.body(responseHtml.toResponseBody("text/html; charset=utf-8".toMediaType()))
				.build()
		}
		.build()

	private val cache = mock(MemoryContentCache::class.java)
	private val repository = NovelRollRepository(cache, httpClient)

	@Test
	fun testGetList_popularityCatalog() = runBlocking {
		val novels = repository.getList(0, SortOrder.POPULARITY, null)
		assertTrue("Popularity catalog should return items", novels.isNotEmpty())
		assertEquals(2, novels.size)

		val first = novels.first()
		assertEquals("Peerless Martial Soul", first.title)
		assertEquals("https://novelroll.com/book/peerless-martial-soul", first.url)
		assertEquals("https://img.novelroll.com/posters/8564/poster.jpg", first.coverUrl)
		assertTrue("Tags should contain Action", first.tags.any { it.title == "Action" })

		val second = novels[1]
		assertEquals("Second World", second.title)
		assertEquals("https://novelroll.com/book/second-world", second.url)
	}

	@Test
	fun testGetList_paginationPage2() = runBlocking {
		val novels = repository.getList(20, SortOrder.POPULARITY, null)
		assertTrue("Page 2 should return items", novels.isNotEmpty())
		val first = novels.first()
		assertEquals("War Sovereign Soaring The Heavens", first.title)
		assertEquals("https://novelroll.com/book/war-sovereign-soaring-the-heavens", first.url)
	}

	@Test
	fun testGetList_search() = runBlocking {
		val filter = MangaListFilter(query = "shadow")
		val novels = repository.getList(0, null, filter)
		assertTrue("Search should return items", novels.isNotEmpty())
		val first = novels.first()
		assertEquals("My Living Shadow System Devours To Make Me Stronger", first.title)
		assertEquals("https://novelroll.com/book/my-living-shadow-system-devours-to-make-me-stronger", first.url)
	}

	@Test
	fun testGetList_genreFilter() = runBlocking {
		val tag = MangaTag("Fantasy", "fantasy", NovelParserSource.NOVELROLL)
		val filter = MangaListFilter(tags = setOf(tag))
		val novels = repository.getList(0, null, filter)
		assertTrue("Genre filter should return items", novels.isNotEmpty())
		val first = novels.first()
		assertEquals("As a father, I just want to quietly watch you live a long life", first.title)
	}

	@Test
	fun testGetDetailsImpl() = runBlocking {
		val stub = Manga(
			id = 12345L,
			title = "Peerless Martial Soul",
			altTitles = emptySet(),
			url = "https://novelroll.com/book/peerless-martial-soul",
			publicUrl = "https://novelroll.com/book/peerless-martial-soul",
			rating = 0f,
			contentRating = null,
			coverUrl = "",
			tags = emptySet(),
			state = null,
			authors = emptySet(),
			largeCoverUrl = "",
			description = null,
			chapters = null,
			source = NovelParserSource.NOVELROLL,
		)

		val details = repository.getDetailsImpl(stub)
		assertEquals("Peerless Martial Soul", details.title)
		assertEquals("https://img.novelroll.com/posters/8564/poster.jpg", details.coverUrl)
		assertEquals(MangaState.ONGOING, details.state)
		assertTrue("Description should be extracted", details.description?.contains("Chen Feng") == true)
		assertTrue("Tags should contain Martial arts", details.tags.any { it.title == "Martial arts" })

		assertNotNull(details.chapters)
		val chapters = details.chapters!!
		assertEquals(4, chapters.size)

		// Chapters should be ordered ascending: Chapter 1 is first, Chapter 4 is last
		val firstChapter = chapters[0]
		assertEquals("Chapter 1: Shou tomb for five years", firstChapter.title)
		assertEquals("https://novelroll.com/book/peerless-martial-soul/chapter-1-shou-tomb-for-five-years", firstChapter.url)
		assertEquals(1.0f, firstChapter.number)

		val lastChapter = chapters.last()
		assertEquals("Chapter 4: Reaching the Sky", lastChapter.title)
		assertEquals(4.0f, lastChapter.number)
	}

	@Test
	fun testGetPagesImpl() = runBlocking {
		val chapter = MangaChapter(
			id = 999L,
			title = "Chapter 1",
			number = 1f,
			volume = 0,
			url = "https://novelroll.com/book/peerless-martial-soul/chapter-1-shou-tomb",
			uploadDate = 0L,
			source = NovelParserSource.NOVELROLL,
			scanlator = null,
			branch = null,
		)

		val pages = repository.getPagesImpl(chapter)
		assertEquals(1, pages.size)
		val pageContent = pages.first().url
		assertTrue("Should contain chapter text paragraph", pageContent.contains("Mortality is the fate of all men"))
		assertFalse("Should remove .not-prose elements", pageContent.contains("Listen to chapter"))
		assertFalse("Should remove audio button", pageContent.contains("btn-outline"))
	}

	@Test
	fun testTocPreservesExistingQueryAndFailsOnPageError() = runBlocking {
		val requestedUrls = mutableListOf<String>()
		val client = OkHttpClient.Builder()
			.addInterceptor { chain ->
				val url = chain.request().url.toString()
				requestedUrls.add(url)
				val body = when {
					url.contains("page=2") -> buildTocPage2Html()
					url.contains("&toc") -> buildTocPage1Html()
					else -> buildNovelDetailsHtml()
				}
				Response.Builder()
					.request(chain.request())
					.protocol(Protocol.HTTP_1_1)
					.code(200)
					.message("OK")
					.body(body.toResponseBody("text/html; charset=utf-8".toMediaType()))
					.build()
			}
			.build()

		val repo = NovelRollRepository(cache, client)
		val seed = Manga(
			id = 123L,
			title = "Peerless Martial Soul",
			altTitles = emptySet(),
			url = "https://novelroll.com/book/peerless-martial-soul?ref=home",
			publicUrl = "https://novelroll.com/book/peerless-martial-soul?ref=home",
			rating = 0f,
			contentRating = null,
			coverUrl = "",
			tags = emptySet(),
			state = null,
			authors = emptySet(),
			largeCoverUrl = "",
			description = null,
			chapters = null,
			source = NovelParserSource.NOVELROLL,
		)
		val details = repo.getDetailsImpl(seed)
		assertEquals(4, details.chapters?.size)
		assertTrue(
			"Page 2 TOC URL must preserve existing query string",
			requestedUrls.any { it == "https://novelroll.com/book/peerless-martial-soul?ref=home&toc&page=2" },
		)

		val failingClient = OkHttpClient.Builder()
			.addInterceptor { chain ->
				val url = chain.request().url.toString()
				if (url.contains("page=2")) {
					Response.Builder()
						.request(chain.request())
						.protocol(Protocol.HTTP_1_1)
						.code(500)
						.message("Server Error")
						.body("error".toResponseBody("text/plain".toMediaType()))
						.build()
				} else {
					val body = if (url.contains("toc")) buildTocPage1Html() else buildNovelDetailsHtml()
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

		val failingRepo = NovelRollRepository(cache, failingClient)
		assertThrows(RuntimeException::class.java) {
			runBlocking { failingRepo.getDetailsImpl(seed) }
		}
		Unit
	}

	private fun buildCatalogPage1Html(): String = """
		<!DOCTYPE html>
		<html>
		<body>
			<section class="flex relative flex-col">
				<a data-card-link-type="poster" href="/book/peerless-martial-soul">
					<img src="https://img.novelroll.com/posters/8564/poster.jpg" />
				</a>
				<div class="badge badge-info">Ongoing</div>
				<a data-card-link-type="title" href="/book/peerless-martial-soul" title="Peerless Martial Soul">Peerless Martial Soul</a>
				<a href="/genre/action">Action</a>
			</section>
			<section class="flex relative flex-col">
				<a data-card-link-type="poster" href="/book/second-world">
					<img src="https://img.novelroll.com/posters/8376/poster.jpg" />
				</a>
				<div class="badge badge-warning">Finished</div>
				<a data-card-link-type="title" href="/book/second-world" title="Second World">Second World</a>
				<a href="/genre/fantasy">Fantasy</a>
			</section>
		</body>
		</html>
	""".trimIndent()

	private fun buildCatalogPage2Html(): String = """
		<!DOCTYPE html>
		<html>
		<body>
			<section class="flex relative flex-col">
				<a data-card-link-type="poster" href="/book/war-sovereign-soaring-the-heavens">
					<img src="https://img.novelroll.com/posters/9000/poster.jpg" />
				</a>
				<a data-card-link-type="title" href="/book/war-sovereign-soaring-the-heavens" title="War Sovereign Soaring The Heavens">War Sovereign Soaring The Heavens</a>
			</section>
		</body>
		</html>
	""".trimIndent()

	private fun buildSearchHtml(): String = """
		<!DOCTYPE html>
		<html>
		<body>
			<section class="flex relative flex-col">
				<a data-card-link-type="poster" href="/book/my-living-shadow-system-devours-to-make-me-stronger">
					<img src="https://img.novelroll.com/posters/1111/poster.jpg" />
				</a>
				<a data-card-link-type="title" href="/book/my-living-shadow-system-devours-to-make-me-stronger" title="My Living Shadow System Devours To Make Me Stronger">My Living Shadow System Devours To Make Me Stronger</a>
			</section>
		</body>
		</html>
	""".trimIndent()

	private fun buildGenreHtml(): String = """
		<!DOCTYPE html>
		<html>
		<body>
			<section class="flex relative flex-col">
				<a data-card-link-type="poster" href="/book/as-a-father-i-just-want-to-quietly-watch-you-live-a-long-life">
					<img src="https://img.novelroll.com/posters/2222/poster.jpg" />
				</a>
				<a data-card-link-type="title" href="/book/as-a-father-i-just-want-to-quietly-watch-you-live-a-long-life" title="As a father, I just want to quietly watch you live a long life">As a father, I just want to quietly watch you live a long life</a>
			</section>
		</body>
		</html>
	""".trimIndent()

	private fun buildNovelDetailsHtml(): String = """
		<!DOCTYPE html>
		<html>
		<body>
			<div wire:name="pages::book.show">
				<h1>Peerless Martial Soul</h1>
				<img src="https://img.novelroll.com/posters/8564/poster.jpg" alt="cover" />
				<div class="flex">
					<span>Publication status</span>
					<span class="badge badge-info">Ongoing</span>
				</div>
				<a class="badge badge-secondary" href="/genre/action">Action</a>
				<a class="badge badge-secondary" href="/genre/martial-arts">Martial arts</a>
				<p>Young Chen Feng struggles with a defective dantian that stifles his cultivation.</p>
			</div>
		</body>
		</html>
	""".trimIndent()

	private fun buildTocPage1Html(): String = """
		<!DOCTYPE html>
		<html>
		<body>
			<nav aria-label="Chapter pages">
				<a href="?toc">Chapters 4 – 3</a>
				<a href="?toc&page=2">Chapters 2 – 1</a>
			</nav>
			<ul id="chapters_list">
				<li class="list-row" data-chapter-slug="chapter-4-reaching-the-sky">
					<a href="/book/peerless-martial-soul/chapter-4-reaching-the-sky">
						<span>Chapter 4: Reaching the Sky</span>
					</a>
					<time datetime="2025-11-21T13:36:04+00:00">21 November 2025</time>
				</li>
				<li class="list-row" data-chapter-slug="chapter-3-oppress">
					<a href="/book/peerless-martial-soul/chapter-3-oppress">
						<span>Chapter 3: Oppress</span>
					</a>
					<time datetime="2025-11-21T13:36:04+00:00">21 November 2025</time>
				</li>
			</ul>
		</body>
		</html>
	""".trimIndent()

	private fun buildTocPage2Html(): String = """
		<!DOCTYPE html>
		<html>
		<body>
			<nav aria-label="Chapter pages">
				<a href="?toc">Chapters 4 – 3</a>
				<a href="?toc&page=2">Chapters 2 – 1</a>
			</nav>
			<ul id="chapters_list">
				<li class="list-row" data-chapter-slug="chapter-2-breakthrough">
					<a href="/book/peerless-martial-soul/chapter-2-breakthrough">
						<span>Chapter 2: Breakthrough!</span>
					</a>
					<time datetime="2025-11-20T10:00:00+00:00">20 November 2025</time>
				</li>
				<li class="list-row" data-chapter-slug="chapter-1-shou-tomb-for-five-years">
					<a href="/book/peerless-martial-soul/chapter-1-shou-tomb-for-five-years">
						<span>Chapter 1: Shou tomb for five years</span>
					</a>
					<time datetime="2025-11-19T08:00:00+00:00">19 November 2025</time>
				</li>
			</ul>
		</body>
		</html>
	""".trimIndent()

	private fun buildReaderChapterHtml(): String = """
		<!DOCTYPE html>
		<html>
		<body>
			<article class="prose prose-lg w-full max-w-4xl mx-auto">
				<div class="flex items-center not-prose mb-4">
					<button class="btn btn-outline btn-sm gap-2">Listen to chapter</button>
				</div>
				<h1>Chapter 1: Shou tomb for five years</h1>
				<p>Mortality is the fate of all men. Unless one attains the power of the ancients, who can truly endure?</p>
				<p>I have lived a life of joy and bold decisions.</p>
			</article>
		</body>
		</html>
	""".trimIndent()
}
