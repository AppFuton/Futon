package io.github.landwarderer.futon.novel.data.source

import io.github.landwarderer.futon.core.cache.MemoryContentCache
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
import java.net.URLEncoder

class LightNovelWorldRepository(
	cache: MemoryContentCache,
	httpClient: OkHttpClient,
) : BaseNovelRepository(cache, httpClient, NovelParserSource.LIGHTNOVELWORLD) {

	private val baseUrl = source.defaultUrl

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
				SortOrder.UPDATED -> "update"
				SortOrder.POPULARITY, SortOrder.RELEVANCE, null -> "popular"
				else -> "popular"
			}
			if (page > 1) {
				"$baseUrl/novel/?page=$page&order=$orderParam"
			} else {
				"$baseUrl/novel/?order=$orderParam"
			}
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
			val coverUrl = coverEl?.absUrl("data-src")?.ifEmpty { null }
				?: coverEl?.absUrl("src")?.ifEmpty { null }
				?: coverEl?.attr("data-src")?.ifEmpty { null }?.let { if (it.startsWith("/")) "$baseUrl$it" else "$baseUrl/$it" }
				?: coverEl?.attr("src")?.let { if (it.startsWith("/")) "$baseUrl$it" else "$baseUrl/$it" }
				.orEmpty()

			val excerpt = element.selectFirst(".contexcerpt p, .contexcerpt")?.text()?.trim()
				?.removePrefix("Synopsis")?.trim()

			val rating = element.selectFirst(".mdminf")?.text()
				?.replace(Regex("[^0-9.]"), "")
				?.toFloatOrNull() ?: 0f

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
				rating = rating,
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
		val cover = coverEl?.absUrl("data-src")?.ifEmpty { null }
			?: coverEl?.absUrl("src")?.ifEmpty { null }
			?: coverEl?.attr("data-src")?.ifEmpty { null }?.let { if (it.startsWith("/")) "$baseUrl$it" else "$baseUrl/$it" }
			?: coverEl?.attr("src")?.let { if (it.startsWith("/")) "$baseUrl$it" else "$baseUrl/$it" }
			?: manga.coverUrl

		val altTitles = doc.selectFirst(".alttitle, .alter")?.text()?.trim()
			?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet().orEmpty()

		val descParas = doc.select(".sersys.entry-content[itemprop=description] p, .entry-content[itemprop=description] p, .sersys p")
		val description = descParas.map { it.text().trim() }
			.filter { it.isNotEmpty() }
			.joinToString("\n\n")
			.ifEmpty { manga.description }

		val authorList = mutableSetOf<String>()
		val artistList = mutableSetOf<String>()
		var typeTag: String? = null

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
				name.contains("Artist", ignoreCase = true) -> {
					val links = serl.select(".serval a").map { it.text().trim() }.filter { it.isNotEmpty() }
					if (links.isNotEmpty()) {
						artistList.addAll(links)
					} else {
						val text = serl.selectFirst(".serval")?.text()?.trim().orEmpty()
						if (text.isNotEmpty()) artistList.add(text)
					}
				}
				name.contains("Type", ignoreCase = true) -> {
					typeTag = serl.selectFirst(".serval a, .serval")?.text()?.trim()
				}
			}
		}

		val statusText = doc.selectFirst(".sertostat")?.text()?.trim()?.lowercase().orEmpty()
		val state = when {
			statusText.contains("completed") -> MangaState.FINISHED
			statusText.contains("ongoing") -> MangaState.ONGOING
			statusText.contains("hiatus") -> MangaState.ABANDONED
			else -> manga.state
		}

		val tags = doc.select(".sertogenre a[rel=tag], .genxed a, a[href*='/genre/']").mapNotNull {
			val text = it.text().removePrefix("#").trim()
			if (text.isNotEmpty()) MangaTag(text, text, source) else null
		}.toMutableSet()
		if (!typeTag.isNullOrBlank()) {
			tags.add(MangaTag(typeTag, typeTag, source))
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
		val chapterElements = doc.select(".eplister ul li, .eplisterfull ul li, #chapterlist li")
		if (chapterElements.isEmpty()) return emptyList()

		// Themesia embeds chapters in descending order (newest first).
		// We reverse them to provide chronological order (Ch 1 -> Ch N).
		val reversedElements = chapterElements.reversed()

		val chapterNumberRegex = Regex("""(?:Vol\.?\s*\d+\s+)?(?:Ch(?:apter)?\.?\s*|#\s*)(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
		val fallbackNumberRegex = Regex("""(\d+(?:\.\d+)?)""")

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
				if (titleText.isNotEmpty() && titleText != "[ ... words ]" && !titleText.startsWith("[")) {
					if (isNotEmpty()) append(" - ")
					append(titleText)
				}
			}.ifEmpty {
				a.text().trim().ifEmpty { "Chapter ${index + 1}" }
			}

			val number = chapterNumberRegex.find(numText)?.groupValues?.get(1)?.toFloatOrNull()
				?: fallbackNumberRegex.find(numText)?.groupValues?.get(1)?.toFloatOrNull()
				?: (index + 1).toFloat()

			MangaChapter(
				id = "${source.name}_$chapUrl".longHashCode(),
				title = fullTitle,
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
		val doc = fetchDocument(chapter.url)
		val contentEl = doc.selectFirst(".epcontent.entry-content[itemprop=text], .epcontent.entry-content, .epcontent")
			?: doc.body()

		// Remove unwanted UI elements, navigation, scripts, and ads
		contentEl.select(
			"script, style, iframe, noscript, " +
			".bottomnav, .naveps, .centernav, .optread, .epheader, " +
			".ts-breadcrumb, .comments-area, #comments, .code-block, " +
			".ads, [class*='advertisement'], .announ, [id^='bg-ssp']"
		).remove()

		val contentHtml = contentEl.html().trim()

		return listOf(
			MangaPage(
				id = chapter.id,
				url = contentHtml,
				preview = null,
				source = source,
			)
		)
	}

	companion object {
		private const val PAGE_SIZE = 20
	}
}
