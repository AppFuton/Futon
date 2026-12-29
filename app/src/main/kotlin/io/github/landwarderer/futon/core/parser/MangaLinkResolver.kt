package io.github.landwarderer.futon.core.parser

import android.net.Uri
import coil3.request.CachePolicy
import dagger.Reusable
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.json.JSONObject
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.exception.NotFoundException
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaSource
import org.koitharu.kotatsu.parsers.model.ParserMangaSource
import org.koitharu.kotatsu.parsers.util.almostEquals
import org.koitharu.kotatsu.parsers.util.await
import org.koitharu.kotatsu.parsers.util.ifNullOrEmpty
import org.koitharu.kotatsu.parsers.util.levenshteinDistance
import org.koitharu.kotatsu.parsers.util.runCatchingCancellable
import io.github.landwarderer.futon.core.model.MangaSource
import io.github.landwarderer.futon.core.model.UnknownMangaSource
import io.github.landwarderer.futon.core.model.isNsfw
import io.github.landwarderer.futon.core.prefs.AppSettings
import io.github.landwarderer.futon.core.util.ext.isHttpUrl
import io.github.landwarderer.futon.core.util.ext.printStackTraceDebug
import io.github.landwarderer.futon.links.LinkCatalog
import io.github.landwarderer.futon.links.LinkSource
import io.github.landwarderer.futon.links.MangaUrl
import javax.inject.Inject

@Reusable
class MangaLinkResolver @Inject constructor(
	private val repositoryFactory: MangaRepository.Factory,
	private val dataRepository: MangaDataRepository,
	private val context: MangaLoaderContext,
    private val catalog: LinkCatalog,
    private val settings: AppSettings,
) {

	suspend fun resolve(uri: Uri): Manga {
		return if (uri.scheme == "futon" || uri.host == "futonapp.pages.dev" || uri.host == "futon.app") {
			resolveAppLink(uri)
		} else {
			resolveExternalLink(uri.toString())
		} ?: throw NotFoundException("Cannot resolve link", uri.toString())
	}

	private suspend fun resolveAppLink(uri: Uri): Manga? {
		require(uri.pathSegments.singleOrNull() == "manga" || (uri.scheme == "futon" && uri.host == "manga")) { "Invalid url" }
		uri.getQueryParameter("id")?.let { mangaId ->
			// short url
			return dataRepository.findMangaById(mangaId.toLong(), withChapters = false)
		}
		val sourceName = requireNotNull(uri.getQueryParameter("source")) { "Source is not specified" }
		val source = MangaSource(sourceName)
		require(source != UnknownMangaSource) { "Manga source $sourceName is not supported" }
		val repo = repositoryFactory.create(source)
		return repo.findExact(
			url = uri.getQueryParameter("url"),
			title = uri.getQueryParameter("name"),
		)
	}

    data class Destination(val manga: Manga, val chapter: MangaChapter?, val page: Int)

    suspend fun incoming(links: Sequence<String>): Destination? = resolveIncoming(links, shared = false)

    suspend fun shared(text: String): Destination? = resolveIncoming(MangaUrl.shared(text), shared = true)

    private suspend fun resolveIncoming(links: Sequence<String>, shared: Boolean): Destination? {
        if (!shared && !settings.handleLinks) return null
        val rows = if (shared) catalog.inventory else catalog.current()
        for (raw in links) {
            val host = raw.toHttpUrlOrNull()?.host ?: continue
            val matches = rows.filter { it.matches(host) }
            if (!shared && matches.isEmpty()) continue
            val group = matches.firstOrNull()?.group.orEmpty()
            val target = MangaUrl.parse(raw, group) ?: continue
            if (shared && group.isEmpty()) {
                // The running parser bundle may support domains absent from the installed manifest.
                resolveSharedTitle(target, matches)?.let { return Destination(it, null, 0) }
                continue
            }
            val title = if (target.chapter == null) target else runCatchingCancellable {
                chapterParent(target)
            }.onFailure { it.printStackTraceDebug() }.getOrNull() ?: continue
            val stored = dataRepository.findMangaByPublicUrl(title.url.toString())
            val useBundle = group.isEmpty() && catalog.isUnique(host)
            for (candidate in candidates(matches, title, stored)) {
                val source = candidate.source
                if (settings.isNsfwContentDisabled && source.isNsfw()) continue
                val cached = stored?.takeIf { it.source.name == source.name }
                val manga = runCatchingCancellable {
                    when {
                        cached != null && target.chapter == null -> cached
                        // Only delegate when the bundle cannot choose another language or a hidden source.
                        useBundle -> context.resolveLink(title.url)
                        else -> {
                            val seed = cached ?: getSeedManga(source, title.key, null)
                                .copy(publicUrl = title.url.toString())
                            repositoryFactory.create(source).getDetails(seed)
                        }
                    }
                }.onFailure { it.printStackTraceDebug() }.getOrNull() ?: continue
                if (manga.source.name != source.name || manga.title.isBlank()) continue
                if (settings.isNsfwContentDisabled && manga.isNsfw()) continue
                if (!shared && !settings.handleLinks) return null
                val chapter = target.chapter?.let { id -> manga.chapters?.find { it.url == id } }
                return Destination(manga, chapter, target.page)
            }
        }
        return null
    }

    private suspend fun resolveSharedTitle(target: MangaUrl, matches: List<LinkSource>): Manga? {
        if (settings.isNsfwContentDisabled && matches.isNotEmpty() && matches.all { it.source.isNsfw() }) return null
        val cached = dataRepository.findMangaByPublicUrl(target.url.toString())
            ?.takeIf { manga -> matches.any { it.source.name == manga.source.name } }
        val manga = cached ?: runCatchingCancellable {
            context.resolveLink(target.url)
        }.onFailure { it.printStackTraceDebug() }.getOrNull() ?: return null
        val source = manga.source as? ParserMangaSource ?: return null
        if (source.isBroken || manga.title.isBlank() || (settings.isNsfwContentDisabled && manga.isNsfw())) return null
        return manga
    }

    private fun candidates(matches: List<LinkSource>, title: MangaUrl, stored: Manga?): List<LinkSource> {
        val sources = matches.distinctBy { it.source.name }
        val url = title.url
        if (matches.first().group == "Webtoons") {
            // Series IDs can overlap across languages. Do not try another language on failure.
            return sources.filter { it.webtoonsLanguage() == url.pathSegments.first() }
                .sortedByDescending { it.enabled }
                .take(MAX_SHARED_SOURCES)
        }
        if (sources.size == 1) return sources
        val language = sequenceOf(
            url.pathSegments.first(), url.queryParameter("lang"), url.queryParameter("language"),
            url.queryParameter("locale"), url.queryParameter("hl"),
        ).filterNotNull().map { it.languageCode() }.firstOrNull { hint ->
            hint.isNotEmpty() && sources.any { it.source.locale.languageCode() == hint }
        }

        // A disabled source is still usable. Never exhaust every language variant of a shared site.
        return sources.filter { language == null || it.source.locale.languageCode() == language }
            .sortedWith(
                compareByDescending<LinkSource> { it.source.name == stored?.source?.name }
                    .thenByDescending { it.enabled },
            )
            .take(MAX_SHARED_SOURCES)
    }

    private fun String.languageCode() = substringBefore('-').substringBefore('_').lowercase()

    private fun LinkSource.webtoonsLanguage() = when (val locale = source.locale) {
        "zh" -> "zh-hant"
        "in" -> "id"
        else -> locale
    }

    private suspend fun chapterParent(target: MangaUrl): MangaUrl? {
        val request = Request.Builder().url("https://api.mangadex.org/chapter/${target.chapter}").build()
        return context.httpClient.newCall(request).await().use { response ->
            if (!response.isSuccessful) return@use null
            val data = JSONObject(response.body.string()).getJSONObject("data")
            if (data.optString("id") != target.chapter) return@use null
            val relations = data.getJSONArray("relationships")
            for (index in 0 until relations.length()) {
                val relation = relations.getJSONObject(index)
                if (relation.optString("type") == "manga") {
                    return@use MangaUrl.parse("https://mangadex.org/title/${relation.getString("id")}", "MangaDex")
                }
            }
            null
        }
    }

	private suspend fun resolveExternalLink(uri: String): Manga? {
		dataRepository.findMangaByPublicUrl(uri)?.let {
			return it
		}
		return uri.toHttpUrlOrNull()?.let { context.resolveLink(it) }
	}

	private suspend fun MangaRepository.findExact(url: String?, title: String?): Manga? {
		if (!title.isNullOrEmpty()) {
			val list = getList(0, null, MangaListFilter(query = title))
			if (url != null) {
				list.find { it.url == url }?.let {
					return it
				}
			}
			list.minByOrNull { it.title.levenshteinDistance(title) }
				?.takeIf { it.title.almostEquals(title, 0.2f) }
				?.let { return it }
		}
		val seed = getDetailsNoCache(
			getSeedManga(source, url ?: return null, title),
		)
		return runCatchingCancellable {
			val seedTitle = seed.title.ifEmpty {
				seed.altTitle
			}.ifNullOrEmpty {
				seed.author
			} ?: return@runCatchingCancellable null
			val seedList = getList(0, null, MangaListFilter(query = seedTitle))
			seedList.first { x -> x.url == url }
		}.getOrThrow()
	}

	private suspend fun MangaRepository.getDetailsNoCache(manga: Manga): Manga = if (this is CachingMangaRepository) {
		getDetails(manga, CachePolicy.READ_ONLY)
	} else {
		getDetails(manga)
	}

	private fun getSeedManga(source: MangaSource, url: String, title: String?) = Manga(
		id = run {
			var h = 1125899906842597L
			source.name.forEach { c ->
				h = 31 * h + c.code
			}
			url.forEach { c ->
				h = 31 * h + c.code
			}
			h
		},
		title = title.orEmpty(),
		altTitle = null,
		url = url,
		publicUrl = "",
		rating = 0.0f,
		isNsfw = source.isNsfw(),
		coverUrl = "",
		tags = emptySet(),
		state = null,
		author = null,
		largeCoverUrl = null,
		description = null,
		chapters = null,
		source = source,
	)

	companion object {
        private const val MAX_SHARED_SOURCES = 2

		fun isValidLink(str: String): Boolean {
			return str.isHttpUrl() || str.startsWith("futon://", ignoreCase = true)
		}
	}
}
