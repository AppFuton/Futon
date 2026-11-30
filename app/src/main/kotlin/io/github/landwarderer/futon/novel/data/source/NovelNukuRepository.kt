package io.github.landwarderer.futon.novel.data.source

import io.github.landwarderer.futon.core.cache.MemoryContentCache
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaListFilterCapabilities
import org.koitharu.kotatsu.parsers.model.MangaPage
import org.koitharu.kotatsu.parsers.model.MangaState
import org.koitharu.kotatsu.parsers.model.MangaTag
import org.koitharu.kotatsu.parsers.model.SortOrder
import org.koitharu.kotatsu.parsers.util.longHashCode
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

class NovelNukuRepository(
	cache: MemoryContentCache,
	httpClient: OkHttpClient,
) : BaseNovelRepository(cache, httpClient, NovelParserSource.NOVELNUKU) {

	private val baseUrl = source.defaultUrl

	override val sortOrders: Set<SortOrder> = setOf(
		SortOrder.UPDATED,
		SortOrder.POPULARITY,
		SortOrder.NEWEST,
		SortOrder.ALPHABETICAL,
		SortOrder.RATING,
		SortOrder.RELEVANCE,
	)

	override var defaultSortOrder: SortOrder = SortOrder.UPDATED

	override val filterCapabilities: MangaListFilterCapabilities = MangaListFilterCapabilities(
		isSearchSupported = true,
		isSearchWithFiltersSupported = true,
	)

	override suspend fun getList(offset: Int, order: SortOrder?, filter: MangaListFilter?): List<Manga> {
		val page = (offset / PAGE_SIZE) + 1
		val query = filter?.query?.trim().orEmpty()

		val url = if (query.isNotEmpty()) {
			val encoded = URLEncoder.encode(query, "UTF-8")
			if (page > 1) {
				"$baseUrl/page/$page/?s=$encoded"
			} else {
				"$baseUrl/?s=$encoded"
			}
		} else {
			val orderParam = when (order) {
				SortOrder.NEWEST -> "latest"
				SortOrder.POPULARITY -> "popular"
				SortOrder.ALPHABETICAL -> "title"
				SortOrder.RATING -> "rating"
				SortOrder.UPDATED -> "update"
				SortOrder.RELEVANCE, null -> ""
				else -> ""
			}

			val queryParams = mutableListOf<String>()
			if (page > 1) {
				queryParams.add("page=$page")
			}
			if (orderParam.isNotEmpty()) {
				queryParams.add("order=$orderParam")
			}

			val queryString = if (queryParams.isNotEmpty()) {
				"?" + queryParams.joinToString("&")
			} else {
				""
			}
			"$baseUrl/series/$queryString"
		}

		val doc = fetchDocument(url)
		return parseMangaList(doc)
	}

	private fun parseMangaList(doc: Document): List<Manga> {
		val elements = doc.select("article.maindet, .listupd article")
		return elements.mapNotNull { element ->
			val titleEl = element.selectFirst("h2[itemprop=headline] a, h2 a, a.tip") ?: return@mapNotNull null
			val title = titleEl.attr("title").ifEmpty { titleEl.text().trim() }
			if (title.isEmpty()) return@mapNotNull null

			val href = titleEl.absUrl("href").ifEmpty {
				val rel = titleEl.attr("href")
				if (rel.startsWith("/")) "$baseUrl$rel" else "$baseUrl/$rel"
			}

			val coverEl = element.selectFirst(".mdthumb img, img.ts-post-image, img")
			val coverUrl = cleanCoverUrl(coverEl)

			val excerpt = element.selectFirst(".contexcerpt p, .contexcerpt")?.text()?.trim()

			val tags = element.select(".mdgenre a, a[href*='/genre/']").mapNotNull {
				val tagText = it.text().removePrefix("#").trim()
				if (tagText.isNotEmpty()) MangaTag(tagText, tagText, source) else null
			}.toSet()

			Manga(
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
				description = excerpt,
				chapters = null,
				source = source,
			)
		}
	}

	public override suspend fun getDetailsImpl(manga: Manga): Manga {
		val doc = fetchDocument(manga.url)

		val title = doc.selectFirst("h1.entry-title[itemprop=name], h1.entry-title, h1")
			?.text()?.trim()?.ifEmpty { null } ?: manga.title

		val coverEl = doc.selectFirst(".sertothumb img, .thumb img, img.ts-post-image")
		val cover = cleanCoverUrl(coverEl).ifEmpty { manga.coverUrl }

		val altTitleText = doc.selectFirst("span.alter, .alter")?.text()?.trim().orEmpty()
		val altTitles = if (altTitleText.isNotEmpty()) {
			setOf(altTitleText)
		} else {
			manga.altTitles
		}

		val descParas = doc.select(".sersys.entry-content[itemprop=description] p, .entry-content[itemprop=description] p, .sersys p")
		val description = descParas.map { it.text().trim() }
			.filter { it.isNotEmpty() }
			.joinToString("\n\n")
			.ifEmpty { manga.description }

		val authorList = mutableSetOf<String>()
		var nativeLanguage: String? = null

		for (serl in doc.select(".serl")) {
			val name = serl.selectFirst(".sername")?.text()?.trim().orEmpty()
			when {
				name.contains("Author", ignoreCase = true) -> {
					val links = serl.select(".serval a").map { it.text().trim() }.filter { it.isNotEmpty() }
					if (links.isNotEmpty()) {
						authorList.addAll(links)
					} else {
						val text = serl.selectFirst(".serval")?.text()?.trim().orEmpty()
						if (text.isNotEmpty()) authorList.add(text)
					}
				}
				name.contains("Native Language", ignoreCase = true) -> {
					nativeLanguage = serl.selectFirst(".serval")?.text()?.trim()
				}
			}
		}

		val statusText = doc.selectFirst(".sertostat")?.text()?.trim()?.lowercase().orEmpty()
		val state = when {
			statusText.contains("completed") -> MangaState.FINISHED
			statusText.contains("ongoing") -> MangaState.ONGOING
			statusText.contains("hiatus") -> MangaState.PAUSED
			else -> manga.state
		}

		val tags = doc.select(".sertogenre a[rel=tag], .sertogenre a, a[href*='/genre/']").mapNotNull {
			val text = it.text().removePrefix("#").trim()
			if (text.isNotEmpty()) MangaTag(text, text, source) else null
		}.toMutableSet()

		if (!nativeLanguage.isNullOrBlank()) {
			tags.add(MangaTag(nativeLanguage, nativeLanguage, source))
		}

		val chapters = loadAllChapters(doc)

		return manga.copy(
			title = title,
			altTitles = altTitles,
			description = description,
			coverUrl = cover,
			largeCoverUrl = cover,
			authors = authorList.ifEmpty { manga.authors },
			tags = tags.ifEmpty { manga.tags },
			state = state,
			chapters = chapters,
		)
	}

	private fun loadAllChapters(doc: Document): List<MangaChapter> {
		val chapterElements = doc.select(".eplister.eplisterfull ul li, .eplister ul li, #chapterlist li")
		if (chapterElements.isEmpty()) return emptyList()

		// NovelNuku embeds chapters in descending order (newest first).
		// We reverse them to provide chronological order (Ch 1 -> Ch N).
		val reversedElements = chapterElements.reversed()

		val chapterNumberRegex = Regex(
			"""(?:Vol\.?\s*\d+\s+)?(?:Ch(?:apter)?\.?|Ep(?:isode)?\.?|#\s*)(\d+(?:\.\d+)?)""",
			RegexOption.IGNORE_CASE,
		)
		val fallbackNumberRegex = Regex("""(\d+(?:\.\d+)?)""")
		val dateFormat = SimpleDateFormat("MMMM d, yyyy", Locale.US).apply {
			timeZone = TimeZone.getTimeZone("UTC")
		}

		return reversedElements.mapIndexedNotNull { index, li ->
			val a = li.selectFirst("a") ?: return@mapIndexedNotNull null
			val chapUrl = a.absUrl("href").ifEmpty {
				val rel = a.attr("href")
				if (rel.startsWith("/")) "$baseUrl$rel" else "$baseUrl/$rel"
			}
			if (chapUrl.isEmpty() || chapUrl.startsWith("#")) return@mapIndexedNotNull null

			val numText = li.selectFirst(".epl-num")?.text()?.trim().orEmpty()
			val titleText = li.selectFirst(".epl-title")?.text()?.trim().orEmpty()

			val fullTitle = buildString {
				if (numText.isNotEmpty()) append(numText)
				if (titleText.isNotEmpty()) {
					if (isNotEmpty()) append(" - ")
					append(titleText)
				}
			}.ifEmpty {
				a.text().trim().ifEmpty { "Chapter ${index + 1}" }
			}

			val number = chapterNumberRegex.find(numText)?.groupValues?.get(1)?.toFloatOrNull()
				?: fallbackNumberRegex.find(numText)?.groupValues?.get(1)?.toFloatOrNull()
				?: (index + 1).toFloat()

			val dateText = li.selectFirst(".epl-date")?.text()?.trim().orEmpty()
			val uploadDate = if (dateText.isNotEmpty()) {
				try {
					dateFormat.parse(dateText)?.time ?: 0L
				} catch (e: Exception) {
					0L
				}
			} else {
				0L
			}

			MangaChapter(
				id = "${source.name}_$chapUrl".longHashCode(),
				title = fullTitle,
				number = number,
				volume = 0,
				url = chapUrl,
				uploadDate = uploadDate,
				source = source,
				scanlator = null,
				branch = null,
			)
		}
	}

	public override suspend fun getPagesImpl(chapter: MangaChapter): List<MangaPage> {
		val doc = fetchDocument(chapter.url)
		val contentEl = doc.selectFirst(".epcontent.entry-content[itemprop=text], .epcontent.entry-content, .epcontent")
			?: doc.body()

		// Remove unwanted UI elements, navigation, scripts, and ads
		contentEl.select(
			"script, style, iframe, noscript, " +
			".bottomnav, .naveps, .centernav, .navimedia, .optread, .epheader, " +
			"a[rel=prev], a[rel=next], " +
			".ts-breadcrumb, .comments-area, #comments, .code-block, " +
			".ads, [class*='advertisement'], .announ, [id^='bg-ssp']",
		).remove()

		val contentHtml = contentEl.html().trim()

		return listOf(
			MangaPage(
				id = chapter.id,
				url = contentHtml,
				preview = null,
				source = source,
			),
		)
	}

	private fun cleanCoverUrl(coverEl: Element?): String {
		if (coverEl == null) return ""
		val rawUrl = coverEl.absUrl("data-src").ifEmpty {
			coverEl.absUrl("src").ifEmpty {
				coverEl.attr("data-src").ifEmpty {
					coverEl.attr("src")
				}
			}
		}.trim()

		if (rawUrl.isEmpty() || rawUrl.startsWith("data:")) {
			val noscriptImg = coverEl.parent()?.selectFirst("noscript img")
			val noscriptUrl = noscriptImg?.absUrl("src")?.ifEmpty { noscriptImg.attr("src") }.orEmpty().trim()
			if (noscriptUrl.isNotEmpty() && !noscriptUrl.startsWith("data:")) {
				return stripPhotonResize(noscriptUrl)
			}
			return ""
		}

		val resolvedUrl = if (rawUrl.startsWith("/")) "$baseUrl$rawUrl" else rawUrl
		return stripPhotonResize(resolvedUrl)
	}

	private fun stripPhotonResize(url: String): String {
		// Strip Jetpack Photon CDN proxy: https://i[0-9].wp.com/novelnuku.com/... -> https://novelnuku.com/...
		val unproxied = url.replace(Regex("""^https?://i[0-9]\.wp\.com/"""), "https://")
		// Strip resizing query parameters like ?resize=151,215
		return unproxied.substringBefore("?")
	}

	companion object {
		private const val PAGE_SIZE = 30
	}
}
