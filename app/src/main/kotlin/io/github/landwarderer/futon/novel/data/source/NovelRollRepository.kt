package io.github.landwarderer.futon.novel.data.source

import io.github.landwarderer.futon.core.cache.MemoryContentCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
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
import java.time.Instant
import java.time.format.DateTimeFormatter

class NovelRollRepository(
	cache: MemoryContentCache,
	httpClient: OkHttpClient,
) : BaseNovelRepository(cache, httpClient, NovelParserSource.NOVELROLL) {

	private val baseUrl = source.defaultUrl

	override val sortOrders: Set<SortOrder> = setOf(
		SortOrder.POPULARITY,
		SortOrder.RATING,
		SortOrder.UPDATED,
		SortOrder.NEWEST,
		SortOrder.ALPHABETICAL,
	)

	override var defaultSortOrder: SortOrder = SortOrder.POPULARITY

	override suspend fun getList(offset: Int, order: SortOrder?, filter: MangaListFilter?): List<Manga> {
		val page = (offset / PAGE_SIZE) + 1
		val query = filter?.query?.trim().orEmpty()
		val genreTag = filter?.tags?.firstOrNull()?.key?.trim().orEmpty()

		val url = when {
			query.isNotEmpty() -> {
				val encoded = URLEncoder.encode(query, "UTF-8")
				if (page > 1) {
					"$baseUrl/book?q=$encoded&page=$page"
				} else {
					"$baseUrl/book?q=$encoded"
				}
			}
			genreTag.isNotEmpty() -> {
				val sortKey = mapSortOrder(order)
				val sortParam = if (sortKey.isNotEmpty()) "&sort=$sortKey&dir=desc" else ""
				if (page > 1) {
					"$baseUrl/genre/$genreTag?page=$page$sortParam"
				} else {
					"$baseUrl/genre/$genreTag?$sortParam".removeSuffix("?")
				}
			}
			else -> {
				val sortKey = mapSortOrder(order)
				val dir = if (order == SortOrder.ALPHABETICAL) "asc" else "desc"
				val queryParams = buildList {
					if (sortKey.isNotEmpty()) add("sort=$sortKey")
					add("dir=$dir")
					if (page > 1) add("page=$page")
				}.joinToString("&")
				"$baseUrl/book?$queryParams"
			}
		}

		val doc = fetchDocument(url)
		val items = doc.select("section.flex.relative.flex-col, div.card").ifEmpty {
			doc.select("a[data-card-link-type='poster']").mapNotNull { it.parent() }
		}

		return items.mapNotNull { element ->
			parseMangaCard(element)
		}
	}

	public override suspend fun getDetailsImpl(manga: Manga): Manga {
		val doc = fetchDocument(manga.url)

		val title = doc.selectFirst("h1")?.text()?.trim()
			?.ifEmpty { null } ?: manga.title

		val coverEl = doc.selectFirst("img[src*='posters'], img[alt*='cover']")
		val coverUrl = coverEl?.absUrl("src")?.ifEmpty { null }
			?: coverEl?.attr("src")?.ifEmpty { null }
			?: manga.coverUrl

		val statusBadge = doc.select("div.flex:has(span:contains(Publication status)) span.badge").firstOrNull()
			?: doc.select("span.badge:contains(Ongoing), span.badge:contains(Finished)").firstOrNull()
		val statusText = statusBadge?.text().orEmpty().lowercase()
		val state = when {
			statusText.contains("finished") || statusText.contains("completed") -> MangaState.FINISHED
			statusText.contains("ongoing") -> MangaState.ONGOING
			else -> manga.state
		}

		val tags = doc.select("a.badge.badge-secondary[href^='/genre/'], a[href^='/genre/']").mapNotNull {
			val tagTitle = it.text().trim()
			val tagKey = it.attr("href").removePrefix("/genre/").trim()
			if (tagTitle.isNotEmpty()) {
				MangaTag(
					title = tagTitle,
					key = tagKey.ifEmpty { tagTitle.lowercase() },
					source = source,
				)
			} else {
				null
			}
		}.toSet().ifEmpty { manga.tags }

		val descEl = doc.selectFirst("div[wire:name] p, div.prose p, div.prose") ?: doc.select("p").firstOrNull { it.text().trim().length > 15 }
		val description = descEl?.text()?.trim()?.ifEmpty { null } ?: manga.description

		val chapters = loadAllChapters(manga.url, doc)

		return manga.copy(
			title = title,
			description = description,
			coverUrl = coverUrl,
			largeCoverUrl = coverUrl,
			authors = emptySet(),
			tags = tags,
			state = state,
			chapters = chapters,
		)
	}

	private suspend fun loadAllChapters(novelUrl: String, initialDoc: Document): List<MangaChapter> {
		val tocUrl = if (novelUrl.contains("?")) "$novelUrl&toc" else "$novelUrl?toc"
		val firstDoc = fetchDocument(tocUrl)

		val chapterRows = parseChapterRows(firstDoc).toMutableList()
		val totalPages = parseTotalTocPages(firstDoc)

		if (totalPages > 1) {
			val semaphore = Semaphore(MAX_PARALLELISM)
			val remainingPages = (2..totalPages.coerceAtMost(MAX_TOC_PAGES)).toList()
			val additionalPages = coroutineScope {
				remainingPages.map { pageNum ->
					async(Dispatchers.IO) {
						semaphore.withPermit {
							runCatchingCancellable {
								val pageUrl = "$novelUrl?toc&page=$pageNum"
								val pageDoc = fetchDocument(pageUrl)
								pageNum to parseChapterRows(pageDoc)
							}.getOrNull()
						}
					}
				}.mapNotNull { it.await() }
			}

			additionalPages.sortedBy { it.first }.forEach { (_, rows) ->
				chapterRows.addAll(rows)
			}
		}

		// NovelRoll presents chapters in descending order (latest first). Reverse to ascending.
		chapterRows.reverse()

		return chapterRows.mapIndexed { index, raw ->
			MangaChapter(
				id = "${source.name}_${raw.url}".longHashCode(),
				title = raw.title,
				number = (index + 1).toFloat(),
				volume = 0,
				url = raw.url,
				uploadDate = raw.timestamp,
				source = source,
				scanlator = null,
				branch = null,
			)
		}
	}

	public override suspend fun getPagesImpl(chapter: MangaChapter): List<MangaPage> {
		val doc = fetchDocument(chapter.url)
		val article = doc.selectFirst("article.prose, article.chapter-section, article") ?: doc.body()

		// Remove non-reading elements, interactive buttons, audio TTS controls, modals, and navbars
		article.select(
			".not-prose, script, style, iframe, button, dialog, form, .end-of-chapter, " +
				".comments-widget, #top-navbar, .navbar, .alert",
		).remove()

		val contentHtml = article.html()

		return listOf(
			MangaPage(
				id = chapter.id,
				url = contentHtml,
				preview = null,
				source = source,
			),
		)
	}

	private fun parseMangaCard(element: Element): Manga? {
		val titleEl = element.selectFirst("a[data-card-link-type='title']")
			?: element.selectFirst("h3 a, a[title]")
			?: return null

		val title = titleEl.attr("title").ifEmpty { titleEl.text().trim() }
		if (title.isEmpty()) return null

		val href = titleEl.absUrl("href").ifEmpty {
			val rel = titleEl.attr("href")
			if (rel.startsWith("/")) "$baseUrl$rel" else "$baseUrl/$rel"
		}

		val posterEl = element.selectFirst("a[data-card-link-type='poster'] img, img")
		val coverUrl = posterEl?.absUrl("src")?.ifEmpty { null }
			?: posterEl?.attr("src")?.ifEmpty { null }
			?: posterEl?.absUrl("data-src")?.ifEmpty { null }
			?: posterEl?.attr("data-src").orEmpty()

		val tags = element.select("a[href*='/genre/']").mapNotNull {
			val tagText = it.text().trim()
			val tagKey = it.attr("href").removePrefix("/genre/").trim()
			if (tagText.isNotEmpty()) {
				MangaTag(tagText, tagKey.ifEmpty { tagText.lowercase() }, source)
			} else {
				null
			}
		}.toSet()

		return Manga(
			id = "${source.name}_$href".longHashCode(),
			title = title,
			altTitles = emptySet(),
			url = href,
			publicUrl = href,
			rating = 0f,
			contentRating = null,
			coverUrl = coverUrl,
			tags = tags,
			state = null,
			authors = emptySet(),
			largeCoverUrl = coverUrl,
			description = null,
			chapters = null,
			source = source,
		)
	}

	private fun parseChapterRows(doc: Document): List<RawChapter> {
		val rows = doc.select("ul#chapters_list li.list-row[data-chapter-slug], li.list-row[data-chapter-slug]").ifEmpty {
			doc.select("ul#chapters_list li a[href*='/chapter-']").mapNotNull { it.parent() }
		}

		return rows.mapNotNull { row ->
			val link = row.selectFirst("a[href*='/chapter-']") ?: return@mapNotNull null
			val title = link.selectFirst("span")?.text()?.trim()
				?: link.attr("title").ifEmpty { link.text().trim() }
			if (title.isEmpty()) return@mapNotNull null

			val href = link.absUrl("href").ifEmpty {
				val rel = link.attr("href")
				if (rel.startsWith("/")) "$baseUrl$rel" else "$baseUrl/$rel"
			}

			val timeStr = row.selectFirst("time[datetime]")?.attr("datetime")
			val timestamp = timeStr?.let { parseIsoDate(it) } ?: 0L

			RawChapter(title = title, url = href, timestamp = timestamp)
		}
	}

	private fun parseTotalTocPages(doc: Document): Int {
		val pageLinks = doc.select("nav[aria-label='Chapter pages'] a[href*='page=']")
		if (pageLinks.isEmpty()) return 1

		return pageLinks.mapNotNull {
			val href = it.attr("href")
			val match = PAGE_REGEX.find(href)
			match?.groupValues?.get(1)?.toIntOrNull()
		}.maxOrNull() ?: 1
	}

	private fun mapSortOrder(order: SortOrder?): String = when (order) {
		SortOrder.POPULARITY -> "views"
		SortOrder.RATING -> "rating"
		SortOrder.UPDATED -> "last_chapter_id"
		SortOrder.NEWEST -> "published_at"
		SortOrder.ALPHABETICAL -> "name"
		else -> "views"
	}

	private fun parseIsoDate(isoString: String): Long = runCatchingCancellable {
		val temporal = DateTimeFormatter.ISO_DATE_TIME.parse(isoString)
		Instant.from(temporal).toEpochMilli()
	}.getOrDefault(0L)

	private data class RawChapter(
		val title: String,
		val url: String,
		val timestamp: Long,
	)

	companion object {
		private const val PAGE_SIZE = 20
		private const val MAX_PARALLELISM = 4
		private const val MAX_TOC_PAGES = 30
		private val PAGE_REGEX = Regex("[?&]page=(\\d+)")
	}
}
