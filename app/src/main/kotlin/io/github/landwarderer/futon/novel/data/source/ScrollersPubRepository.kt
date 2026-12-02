package io.github.landwarderer.futon.novel.data.source

import io.github.landwarderer.futon.core.cache.MemoryContentCache
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.jsoup.Jsoup
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaListFilterCapabilities
import org.koitharu.kotatsu.parsers.model.MangaPage
import org.koitharu.kotatsu.parsers.model.MangaState
import org.koitharu.kotatsu.parsers.model.MangaTag
import org.koitharu.kotatsu.parsers.model.SortOrder
import org.koitharu.kotatsu.parsers.util.longHashCode
import org.koitharu.kotatsu.parsers.util.runCatchingCancellable
import java.net.URLEncoder

class ScrollersPubRepository(
	cache: MemoryContentCache,
	httpClient: OkHttpClient,
) : BaseNovelRepository(cache, httpClient, NovelParserSource.SCROLLERSPUB) {

	private val baseUrl = source.defaultUrl
	internal var chaptersPageLimit = 5000

	override val sortOrders: Set<SortOrder> = setOf(
		SortOrder.POPULARITY,
		SortOrder.UPDATED,
		SortOrder.RATING,
		SortOrder.RELEVANCE,
	)

	override var defaultSortOrder: SortOrder = SortOrder.POPULARITY

	override val filterCapabilities: MangaListFilterCapabilities = MangaListFilterCapabilities(
		isSearchSupported = true,
		isSearchWithFiltersSupported = true,
	)

	override suspend fun getList(offset: Int, order: SortOrder?, filter: MangaListFilter?): List<Manga> {
		val query = filter?.query?.trim().orEmpty()
		val limit = 20

		val queryParams = mutableListOf<String>()
		queryParams.add("offset=$offset")
		queryParams.add("limit=$limit")

		if (query.isNotEmpty()) {
			queryParams.add("search=${URLEncoder.encode(query, "UTF-8")}")
		}

		val sortParam = when (order ?: defaultSortOrder) {
			SortOrder.UPDATED -> "updated_at"
			SortOrder.RATING -> "rating"
			SortOrder.POPULARITY, SortOrder.RELEVANCE -> "views"
			else -> "views"
		}
		queryParams.add("sort_by=$sortParam")

		filter?.tags?.firstOrNull()?.let { tag ->
			if (tag.key.isNotEmpty()) {
				queryParams.add("tag=${URLEncoder.encode(tag.key, "UTF-8")}")
			}
		}

		val url = "$baseUrl/api/novels?${queryParams.joinToString("&")}"
		val jsonStr = fetchString(url, mapOf("Accept" to "application/json"))
		val root = JSONObject(jsonStr)
		val items = root.optJSONArray("items") ?: return emptyList()

		val result = ArrayList<Manga>(items.length())
		for (i in 0 until items.length()) {
			val item = items.optJSONObject(i) ?: continue
			parseNovelItem(item)?.let { result.add(it) }
		}
		return result
	}

	public override suspend fun getDetailsImpl(manga: Manga): Manga {
		val slugOrId = manga.url.trimEnd('/').substringAfterLast('/')
		val detailUrl = "$baseUrl/api/novel/$slugOrId"
		val jsonStr = fetchString(detailUrl, mapOf("Accept" to "application/json"))
		val json = JSONObject(jsonStr)

		val novelId = json.optString("id").ifEmpty { slugOrId }
		val title = json.optString("title").ifEmpty { manga.title }
		val synopsis = json.optString("synopsis").ifEmpty { manga.description.orEmpty() }

		val coverFile = json.optString("cover_file")
		val coverUrl = if (coverFile.isNotEmpty()) {
			"$baseUrl/static/$coverFile"
		} else {
			json.optString("cover_url").ifEmpty { manga.coverUrl }
		}

		val rating = json.optDouble("rating", 0.0).toFloat()

		val statusStr = json.optString("status")
		val state = when {
			statusStr.equals("completed", ignoreCase = true) -> MangaState.FINISHED
			statusStr.equals("ongoing", ignoreCase = true) -> MangaState.ONGOING
			else -> manga.state
		}

		val authors = mutableSetOf<String>()
		val authorsArray = json.optJSONArray("authors")
		if (authorsArray != null) {
			for (i in 0 until authorsArray.length()) {
				val a = authorsArray.optString(i).trim()
				if (a.isNotEmpty()) authors.add(a)
			}
		}
		if (authors.isEmpty() && manga.authors.isNotEmpty()) {
			authors.addAll(manga.authors)
		}

		val tags = mutableSetOf<MangaTag>()
		val tagsArray = json.optJSONArray("tags")
		if (tagsArray != null) {
			for (i in 0 until tagsArray.length()) {
				val t = tagsArray.optString(i).trim()
				if (t.isNotEmpty()) {
					tags.add(MangaTag(key = t, title = t, source = source))
				}
			}
		}
		if (tags.isEmpty() && manga.tags.isNotEmpty()) {
			tags.addAll(manga.tags)
		}

		val chapters = loadAllChapters(novelId, manga.url)

		return manga.copy(
			title = title,
			description = synopsis.ifEmpty { null },
			coverUrl = coverUrl,
			largeCoverUrl = coverUrl,
			rating = if (rating > 0f) rating else manga.rating,
			authors = authors,
			tags = tags,
			state = state,
			chapters = chapters,
		)
	}

	private suspend fun loadAllChapters(novelId: String, novelUrl: String): List<MangaChapter> {
		val pageLimit = chaptersPageLimit
		var offset = 0
		val chapters = ArrayList<MangaChapter>()

		while (true) {
			val chaptersUrl = "$baseUrl/api/novel/$novelId/chapters?limit=$pageLimit&offset=$offset"
			val jsonStr = fetchString(chaptersUrl, mapOf("Accept" to "application/json"))
			val json = JSONObject(jsonStr)
			val items = json.optJSONArray("items") ?: break
			if (items.length() == 0) break

			for (i in 0 until items.length()) {
				val ch = items.optJSONObject(i) ?: continue
				val chapterId = ch.optString("id")
				if (chapterId.isEmpty()) continue

				val serial = ch.optInt("serial", offset + i + 1)
				val chapterTitle = ch.optString("title").ifEmpty { "Chapter $serial" }
				val chapterUrl = "$baseUrl/read/$chapterId"
				val createdAt = ch.optLong("created_at", 0L)

				chapters.add(
					MangaChapter(
						id = "${source.name}_$chapterUrl".longHashCode(),
						title = chapterTitle,
						number = serial.toFloat(),
						volume = 0,
						url = chapterUrl,
						uploadDate = createdAt,
						source = source,
						scanlator = null,
						branch = null,
					)
				)
			}

			val total = json.optInt("total", -1)
			offset += items.length()
			if (items.length() < pageLimit || (total in 0..offset)) {
				break
			}
		}
		return chapters
	}

	public override suspend fun getPagesImpl(chapter: MangaChapter): List<MangaPage> {
		val chapterId = chapter.url.trimEnd('/').substringAfterLast('/')
		val readUrl = "$baseUrl/api/chapter/$chapterId/read"

		val rawHtml = runCatchingCancellable {
			val jsonStr = fetchString(readUrl, mapOf("Accept" to "application/json"))
			val json = JSONObject(jsonStr)
			json.optString("content", "")
		}.getOrElse { error ->
			val msg = error.message.orEmpty()
			if (error is JSONException || msg.startsWith("HTTP error 404")) {
				""
			} else {
				throw error
			}
		}

		val htmlContent = if (rawHtml.isNotEmpty()) {
			cleanReaderHtml(rawHtml)
		} else {
			val doc = fetchDocument(chapter.url)
			val article = doc.selectFirst("article, #chapter-content")
				?: throw RuntimeException("Chapter content not found at ${chapter.url}")
			cleanReaderHtml(article.html())
		}

		return listOf(
			MangaPage(
				id = chapter.id,
				url = htmlContent,
				preview = null,
				source = source,
			)
		)
	}

	private fun cleanReaderHtml(rawHtml: String): String {
		val doc = Jsoup.parseBodyFragment(rawHtml, baseUrl)
		doc.select("ins, [id^=bg-ssp-], [id^=pf-], #frame, div.ads, div.ads-holder, script, style, iframe, .comments-widget, .ad-box").remove()

		for (img in doc.select("img")) {
			val src = img.attr("src")
			if (src.startsWith("/")) {
				img.attr("src", "$baseUrl$src")
			}
		}

		// Remove empty paragraphs
		for (p in doc.select("p")) {
			if (p.text().isBlank() && p.children().isEmpty()) {
				p.remove()
			}
		}

		return doc.body().html()
	}

	private fun parseNovelItem(json: JSONObject): Manga? {
		val id = json.optString("id")
		val slug = json.optString("slug").ifEmpty { id }
		if (slug.isEmpty()) return null

		val title = json.optString("title").ifEmpty { return null }
		val url = "$baseUrl/novel/$slug"

		val coverFile = json.optString("cover_file")
		val coverUrl = if (coverFile.isNotEmpty()) {
			"$baseUrl/static/$coverFile"
		} else {
			json.optString("cover_url")
		}

		val rating = json.optDouble("rating", 0.0).toFloat()
		val desc = json.optString("synopsis").ifEmpty { null }

		val statusStr = json.optString("status")
		val state = when {
			statusStr.equals("completed", ignoreCase = true) -> MangaState.FINISHED
			statusStr.equals("ongoing", ignoreCase = true) -> MangaState.ONGOING
			else -> null
		}

		val tags = mutableSetOf<MangaTag>()
		val tagsArray = json.optJSONArray("tags")
		if (tagsArray != null) {
			for (i in 0 until tagsArray.length()) {
				val t = tagsArray.optString(i).trim()
				if (t.isNotEmpty()) {
					tags.add(MangaTag(key = t, title = t, source = source))
				}
			}
		}

		val authors = mutableSetOf<String>()
		val authorsArray = json.optJSONArray("authors")
		if (authorsArray != null) {
			for (i in 0 until authorsArray.length()) {
				val a = authorsArray.optString(i).trim()
				if (a.isNotEmpty()) authors.add(a)
			}
		}

		return Manga(
			id = "${source.name}_$url".longHashCode(),
			title = title,
			altTitles = emptySet(),
			url = url,
			publicUrl = url,
			rating = rating,
			contentRating = null,
			coverUrl = coverUrl,
			tags = tags,
			state = state,
			authors = authors,
			largeCoverUrl = coverUrl,
			description = desc,
			chapters = null,
			source = source,
		)
	}
}
