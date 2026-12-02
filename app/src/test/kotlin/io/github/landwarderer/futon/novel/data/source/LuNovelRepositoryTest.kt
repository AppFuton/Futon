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

class LuNovelRepositoryTest {

	private val httpClient = OkHttpClient.Builder()
		.addInterceptor { chain ->
			val url = chain.request().url.toString()
			val (body, mediaType) = when {
				url.contains("/api/v1/search") -> buildSearchJsonResponse() to "application/json; charset=utf-8"
				url.contains("/api/v1/novels/6599-shadow-slave/chapters") -> buildChaptersJsonResponse() to "application/json; charset=utf-8"
				url.contains("/api/v1/novels/6599-shadow-slave") -> buildNovelDetailsJsonResponse() to "application/json; charset=utf-8"
				url.contains("/api/v1/novels") -> buildCatalogJsonResponse() to "application/json; charset=utf-8"
				url.contains("/api/v1/chapters/2030740") -> buildChapterContentJsonResponse() to "application/json; charset=utf-8"
				else -> "{}" to "application/json; charset=utf-8"
			}
			Response.Builder()
				.request(chain.request())
				.protocol(Protocol.HTTP_1_1)
				.code(200)
				.message("OK")
				.body(body.toResponseBody(mediaType.toMediaType()))
				.build()
		}
		.build()

	private val cache = mock(MemoryContentCache::class.java)
	private val repository = LuNovelRepository(cache, httpClient)

	@Test
	fun testGetList_catalog() = runBlocking {
		val novels = repository.getList(0, SortOrder.UPDATED, null)
		assertTrue("Catalog should return novels", novels.isNotEmpty())

		val first = novels.first()
		assertEquals("Shadow Slave", first.title)
		assertEquals("https://lunovel.me/novel/6599-shadow-slave", first.url)
		assertEquals("https://img.lunovel.me/img/c/6599-shadow-slave.webp", first.coverUrl)
		assertEquals("Guiltythree", first.authors.firstOrNull())
		assertEquals(MangaState.ONGOING, first.state)
		assertTrue(first.tags.any { it.title == "Action" })
	}

	@Test
	fun testGetList_search() = runBlocking {
		val filter = MangaListFilter(query = "shadow")
		val results = repository.getList(0, null, filter)
		assertTrue("Search should return results", results.isNotEmpty())

		val first = results.first()
		assertEquals("DxD: Shadow Monarch", first.title)
		assertEquals("https://lunovel.me/novel/5754-dxd-shadow-monarch", first.url)
		assertEquals("https://img.lunovel.me/img/c/5754-dxd-shadow-monarch.webp", first.coverUrl)
		assertEquals("6_Shingami_9", first.authors.firstOrNull())
	}

	@Test
	fun testGetDetailsImpl() = runBlocking {
		val seed = Manga(
			id = 12345L,
			title = "Shadow Slave",
			altTitles = emptySet(),
			url = "https://lunovel.me/novel/6599-shadow-slave",
			publicUrl = "https://lunovel.me/novel/6599-shadow-slave",
			rating = 0f,
			contentRating = null,
			coverUrl = "",
			tags = emptySet(),
			state = null,
			authors = emptySet(),
			largeCoverUrl = null,
			description = null,
			chapters = null,
			source = NovelParserSource.LUNOVEL,
		)

		val details = repository.getDetailsImpl(seed)
		assertEquals("Shadow Slave", details.title)
		assertEquals("Guiltythree", details.authors.firstOrNull())
		assertEquals("https://img.lunovel.me/img/c/6599-shadow-slave.webp", details.coverUrl)
		assertEquals(MangaState.ONGOING, details.state)
		assertTrue(details.rating > 4.0f)
		assertNotNull(details.description)
		assertTrue(details.description!!.contains("Nightmare Spell"))

		val chapters = details.chapters
		assertNotNull(chapters)
		assertTrue(chapters!!.isNotEmpty())
		val firstCh = chapters.first()
		assertEquals("Chapter 1 Nightmare Begins", firstCh.title)
		assertEquals("https://lunovel.me/novel/6599-shadow-slave/chapters/2030740", firstCh.url)
		assertEquals(1.0f, firstCh.number)
	}

	@Test
	fun testGetPagesImpl() = runBlocking {
		val chapter = MangaChapter(
			id = 99999L,
			title = "Chapter 1 Nightmare Begins",
			number = 1.0f,
			volume = 0,
			url = "https://lunovel.me/novel/6599-shadow-slave/chapters/2030740",
			uploadDate = 0L,
			source = NovelParserSource.LUNOVEL,
			scanlator = null,
			branch = null,
		)

		val pages = repository.getPagesImpl(chapter)
		assertTrue(pages.isNotEmpty())
		val page = pages.first()
		assertTrue(page.url.contains("<p>A frail-looking young man</p>"))
		assertTrue(page.url.contains("<p>After all, his life was coming to an end.</p>"))
	}

	@Test
	fun testApiTextIsHtmlEscapedAndHtmlFallbackNormalizesUrls() = runBlocking {
		val client = OkHttpClient.Builder()
			.addInterceptor { chain ->
				val url = chain.request().url.toString()
				val (body, mediaType) = when {
					url.contains("/api/v1/chapters/99") -> """
						{"id": 99, "content": "<System Alert> & 1 < 2"}
					""".trimIndent() to "application/json; charset=utf-8"
					url.contains("/api/v1/novels/6599-shadow-slave/chapters") -> "{}" to "application/json; charset=utf-8"
					url.contains("/api/v1/novels/6599-shadow-slave") -> buildNovelDetailsJsonResponse() to "application/json; charset=utf-8"
					else -> """
						<html><body>
							<a href="/novel/6599-shadow-slave/chapters/2030740?utm=1"><span>Chapter 1 Nightmare Begins</span></a>
						</body></html>
					""".trimIndent() to "text/html; charset=utf-8"
				}
				val code = if (url.contains("/api/v1/novels/6599-shadow-slave/chapters")) 500 else 200
				Response.Builder()
					.request(chain.request())
					.protocol(Protocol.HTTP_1_1)
					.code(code)
					.message(if (code == 200) "OK" else "Error")
					.body(body.toResponseBody(mediaType.toMediaType()))
					.build()
			}
			.build()

		val repo = LuNovelRepository(cache, client)
		val escapedPages = repo.getPagesImpl(
			MangaChapter(
				id = 1L,
				title = "Ch 99",
				number = 99f,
				volume = 0,
				url = "https://lunovel.me/novel/6599-shadow-slave/chapters/99",
				uploadDate = 0L,
				source = NovelParserSource.LUNOVEL,
				scanlator = null,
				branch = null,
			)
		)
		val escapedHtml = escapedPages.first().url
		assertTrue(escapedHtml.contains("<p>&lt;System Alert&gt; &amp; 1 &lt; 2</p>"))

		val seed = Manga(
			id = 12345L,
			title = "Shadow Slave",
			altTitles = emptySet(),
			url = "https://lunovel.me/novel/6599-shadow-slave",
			publicUrl = "https://lunovel.me/novel/6599-shadow-slave",
			rating = 0f,
			contentRating = null,
			coverUrl = "",
			tags = emptySet(),
			state = null,
			authors = emptySet(),
			largeCoverUrl = null,
			description = null,
			chapters = null,
			source = NovelParserSource.LUNOVEL,
		)
		val details = repo.getDetailsImpl(seed)
		assertEquals(
			"https://lunovel.me/novel/6599-shadow-slave/chapters/2030740",
			details.chapters?.first()?.url,
		)
	}

	private fun buildCatalogJsonResponse(): String = """
		{
			"novels": [
				{
					"id": "6599",
					"slug": "6599-shadow-slave",
					"title": "Shadow Slave",
					"author": "Guiltythree",
					"authorId": "126169",
					"coverUrl": "/img/c/6599-shadow-slave.webp",
					"synopsis": "Sunny, a young man born into hardship...",
					"userRating": 4.8,
					"status": "ongoing",
					"genres": [
						{"id": "175", "name": "Action", "slug": "action"},
						{"id": "275", "name": "Adventure", "slug": "adventure"}
					]
				}
			],
			"total": 11587
		}
	""".trimIndent()

	private fun buildSearchJsonResponse(): String = """
		{
			"total": 1,
			"page": 1,
			"limit": 20,
			"type": "all",
			"data": [
				{
					"id": "5754",
					"slug": "5754-dxd-shadow-monarch",
					"title": "DxD: Shadow Monarch",
					"coverUrl": "/img/c/5754-dxd-shadow-monarch.webp",
					"authorName": "6_Shingami_9",
					"authorId": "427",
					"description": "Almighty Monarch...",
					"chapterCount": 239,
					"_type": "novel"
				}
			]
		}
	""".trimIndent()

	private fun buildNovelDetailsJsonResponse(): String = """
		{
			"id": "6599",
			"slug": "6599-shadow-slave",
			"title": "Shadow Slave",
			"author": "Guiltythree",
			"authorId": "126169",
			"coverUrl": "/img/c/6599-shadow-slave.webp",
			"synopsis": "Sunny, a young man born into hardship, selected by the Nightmare Spell...",
			"userRating": 4.85,
			"status": "ongoing",
			"genres": [
				{"id": "175", "name": "Action", "slug": "action"}
			]
		}
	""".trimIndent()

	private fun buildChaptersJsonResponse(): String = """
		{
			"data": [
				{
					"id": 2030740,
					"novelId": 6599,
					"externalId": "2030740",
					"slug": "6599-shadow-slave-2030740",
					"chapterNumber": 1,
					"title": "Chapter 1 Nightmare Begins",
					"createdAt": "2026-08-14T05:02:33.910Z"
				}
			],
			"total": 1,
			"page": 1,
			"limit": 100,
			"totalPages": 1
		}
	""".trimIndent()

	private fun buildChapterContentJsonResponse(): String = """
		{
			"id": 2030740,
			"novelId": 6599,
			"externalId": "2030740",
			"slug": "6599-shadow-slave-2030740",
			"chapterNumber": 1,
			"title": "Chapter 1 Nightmare Begins",
			"createdAt": "2026-08-14T05:02:33.910Z",
			"content": "A frail-looking young man\n\nAfter all, his life was coming to an end."
		}
	""".trimIndent()
}
