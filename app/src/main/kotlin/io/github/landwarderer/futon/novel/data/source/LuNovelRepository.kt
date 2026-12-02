package io.github.landwarderer.futon.novel.data.source

import io.github.landwarderer.futon.core.cache.MemoryContentCache
import io.github.landwarderer.futon.core.util.ext.printStackTraceDebug
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Entities
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaPage
import org.koitharu.kotatsu.parsers.model.MangaState
import org.koitharu.kotatsu.parsers.model.MangaTag
import org.koitharu.kotatsu.parsers.model.SortOrder
import org.koitharu.kotatsu.parsers.util.longHashCode
import org.koitharu.kotatsu.parsers.util.runCatchingCancellable
import java.net.URLEncoder

class LuNovelRepository(
	cache: MemoryContentCache,
	httpClient: OkHttpClient,
) : BaseNovelRepository(cache, httpClient, NovelParserSource.LUNOVEL) {

	private val baseUrl = source.defaultUrl
	private val apiBaseUrl = "https://api.lunovel.me/api/v1"
	private val imgBaseUrl = "https://img.lunovel.me"

	override val sortOrders: Set<SortOrder> = setOf(
		SortOrder.UPDATED,
		SortOrder.POPULARITY,
		SortOrder.RATING,
		SortOrder.NEWEST,
	)

	override var defaultSortOrder: SortOrder = SortOrder.UPDATED

	override suspend fun getList(offset: Int, order: SortOrder?, filter: MangaListFilter?): List<Manga> {
		val page = (offset / PAGE_SIZE) + 1
		val query = filter?.query?.trim().orEmpty()

		return if (query.isNotEmpty()) {
			runCatchingCancellable {
				searchViaApi(query, page)
			}.getOrElse {
				it.printStackTraceDebug()
				searchViaHtml(query, page)
			}
		} else {
			runCatchingCancellable {
				fetchCatalogViaApi(page, order)
			}.getOrElse {
				it.printStackTraceDebug()
				fetchCatalogViaHtml(page, order)
			}
		}
	}

	public override suspend fun getDetailsImpl(manga: Manga): Manga {
		val slug = manga.url.substringAfterLast("/novel/").trimEnd('/').substringBefore('/')

		return runCatchingCancellable {
			fetchDetailsViaApi(slug, manga)
		}.getOrElse {
			it.printStackTraceDebug()
			fetchDetailsViaHtml(manga)
		}
	}

	private suspend fun searchViaApi(query: String, page: Int): List<Manga> {
		val encoded = URLEncoder.encode(query, "UTF-8")
		val url = "$apiBaseUrl/search?q=$encoded&type=all&page=$page&limit=$PAGE_SIZE"
		val jsonStr = fetchString(url, mapOf("Accept" to "application/json"))
		val json = JSONObject(jsonStr)
		val data = json.optJSONArray("data") ?: JSONArray()

		val list = ArrayList<Manga>(data.length())
		for (i in 0 until data.length()) {
			val item = data.optJSONObject(i) ?: continue
			val itemType = item.optString("_type", "novel")
			if (itemType != "novel" && !item.has("chapterCount")) continue

			val id = item.optString("id")
			val slug = item.optString("slug").ifEmpty { id }
			val title = item.optString("title")
			if (title.isEmpty()) continue

			val href = "$baseUrl/novel/$slug"
			val rawCover = item.optString("coverUrl")
			val coverUrl = resolveCoverUrl(rawCover)
			val author = item.optString("authorName")
			val desc = item.optString("description")

			list.add(
				Manga(
					id = "${source.name}_$href".longHashCode(),
					title = title,
					altTitles = emptySet(),
					url = href,
					publicUrl = href,
					rating = 0f,
					contentRating = null,
					coverUrl = coverUrl,
					tags = emptySet(),
					state = null,
					authors = if (author.isNotEmpty()) setOf(author) else emptySet(),
					largeCoverUrl = coverUrl,
					description = desc.ifEmpty { null },
					chapters = null,
					source = source,
				)
			)
		}
		return list
	}

	private suspend fun searchViaHtml(query: String, page: Int): List<Manga> {
		val encoded = URLEncoder.encode(query, "UTF-8")
		val url = if (page > 1) "$baseUrl/search?q=$encoded&page=$page" else "$baseUrl/search?q=$encoded"
		val doc = fetchDocument(url)
		return parseNovelsFromDoc(doc)
	}

	private suspend fun fetchCatalogViaApi(page: Int, order: SortOrder?): List<Manga> {
		val sortParam = when (order) {
			SortOrder.POPULARITY -> "popular"
			SortOrder.RATING -> "rating"
			SortOrder.NEWEST -> "newest"
			else -> "updated"
		}
		val url = "$apiBaseUrl/novels?page=$page&limit=$PAGE_SIZE&sort=$sortParam"
		val jsonStr = fetchString(url, mapOf("Accept" to "application/json"))
		val json = JSONObject(jsonStr)
		val novels = json.optJSONArray("novels") ?: JSONArray()

		val list = ArrayList<Manga>(novels.length())
		for (i in 0 until novels.length()) {
			val item = novels.optJSONObject(i) ?: continue
			val id = item.optString("id")
			val slug = item.optString("slug").ifEmpty { id }
			val title = item.optString("title")
			if (title.isEmpty()) continue

			val href = "$baseUrl/novel/$slug"
			val rawCover = item.optString("coverUrl")
			val coverUrl = resolveCoverUrl(rawCover)
			val author = item.optString("author")
			val desc = item.optString("synopsis")
			val rating = item.optDouble("userRating", 0.0).toFloat()
			val statusStr = item.optString("status")
			val state = when {
				statusStr.equals("completed", ignoreCase = true) -> MangaState.FINISHED
				statusStr.equals("ongoing", ignoreCase = true) -> MangaState.ONGOING
				else -> null
			}
			val tags = parseTags(item.optJSONArray("genres"))

			list.add(
				Manga(
					id = "${source.name}_$href".longHashCode(),
					title = title,
					altTitles = emptySet(),
					url = href,
					publicUrl = href,
					rating = rating,
					contentRating = null,
					coverUrl = coverUrl,
					tags = tags,
					state = state,
					authors = if (author.isNotEmpty()) setOf(author) else emptySet(),
					largeCoverUrl = coverUrl,
					description = desc.ifEmpty { null },
					chapters = null,
					source = source,
				)
			)
		}
		return list
	}

	private suspend fun fetchCatalogViaHtml(page: Int, order: SortOrder?): List<Manga> {
		val sortParam = when (order) {
			SortOrder.POPULARITY -> "popular"
			SortOrder.RATING -> "rating"
			SortOrder.NEWEST -> "newest"
			else -> "updated"
		}
		val url = if (page > 1) "$baseUrl/browse?page=$page&sort=$sortParam" else "$baseUrl/browse?sort=$sortParam"
		val doc = fetchDocument(url)
		return parseNovelsFromDoc(doc)
	}

	private fun parseNovelsFromDoc(doc: Document): List<Manga> {
		val items = doc.select("article")
		return items.mapNotNull { element ->
			val titleEl = element.selectFirst("h3 a, a[href^='/novel/']") ?: return@mapNotNull null
			val title = titleEl.text().trim()
			if (title.isEmpty()) return@mapNotNull null

			val href = titleEl.absUrl("href").ifEmpty {
				val rel = titleEl.attr("href")
				if (rel.startsWith("/")) "$baseUrl$rel" else "$baseUrl/$rel"
			}
			val coverEl = element.selectFirst("img")
			val coverSrc = coverEl?.absUrl("src")?.ifEmpty { null }
				?: coverEl?.attr("src")?.let { if (it.startsWith("/")) "$baseUrl$it" else "$baseUrl/$it" }
			val coverUrl = resolveCoverUrl(coverSrc.orEmpty())

			val desc = element.selectFirst("p.line-clamp-2, p")?.text()?.trim()

			Manga(
				id = "${source.name}_$href".longHashCode(),
				title = title,
				altTitles = emptySet(),
				url = href,
				publicUrl = href,
				rating = 0f,
				contentRating = null,
				coverUrl = coverUrl,
				tags = emptySet(),
				state = null,
				authors = emptySet(),
				largeCoverUrl = coverUrl,
				description = desc,
				chapters = null,
				source = source,
			)
		}
	}

	private suspend fun fetchDetailsViaApi(slug: String, manga: Manga): Manga {
		val url = "$apiBaseUrl/novels/$slug"
		val jsonStr = fetchString(url, mapOf("Accept" to "application/json"))
		val json = JSONObject(jsonStr)

		val title = json.optString("title").ifEmpty { manga.title }
		val author = json.optString("author")
		val authors = if (author.isNotBlank()) setOf(author) else manga.authors
		val rawCover = json.optString("coverUrl")
		val cover = resolveCoverUrl(rawCover).ifEmpty { manga.coverUrl }
		val desc = json.optString("synopsis").ifEmpty { manga.description }
		val rating = json.optDouble("userRating", 0.0).toFloat().takeIf { it > 0f } ?: manga.rating
		val statusStr = json.optString("status")
		val state = when {
			statusStr.equals("completed", ignoreCase = true) -> MangaState.FINISHED
			statusStr.equals("ongoing", ignoreCase = true) -> MangaState.ONGOING
			else -> manga.state
		}
		val tags = parseTags(json.optJSONArray("genres")).ifEmpty { manga.tags }

		val chapters = loadAllChapters(slug, manga.url)

		return manga.copy(
			title = title,
			description = desc,
			coverUrl = cover,
			largeCoverUrl = cover,
			authors = authors,
			tags = tags,
			state = state,
			rating = rating,
			chapters = chapters,
		)
	}

	private suspend fun fetchDetailsViaHtml(manga: Manga): Manga {
		val doc = fetchDocument(manga.url)
		val title = doc.selectFirst("h1.font-serif, h1")?.text()?.trim().orEmpty().ifEmpty { manga.title }
		val author = doc.selectFirst("a[href^='/author/'], a[href*='/author/']")?.text()?.trim()
		val authors = if (!author.isNullOrBlank()) setOf(author) else manga.authors
		val coverEl = doc.selectFirst("img[alt='$title'], img.object-cover")
		val cover = coverEl?.absUrl("src")?.ifEmpty { null }
			?: doc.selectFirst("meta[property=og:image]")?.attr("content")
			?: manga.coverUrl
		val desc = doc.selectFirst("h2:contains(Synopsis) + p, div.inner, .synopsis")?.text()?.trim()
			?: manga.description

		val statusEl = doc.selectFirst("span:contains(ongoing), span:contains(completed)")?.text().orEmpty()
		val state = when {
			statusEl.contains("completed", ignoreCase = true) -> MangaState.FINISHED
			statusEl.contains("ongoing", ignoreCase = true) -> MangaState.ONGOING
			else -> manga.state
		}

		val tags = doc.select("a[href*='/browse?genre=']").mapNotNull {
			val t = it.text().trim()
			if (t.isNotEmpty() && !t.contains("Browse more", ignoreCase = true)) {
				MangaTag(t, t, source)
			} else null
		}.toSet().ifEmpty { manga.tags }

		val slug = manga.url.substringAfterLast("/novel/").trimEnd('/').substringBefore('/')
		val chapters = loadAllChapters(slug, manga.url)

		return manga.copy(
			title = title,
			description = desc,
			coverUrl = cover,
			largeCoverUrl = cover,
			authors = authors,
			tags = tags,
			state = state,
			chapters = chapters,
		)
	}

	private suspend fun loadAllChapters(slug: String, novelUrl: String): List<MangaChapter> {
		val apiChapters = runCatchingCancellable {
			loadChaptersViaApi(slug)
		}.getOrNull()

		if (!apiChapters.isNullOrEmpty()) {
			return apiChapters
		}

		val doc = fetchDocument(novelUrl)
		return parseChaptersFromDom(doc, slug)
	}

	private suspend fun loadChaptersViaApi(slug: String): List<MangaChapter> {
		val firstPageUrl = "$apiBaseUrl/novels/$slug/chapters?page=1&limit=100&sort=oldest"
		val firstJsonStr = fetchString(firstPageUrl, mapOf("Accept" to "application/json"))
		val firstJson = JSONObject(firstJsonStr)
		val totalPages = firstJson.optInt("totalPages", 1)
		val firstData = firstJson.optJSONArray("data") ?: JSONArray()

		val allItems = ArrayList<JSONObject>(firstData.length() * totalPages.coerceAtLeast(1))
		for (i in 0 until firstData.length()) {
			val obj = firstData.optJSONObject(i)
			if (obj != null) allItems.add(obj)
		}

		if (totalPages > 1) {
			val semaphore = Semaphore(MAX_PARALLELISM)
			val remainingPages = (2..totalPages).toList()
			val additionalPages = coroutineScope {
				remainingPages.map { pageNum ->
					async(Dispatchers.IO) {
						semaphore.withPermit {
							val pageUrl = "$apiBaseUrl/novels/$slug/chapters?page=$pageNum&limit=100&sort=oldest"
							val jsonStr = fetchString(pageUrl, mapOf("Accept" to "application/json"))
							val pageJson = JSONObject(jsonStr)
							val data = pageJson.optJSONArray("data") ?: JSONArray()
							val items = ArrayList<JSONObject>(data.length())
							for (j in 0 until data.length()) {
								val item = data.optJSONObject(j)
								if (item != null) items.add(item)
							}
							pageNum to items
						}
					}
				}.awaitAll()
			}

			additionalPages.sortedBy { it.first }.forEach { (_, items) ->
				allItems.addAll(items)
			}
		}

		return allItems.mapIndexed { index, item ->
			val chapterId = item.optLong("id")
			val chapterNumber = item.optDouble("chapterNumber", (index + 1).toDouble()).toFloat()
			val title = item.optString("title").ifEmpty { "Chapter $chapterNumber" }
			val chapUrl = "$baseUrl/novel/$slug/chapters/$chapterId"

			MangaChapter(
				id = "${source.name}_$chapUrl".longHashCode(),
				title = title,
				number = chapterNumber,
				volume = 0,
				url = chapUrl,
				uploadDate = 0L,
				source = source,
				scanlator = null,
				branch = null,
			)
		}
	}

	private fun parseChaptersFromDom(doc: Document, slug: String): List<MangaChapter> {
		val chapterLinks = doc.select("a[href*='/chapters/']")
		return chapterLinks.mapIndexedNotNull { index, a ->
			val rawHref = a.attr("href").trim()
			val chapterId = rawHref.substringAfter("/chapters/", "")
				.substringBefore("?")
				.substringBefore("#")
				.trimEnd('/')
			val chapUrl = if (chapterId.isNotEmpty()) {
				"$baseUrl/novel/$slug/chapters/$chapterId"
			} else {
				a.absUrl("href").ifEmpty {
					if (rawHref.startsWith("/")) "$baseUrl$rawHref" else "$baseUrl/$rawHref"
				}.trimEnd('/')
			}
			val title = a.selectFirst("span.truncate, span[class*='font-medium']")?.text()?.trim()
				?: a.text().trim()
			if (title.isEmpty()) return@mapIndexedNotNull null

			val number = CHAPTER_NUMBER_REGEX.find(title)?.groupValues?.get(1)?.toFloatOrNull()
				?: (index + 1).toFloat()

			MangaChapter(
				id = "${source.name}_$chapUrl".longHashCode(),
				title = title,
				number = number,
				volume = 0,
				url = chapUrl,
				uploadDate = 0L,
				source = source,
				scanlator = null,
				branch = null,
			)
		}
	}

	public override suspend fun getPagesImpl(chapter: MangaChapter): List<MangaPage> {
		val chapterId = chapter.url.substringAfterLast("/chapters/").trimEnd('/').toLongOrNull()
		val contentHtml = if (chapterId != null) {
			runCatchingCancellable {
				fetchChapterContentViaApi(chapterId)
			}.getOrElse { error ->
				val msg = error.message.orEmpty()
				if (error is JSONException || msg.startsWith("HTTP error 404") || msg.startsWith("Empty chapter content")) {
					null
				} else {
					throw error
				}
			}
		} else {
			null
		} ?: fetchChapterContentViaHtml(chapter.url)

		return listOf(
			MangaPage(
				id = chapter.id,
				url = contentHtml,
				preview = null,
				source = source,
			)
		)
	}

	private suspend fun fetchChapterContentViaApi(chapterId: Long): String {
		val apiUrl = "$apiBaseUrl/chapters/$chapterId"
		val jsonStr = fetchString(apiUrl, mapOf("Accept" to "application/json"))
		val json = JSONObject(jsonStr)
		val content = json.optString("content", "")
		if (content.isBlank()) {
			throw RuntimeException("Empty chapter content for ID $chapterId")
		}

		return content.split("\n\n", "\n")
			.map { it.trim() }
			.filter { it.isNotEmpty() }
			.joinToString("\n") { "<p>${Entities.escape(it)}</p>" }
	}

	private suspend fun fetchChapterContentViaHtml(url: String): String {
		val doc = fetchDocument(url)
		val article = doc.selectFirst("article") ?: doc.selectFirst("div#article, #article") ?: doc.body()
		article.select("script, style, iframe, nav, .ad-box, button, [id^=bg-ssp]").remove()
		val html = article.html()
		if (html.isBlank()) {
			throw RuntimeException("Failed to extract chapter HTML from $url")
		}
		return html
	}

	private fun resolveCoverUrl(raw: String): String {
		val trimmed = raw.trim()
		return when {
			trimmed.isEmpty() -> ""
			trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
			trimmed.startsWith("/") -> "$imgBaseUrl$trimmed"
			else -> "$imgBaseUrl/$trimmed"
		}
	}

	private fun parseTags(array: JSONArray?): Set<MangaTag> {
		if (array == null || array.length() == 0) return emptySet()
		val tags = LinkedHashSet<MangaTag>()
		for (i in 0 until array.length()) {
			val item = array.opt(i)
			when (item) {
				is JSONObject -> {
					val name = item.optString("name").trim()
					val slug = item.optString("slug", name).trim()
					if (name.isNotEmpty()) {
						tags.add(MangaTag(name, slug, source))
					}
				}
				is String -> {
					val trimmed = item.trim()
					if (trimmed.isNotEmpty()) {
						tags.add(MangaTag(trimmed, trimmed, source))
					}
				}
			}
		}
		return tags
	}

	companion object {
		private const val PAGE_SIZE = 20
		private const val MAX_PARALLELISM = 4
		private val CHAPTER_NUMBER_REGEX = Regex("""(?:Ch(?:apter)?\.?\s*)(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
	}
}
