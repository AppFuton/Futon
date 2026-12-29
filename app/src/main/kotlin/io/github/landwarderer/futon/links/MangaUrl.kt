package io.github.landwarderer.futon.links

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal data class MangaUrl(
    val url: HttpUrl,
    val key: String,
    val chapter: String? = null,
    val page: Int = 0,
) {
    companion object {
        private val uuid = Regex("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}", RegexOption.IGNORE_CASE)
        private val webUrl = Regex("""https?://[^\s<>"']+""", RegexOption.IGNORE_CASE)

        private val trackingKeys = setOf(
            "fbclid", "gclid", "dclid", "msclkid", "ttclid", "twclid", "igshid", "mc_cid", "mc_eid",
        )

        // Keep the original encoding and order of functional parameters, including duplicate keys.
        private fun HttpUrl.cleanQuery(): String? = encodedQuery?.split('&')
            ?.filterIndexed { index, _ ->
                val key = queryParameterName(index).lowercase()
                !key.startsWith("utm_") && key !in trackingKeys
            }?.joinToString("&")?.ifEmpty { null }

        fun shared(text: String) = webUrl.findAll(text.take(32768)).take(16)
            .map { it.value.trimEnd('.', ',', ';', '!', ')', ']', '}') }.distinct()

        fun parse(raw: String, group: String): MangaUrl? {
            val link = raw.toHttpUrlOrNull() ?: return null
            if (link.username.isNotEmpty() || link.password.isNotEmpty() ||
                link.port != HttpUrl.defaultPort(link.scheme)
            ) return null
            val path = link.pathSegments.dropLastWhile { it.isEmpty() }
            if (path.isEmpty()) return null
            val builder = link.newBuilder().fragment(null)
            return when (group) {
                "MangaDex" -> {
                    val id = path.getOrNull(1)?.lowercase() ?: return null
                    if (!uuid.matches(id) || path.size > 3) return null
                    val base = builder.scheme("https").port(443).host(link.host.removePrefix("www.")).query(null)
                    when (path.first()) {
                        "title" -> MangaUrl(base.encodedPath("/title/$id").build(), id)
                        "chapter" -> {
                            val position = path.getOrNull(2) ?: link.queryParameter("page") ?: "1"
                            val page = position.toIntOrNull()?.takeIf { it > 0 } ?: return null
                            MangaUrl(base.encodedPath("/chapter/$id").build(), id, id, page - 1)
                        }
                        else -> null
                    }
                }
                "Webtoons" -> {
                    if (path.any { it.isBlank() }) return null
                    when (path.last()) {
                        "list" -> if (path.size != 4) return null
                        "viewer" -> if (path.size !in 4..5) return null
                        else -> return null
                    }
                    val id = link.queryParameter("title_no")?.toLongOrNull()?.takeIf { it > 0 } ?: return null
                    val series = builder.encodedPath("/" + link.encodedPathSegments.take(3).joinToString("/") + "/list")
                        .query(null).addQueryParameter("title_no", id.toString()).build()
                    MangaUrl(series, id.toString())
                }
                "ComicK" -> {
                    val slug = path.getOrNull(1) ?: return null
                    if (path.first() != "comic" || !slug.matches(Regex("[a-zA-Z0-9_-]+"))) return null
                    MangaUrl(builder.encodedPath("/comic/$slug").query(null).build(), slug)
                }
                else -> {
                    val query = link.cleanQuery()
                    MangaUrl(builder.encodedQuery(query).build(), link.encodedPath + (query?.let { "?$it" } ?: ""))
                }
            }
        }
    }
}
