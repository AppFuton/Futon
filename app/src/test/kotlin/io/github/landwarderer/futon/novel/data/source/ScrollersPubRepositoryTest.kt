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

class ScrollersPubRepositoryTest {

	private val httpClient = OkHttpClient.Builder()
		.addInterceptor { chain ->
			val url = chain.request().url.toString()
			val responseJson = when {
				url.contains("/api/novels") && url.contains("search=shadow") -> buildSearchJson()
				url.contains("/api/novels") && url.contains("tag=action") -> buildGenreJson()
				url.contains("/api/novels") -> buildNovelsListJson()
				url.contains("/api/novel/17d20137-37bc-428a-b08c-a60ba62d97ce/chapters") -> buildChaptersJson()
				url.contains("/api/novel/shadow-slave") -> buildNovelDetailJson()
				url.contains("/api/chapter/de9eb013-47a4-42fb-b44b-6e030048d811/read") -> buildReaderJson()
				else -> "{}"
			}
			Response.Builder()
				.request(chain.request())
				.protocol(Protocol.HTTP_1_1)
				.code(200)
				.message("OK")
				.body(responseJson.toResponseBody("application/json; charset=utf-8".toMediaType()))
				.build()
		}
		.build()

	private val cache = mock(MemoryContentCache::class.java)
	private val repository = ScrollersPubRepository(cache, httpClient)

	@Test
	fun testGetList_popularityCatalog() = runBlocking {
		val novels = repository.getList(0, SortOrder.POPULARITY, null)
		assertTrue("Popularity catalog should return items", novels.isNotEmpty())
		assertEquals(2, novels.size)

		val first = novels.first()
		assertEquals("Shadow Slave", first.title)
		assertEquals("https://www.scrollerspub.com/novel/shadow-slave", first.url)
		assertEquals("https://www.scrollerspub.com/static/novels/17d20137/cover.jpg", first.coverUrl)
		assertTrue("Tags should contain adventure", first.tags.any { it.title == "adventure" })
		assertEquals(MangaState.ONGOING, first.state)
	}

	@Test
	fun testGetList_search() = runBlocking {
		val filter = MangaListFilter(query = "shadow")
		val novels = repository.getList(0, null, filter)
		assertTrue("Search should return items", novels.isNotEmpty())
		val first = novels.first()
		assertEquals("Shadow Slave", first.title)
	}

	@Test
	fun testGetDetailsImpl_and_loadAllChapters() = runBlocking {
		val stub = Manga(
			id = 12345L,
			title = "Shadow Slave",
			altTitles = emptySet(),
			url = "https://www.scrollerspub.com/novel/shadow-slave",
			publicUrl = "https://www.scrollerspub.com/novel/shadow-slave",
			rating = 0f,
			contentRating = null,
			coverUrl = "",
			tags = emptySet(),
			state = null,
			authors = emptySet(),
			largeCoverUrl = "",
			description = null,
			chapters = null,
			source = NovelParserSource.SCROLLERSPUB,
		)

		val details = repository.getDetailsImpl(stub)
		assertEquals("Shadow Slave", details.title)
		assertEquals("Sunny grows up with nothing...", details.description)
		assertEquals(MangaState.ONGOING, details.state)
		assertTrue("Authors should contain Guiltythree", details.authors.contains("Guiltythree"))
		assertNotNull(details.chapters)
		assertEquals(2, details.chapters?.size)

		val firstChapter = details.chapters!!.first()
		assertEquals("Chapter 1 Nightmare Begins", firstChapter.title)
		assertEquals("https://www.scrollerspub.com/read/de9eb013-47a4-42fb-b44b-6e030048d811", firstChapter.url)
		assertEquals(1f, firstChapter.number)
	}

	@Test
	fun testGetPagesImpl_stripsAdsAndSanitizes() = runBlocking {
		val chapter = MangaChapter(
			id = 54321L,
			title = "Chapter 1",
			number = 1f,
			volume = 0,
			url = "https://www.scrollerspub.com/read/de9eb013-47a4-42fb-b44b-6e030048d811",
			uploadDate = 0L,
			source = NovelParserSource.SCROLLERSPUB,
			scanlator = null,
			branch = null,
		)

		val pages = repository.getPagesImpl(chapter)
		assertEquals(1, pages.size)
		val html = pages.first().url
		assertTrue("Chapter title should be present", html.contains("Chapter 1 Nightmare Begins"))
		assertTrue("Prose text should be present", html.contains("A frail-looking young man"))
		assertFalse("Ad script container should be stripped", html.contains("bg-ssp-11623"))
		assertFalse("Middle ad banner should be stripped", html.contains("pf-4140-1"))
		assertFalse("Frame ad should be stripped", html.contains("id=\"frame\""))
	}

	@Test
	fun testLoadAllChapters_paginatesMultipleOffsets() = runBlocking {
		val client = OkHttpClient.Builder()
			.addInterceptor { chain ->
				val url = chain.request().url.toString()
				val body = when {
					url.contains("/chapters?limit=2&offset=0") -> """
						{
							"total": 3,
							"offset": 0,
							"limit": 2,
							"items": [
								{"id": "c1", "title": "Chapter 1", "serial": 1, "created_at": 100},
								{"id": "c2", "title": "Chapter 2", "serial": 2, "created_at": 200}
							]
						}
					""".trimIndent()
					url.contains("/chapters?limit=2&offset=2") -> """
						{
							"total": 3,
							"offset": 2,
							"limit": 2,
							"items": [
								{"id": "c3", "title": "Chapter 3", "serial": 3, "created_at": 300}
							]
						}
					""".trimIndent()
					else -> buildNovelDetailJson()
				}
				Response.Builder()
					.request(chain.request())
					.protocol(Protocol.HTTP_1_1)
					.code(200)
					.message("OK")
					.body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
					.build()
			}
			.build()

		val repo = ScrollersPubRepository(cache, client).apply {
			chaptersPageLimit = 2
		}
		val stub = Manga(
			id = 12345L,
			title = "Shadow Slave",
			altTitles = emptySet(),
			url = "https://www.scrollerspub.com/novel/shadow-slave",
			publicUrl = "https://www.scrollerspub.com/novel/shadow-slave",
			rating = 0f,
			contentRating = null,
			coverUrl = "",
			tags = emptySet(),
			state = null,
			authors = emptySet(),
			largeCoverUrl = "",
			description = null,
			chapters = null,
			source = NovelParserSource.SCROLLERSPUB,
		)

		val details = repo.getDetailsImpl(stub)
		assertEquals(3, details.chapters?.size)
		assertEquals("Chapter 3", details.chapters?.last()?.title)
	}

	@Test
	fun testGetPagesImpl_rethrows500AndFallsBackOnlyOn404() {
		val chapter = MangaChapter(
			id = 54321L,
			title = "Chapter 1",
			number = 1f,
			volume = 0,
			url = "https://www.scrollerspub.com/read/ch-1",
			uploadDate = 0L,
			source = NovelParserSource.SCROLLERSPUB,
			scanlator = null,
			branch = null,
		)

		val serverErrorClient = OkHttpClient.Builder()
			.addInterceptor { chain ->
				Response.Builder()
					.request(chain.request())
					.protocol(Protocol.HTTP_1_1)
					.code(500)
					.message("Server Error")
					.body("err".toResponseBody("text/plain".toMediaType()))
					.build()
			}
			.build()
		val serverErrorRepo = ScrollersPubRepository(cache, serverErrorClient)
		assertThrows(RuntimeException::class.java) {
			runBlocking { serverErrorRepo.getPagesImpl(chapter) }
		}

		val fallbackMissingContainerClient = OkHttpClient.Builder()
			.addInterceptor { chain ->
				val url = chain.request().url.toString()
				if (url.contains("/api/chapter/")) {
					Response.Builder()
						.request(chain.request())
						.protocol(Protocol.HTTP_1_1)
						.code(404)
						.message("Not Found")
						.body("not found".toResponseBody("text/plain".toMediaType()))
						.build()
				} else {
					Response.Builder()
						.request(chain.request())
						.protocol(Protocol.HTTP_1_1)
						.code(200)
						.message("OK")
						.body("<html><body><header>Site Nav</header><footer>Footer</footer></body></html>".toResponseBody("text/html".toMediaType()))
						.build()
				}
			}
			.build()
		val missingContainerRepo = ScrollersPubRepository(cache, fallbackMissingContainerClient)
		assertThrows(RuntimeException::class.java) {
			runBlocking { missingContainerRepo.getPagesImpl(chapter) }
		}
	}

	private fun buildNovelsListJson(): String = """
		{
			"total": 11875,
			"offset": 0,
			"limit": 20,
			"items": [
				{
					"id": "17d20137-37bc-428a-b08c-a60ba62d97ce",
					"slug": "shadow-slave",
					"title": "Shadow Slave",
					"cover_file": "novels/17d20137/cover.jpg",
					"rating": 5.0,
					"status": "ongoing",
					"tags": ["adventure", "fantasy", "action"],
					"authors": ["Guiltythree"],
					"synopsis": "Sunny grows up with nothing..."
				},
				{
					"id": "22222222-2222-2222-2222-222222222222",
					"slug": "lord-of-the-mysteries",
					"title": "Lord of the Mysteries",
					"cover_file": "novels/22222222/cover.jpg",
					"rating": 4.9,
					"status": "completed",
					"tags": ["mystery", "fantasy"],
					"authors": ["Cuttlefish That Loves Diving"],
					"synopsis": "With the rising tide of steam..."
				}
			]
		}
	""".trimIndent()

	private fun buildSearchJson(): String = """
		{
			"total": 1,
			"offset": 0,
			"limit": 20,
			"items": [
				{
					"id": "17d20137-37bc-428a-b08c-a60ba62d97ce",
					"slug": "shadow-slave",
					"title": "Shadow Slave",
					"cover_file": "novels/17d20137/cover.jpg",
					"rating": 5.0,
					"status": "ongoing",
					"tags": ["adventure", "fantasy"],
					"authors": ["Guiltythree"]
				}
			]
		}
	""".trimIndent()

	private fun buildGenreJson(): String = """
		{
			"total": 1,
			"offset": 0,
			"limit": 20,
			"items": [
				{
					"id": "17d20137-37bc-428a-b08c-a60ba62d97ce",
					"slug": "shadow-slave",
					"title": "Shadow Slave",
					"cover_file": "novels/17d20137/cover.jpg",
					"rating": 5.0,
					"status": "ongoing",
					"tags": ["action"]
				}
			]
		}
	""".trimIndent()

	private fun buildNovelDetailJson(): String = """
		{
			"id": "17d20137-37bc-428a-b08c-a60ba62d97ce",
			"slug": "shadow-slave",
			"title": "Shadow Slave",
			"synopsis": "Sunny grows up with nothing...",
			"cover_file": "novels/17d20137/cover.jpg",
			"rating": 5.0,
			"status": "ongoing",
			"authors": ["Guiltythree"],
			"tags": ["adventure", "fantasy", "action"]
		}
	""".trimIndent()

	private fun buildChaptersJson(): String = """
		{
			"total": 2,
			"offset": 0,
			"limit": 5000,
			"items": [
				{
					"id": "de9eb013-47a4-42fb-b44b-6e030048d811",
					"novel_id": "17d20137-37bc-428a-b08c-a60ba62d97ce",
					"title": "Chapter 1 Nightmare Begins",
					"serial": 1,
					"created_at": 1786408435431
				},
				{
					"id": "55b2065b-faae-4d18-9962-1b6b2f6b7c8a",
					"novel_id": "17d20137-37bc-428a-b08c-a60ba62d97ce",
					"title": "Chapter 2 Slave Caravan",
					"serial": 2,
					"created_at": 1786408435431
				}
			]
		}
	""".trimIndent()

	private fun buildReaderJson(): String = """
		{
			"novel": {
				"id": "17d20137-37bc-428a-b08c-a60ba62d97ce",
				"title": "Shadow Slave"
			},
			"chapter": {
				"id": "de9eb013-47a4-42fb-b44b-6e030048d811",
				"title": "Chapter 1 Nightmare Begins",
				"serial": 1
			},
			"content": "<div class=\"chapter-c\" id=\"chapter-content\"><div id=\"frame\"></div><h3>Chapter 1 Nightmare Begins</h3><p>A frail-looking young man with pale skin...</p><div class=\"ads ads-holder\"><div id=\"pf-4140-1\"></div></div><p>After all, his life was coming to an end.</p><div id=\"bg-ssp-11623\"></div></div>",
			"next_id": "55b2065b-faae-4d18-9962-1b6b2f6b7c8a",
			"previous_id": null
		}
	""".trimIndent()
}
