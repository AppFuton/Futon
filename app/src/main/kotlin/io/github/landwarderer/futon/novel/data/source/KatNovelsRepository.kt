package io.github.landwarderer.futon.novel.data.source

import io.github.landwarderer.futon.core.cache.MemoryContentCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaListFilterCapabilities
import org.koitharu.kotatsu.parsers.model.MangaPage
import org.koitharu.kotatsu.parsers.model.MangaSource
import org.koitharu.kotatsu.parsers.model.MangaState
import org.koitharu.kotatsu.parsers.model.MangaTag
import org.koitharu.kotatsu.parsers.model.SortOrder
import org.koitharu.kotatsu.parsers.util.longHashCode
import org.koitharu.kotatsu.parsers.util.runCatchingCancellable
import java.net.URLEncoder

class KatNovelsRepository(
	cache: MemoryContentCache,
	httpClient: OkHttpClient,
) : BaseNovelRepository(cache, httpClient, NovelParserSource.KATNOVELS) {

	private val baseUrl = source.defaultUrl

	override val sortOrders: Set<SortOrder> = setOf(
		SortOrder.POPULARITY,
		SortOrder.UPDATED,
		SortOrder.NEWEST,
		SortOrder.RELEVANCE,
	)

	override var defaultSortOrder: SortOrder = SortOrder.POPULARITY

	override val filterCapabilities: MangaListFilterCapabilities = MangaListFilterCapabilities(
		isSearchSupported = true,
		isSearchWithFiltersSupported = false,
	)

	override suspend fun getList(offset: Int, order: SortOrder?, filter: MangaListFilter?): List<Manga> {
		val page = (offset / 20) + 1
		val query = filter?.query?.trim().orEmpty()

		if (query.isNotEmpty()) {
			// First attempt: live JSON search via admin-ajax.php
			val liveResults = runCatchingCancellable {
				searchViaAjax(query)
			}.getOrNull()

			if (!liveResults.isNullOrEmpty()) {
				return liveResults
			}

			// Fallback: standard HTML search
			val encoded = URLEncoder.encode(query, "UTF-8")
			val searchUrl = if (page > 1) {
				"$baseUrl/page/$page/?s=$encoded&post_type=wp-novel"
			} else {
				"$baseUrl/?s=$encoded&post_type=wp-novel"
			}
			val doc = fetchDocument(searchUrl)
			return parseNovelsFromDoc(doc)
		}

		// KatNovels has a curated catalog; only page 1 is valid
		if (page > 1) {
			return emptyList()
		}

		val catalogUrl = "$baseUrl/all-series/"
		val doc = fetchDocument(catalogUrl)
		return parseNovelsFromDoc(doc)
	}

	private suspend fun searchViaAjax(query: String): List<Manga> {
		val ajaxUrl = "$baseUrl/wp-admin/admin-ajax.php"
		val responseStr = postForm(
			url = ajaxUrl,
			formParams = mapOf(
				"action" to "wp-novel-search-novel",
				"title" to query,
			),
			referer = baseUrl,
		)
		val json = JSONObject(responseStr)
		if (!json.optBoolean("success", false)) {
			return emptyList()
		}
		val dataArr = json.optJSONArray("data") ?: return emptyList()
		val result = ArrayList<Manga>(dataArr.length())
		for (i in 0 until dataArr.length()) {
			val item = dataArr.optJSONObject(i) ?: continue
			val title = item.optString("title").trim()
			val rawUrl = item.optString("url").trim()
			if (title.isEmpty() || rawUrl.isEmpty()) continue
			val cleanUrl = if (rawUrl.startsWith("http")) rawUrl else "$baseUrl$rawUrl"
			result.add(
				Manga(
					id = "${source.name}_$cleanUrl".longHashCode(),
					title = title,
					altTitles = emptySet(),
					url = cleanUrl,
					publicUrl = cleanUrl,
					rating = 0f,
					contentRating = null,
					coverUrl = "",
					tags = emptySet(),
					state = null,
					authors = emptySet(),
					largeCoverUrl = null,
					description = null,
					chapters = null,
					source = source,
				)
			)
		}
		return result
	}

	private fun parseNovelsFromDoc(doc: Document): List<Manga> {
		val items = doc.select(".search-lists .novel__item, .novel__item")
		return items.mapNotNull { element ->
			val titleEl = element.selectFirst(".post-title h2 a, .post-title a") ?: return@mapNotNull null
			val title = titleEl.text().trim()
			if (title.isEmpty()) return@mapNotNull null

			val href = titleEl.absUrl("href").ifEmpty {
				val rel = titleEl.attr("href")
				if (rel.startsWith("/")) "$baseUrl$rel" else "$baseUrl/$rel"
			}

			val coverEl = element.selectFirst(".novel__thumb img, .novel__thumb_item img, img")
			val coverUrl = coverEl?.absUrl("src")?.ifEmpty { null }
				?: coverEl?.attr("src")?.let { if (it.startsWith("/")) "$baseUrl$it" else "$baseUrl/$it" }
				?: ""

			val desc = element.selectFirst(".novel-excerpt")?.text()?.trim()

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

	public override suspend fun getDetailsImpl(manga: Manga): Manga {
		val doc = fetchDocument(manga.url)

		val title = doc.selectFirst(".post-title h1, h1")?.text()?.trim()?.ifEmpty { null } ?: manga.title

		val coverEl = doc.selectFirst(".summary_image img, .novel-thumb img")
		val cover = coverEl?.absUrl("src")?.ifEmpty { null }
			?: coverEl?.attr("src")?.let { if (it.startsWith("/")) "$baseUrl$it" else "$baseUrl/$it" }
			?: manga.coverUrl

		val authors = doc.select(".author-content a").mapNotNull {
			val name = it.text().trim()
			if (name.isNotEmpty()) name else null
		}.toSet().ifEmpty { manga.authors }

		val genres = doc.select(".genres-content a, a[href*='/novel-genre/']").mapNotNull {
			val name = it.text().trim()
			if (name.isNotEmpty()) MangaTag(name, name, source) else null
		}.toSet()

		val tagsList = doc.select(".tags-content a, a[href*='/novel-tag/']").mapNotNull {
			val name = it.text().trim()
			if (name.isNotEmpty()) MangaTag(name, name, source) else null
		}.toSet()

		val allTags = (genres + tagsList).ifEmpty { manga.tags }

		val statusEl = doc.select(".post-content_item").find {
			it.selectFirst("h5")?.text()?.contains("Status", ignoreCase = true) == true
		}
		val statusText = statusEl?.selectFirst(".summary-content")?.text().orEmpty()
		val state = when {
			statusText.contains("completed", ignoreCase = true) || statusText.contains("full", ignoreCase = true) ->
				MangaState.FINISHED
			statusText.contains("ongoing", ignoreCase = true) ->
				MangaState.ONGOING
			else -> manga.state
		}

		val desc = doc.selectFirst(".summary__content, .description-summary")?.text()?.trim() ?: manga.description
		val rating = doc.selectFirst("#averagerate")?.text()?.toFloatOrNull() ?: manga.rating

		val chapters = loadAllChapters(manga.url)

		return manga.copy(
			title = title,
			description = desc,
			coverUrl = cover,
			largeCoverUrl = cover,
			authors = authors,
			tags = allTags,
			state = state,
			rating = rating,
			chapters = chapters,
		)
	}

	private suspend fun loadAllChapters(novelUrl: String): List<MangaChapter> {
		val cleanUrl = novelUrl.trimEnd('/')
		val firstPageUrl = "$cleanUrl/ajax/chapters/?t=1"

		val firstHtml = runCatchingCancellable {
			postEmpty(firstPageUrl, novelUrl)
		}.getOrNull().orEmpty()

		if (firstHtml.isEmpty()) {
			return emptyList()
		}

		val firstFragment = Jsoup.parseBodyFragment(firstHtml, baseUrl)
		val allRawChapters = parseChapterRows(firstFragment).toMutableList()

		// Check pagination: <span class="page page-2"><a href="/?t=2" data-page="2">2</a></span>
		val pageLinks = firstFragment.select(".pagination span.page a[data-page]")
		val totalPages = pageLinks.mapNotNull { it.attr("data-page").toIntOrNull() }.maxOrNull() ?: 1

		if (totalPages > 1) {
			val semaphore = Semaphore(MAX_PARALLELISM)
			val remainingPages = (2..totalPages.coerceAtMost(MAX_CHAPTER_PAGES)).toList()
			val additionalPages = coroutineScope {
				remainingPages.map { pageNum ->
					async(Dispatchers.IO) {
						semaphore.withPermit {
							runCatchingCancellable {
								val pageUrl = "$cleanUrl/ajax/chapters/?t=$pageNum"
								val html = postEmpty(pageUrl, novelUrl)
								val frag = Jsoup.parseBodyFragment(html, baseUrl)
								pageNum to parseChapterRows(frag)
							}.getOrNull()
						}
					}
				}.awaitAll().filterNotNull()
			}

			additionalPages.sortedBy { it.first }.forEach { (_, chapters) ->
				allRawChapters.addAll(chapters)
			}
		}

		// KatNovels serves chapters newest-first (descending). Reverse to ascending (1..N).
		val reversed = allRawChapters.reversed()
		return reversed.mapIndexed { index, raw ->
			MangaChapter(
				id = "${source.name}_${raw.url}".longHashCode(),
				title = raw.title,
				number = (index + 1).toFloat(),
				volume = 0,
				url = raw.url,
				uploadDate = 0L,
				source = source,
				scanlator = if (raw.isLocked) "Locked (Coins Required)" else null,
				branch = null,
			)
		}
	}

	private fun parseChapterRows(fragment: Document): List<RawChapter> {
		val items = fragment.select("li.wp-novel-chapter")
		return items.mapNotNull { li ->
			val linkEl = li.selectFirst("a[href]") ?: return@mapNotNull null
			val rawTitle = linkEl.text().trim()
			if (rawTitle.isEmpty()) return@mapNotNull null

			val href = linkEl.absUrl("href").ifEmpty {
				val rel = linkEl.attr("href")
				if (rel.startsWith("/")) "$baseUrl$rel" else "$baseUrl/$rel"
			}

			val isLocked = li.hasClass("premium-block") || li.selectFirst(".coin")?.text()?.contains("free", ignoreCase = true) != true

			RawChapter(
				title = rawTitle,
				url = href,
				isLocked = isLocked,
			)
		}
	}

	public override suspend fun getPagesImpl(chapter: MangaChapter): List<MangaPage> {
		val doc = fetchDocument(chapter.url)
		val article = doc.selectFirst("article#cr-reading-content, #cr-reading-content, article.cr-content-area")
			?: doc.selectFirst(".reading-content")
			?: doc.body()

		val isBlocked = article.selectFirst(".content-blocked, .premium-block") != null

		article.select("script, style, iframe, .kts-wrap, .cr-bottom-nav, .cr-chapter-header, #novel-reading-nav-head, input, .action-icon, .content-blocked").remove()

		val contentHtml = if (isBlocked && article.select("p").isEmpty()) {
			"<div class=\"reading-content\"><p><em>[Locked Chapter - This chapter requires coins on KatNovels to unlock.]</em></p></div>"
		} else {
			// Remove empty NBSP paragraphs
			article.select("p").filter {
				it.text().replace("\u00a0", "").trim().isEmpty()
			}.forEach { it.remove() }
			article.html()
		}

		return listOf(
			MangaPage(
				id = chapter.id,
				url = contentHtml,
				preview = null,
				source = source,
			)
		)
	}

	private suspend fun postEmpty(url: String, referer: String): String = withContext(Dispatchers.IO) {
		val emptyBody = FormBody.Builder().build()
		val request = Request.Builder()
			.url(url)
			.tag(MangaSource::class.java, source)
			.post(emptyBody)
			.header("User-Agent", DEFAULT_USER_AGENT)
			.header("Accept", "*/*")
			.header("X-Requested-With", "XMLHttpRequest")
			.header("Referer", referer)
			.build()

		httpClient.newCall(request).execute().use { response ->
			if (!response.isSuccessful) {
				throw RuntimeException("HTTP error ${response.code} posting to $url")
			}
			response.body?.string().orEmpty()
		}
	}

	private suspend fun postForm(
		url: String,
		formParams: Map<String, String>,
		referer: String?,
	): String = withContext(Dispatchers.IO) {
		val formBuilder = FormBody.Builder()
		for ((k, v) in formParams) {
			formBuilder.add(k, v)
		}
		val requestBuilder = Request.Builder()
			.url(url)
			.tag(MangaSource::class.java, source)
			.post(formBuilder.build())
			.header("User-Agent", DEFAULT_USER_AGENT)
			.header("Accept", "application/json, text/javascript, */*; q=0.01")
			.header("X-Requested-With", "XMLHttpRequest")

		if (referer != null) {
			requestBuilder.header("Referer", referer)
		}

		httpClient.newCall(requestBuilder.build()).execute().use { response ->
			if (!response.isSuccessful) {
				throw RuntimeException("HTTP error ${response.code} posting to $url")
			}
			response.body?.string().orEmpty()
		}
	}

	private data class RawChapter(
		val title: String,
		val url: String,
		val isLocked: Boolean,
	)

	companion object {
		private const val MAX_PARALLELISM = 4
		private const val MAX_CHAPTER_PAGES = 50
	}
}
