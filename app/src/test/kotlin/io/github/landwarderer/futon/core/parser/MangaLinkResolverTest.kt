package io.github.landwarderer.futon.core.parser

import android.net.Uri
import kotlinx.coroutines.test.runTest
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.Protocol
import okhttp3.ResponseBody.Companion.toResponseBody
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.junit.Assert.assertSame
import org.junit.Test
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaParser
import org.koitharu.kotatsu.parsers.ParsersBundle
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.config.MangaSourceConfig
import org.koitharu.kotatsu.parsers.exception.NotFoundException
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaSource
import org.koitharu.kotatsu.parsers.model.ParserMangaSource
import org.mockito.Mockito
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.koitharu.kotatsu.parsers.model.ContentType
import io.github.landwarderer.futon.core.model.UnknownMangaSource
import io.github.landwarderer.futon.core.prefs.AppSettings
import io.github.landwarderer.futon.links.LinkCatalog
import io.github.landwarderer.futon.links.LinkSource
import io.github.landwarderer.futon.links.activeBrowserAliases

class MangaLinkResolverTest {

	private class FakeLoaderContext(
		override val parsers: ParsersBundle,
        override val httpClient: OkHttpClient = Mockito.mock(OkHttpClient::class.java),
	) : MangaLoaderContext() {
		override val cookieJar: CookieJar = CookieJar.NO_COOKIES
		@Deprecated("Provide a base url")
		override suspend fun evaluateJs(script: String): String? = null
		override suspend fun evaluateJs(baseUrl: String, script: String, timeout: Long): String? = null
		override fun getConfig(source: MangaSource): MangaSourceConfig = Mockito.mock(MangaSourceConfig::class.java)
		override fun getDefaultUserAgent(): String = "TestAgent"
		override fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap): Response = response
		override fun createBitmap(width: Int, height: Int): Bitmap = Mockito.mock(Bitmap::class.java)
	}

	private fun dummyManga(url: String): Manga = Manga(
		id = 1L,
		title = "Test Manga",
		altTitles = emptySet(),
		url = url,
		publicUrl = url,
		rating = 0f,
		contentRating = null,
		coverUrl = null,
		tags = emptySet(),
		state = null,
		authors = emptySet(),
		source = UnknownMangaSource,
	)

	private fun mockUri(url: String, scheme: String = "https", host: String = "example.com"): Uri {
		val uri = Mockito.mock(Uri::class.java)
		Mockito.`when`(uri.scheme).thenReturn(scheme)
		Mockito.`when`(uri.host).thenReturn(host)
		Mockito.`when`(uri.toString()).thenReturn(url)
		return uri
	}

	@Test
	fun resolveDelegatesExternalUrlToParsersBundleWhenNotInDatabase() = runTest {
		val url = "https://example.com/manga/123"
		val expected = dummyManga(url)
		val bundle = object : ParsersBundle {
			override val apiVersion: Int = 1
			override val version: Long = 1L
			override val revision: String = "test"
			override val sources: List<ParserMangaSource> = emptyList()
			override fun findSource(name: String): ParserMangaSource? = null
			override fun newParser(source: ParserMangaSource, context: MangaLoaderContext): MangaParser =
				Mockito.mock(MangaParser::class.java)
			override suspend fun resolveLink(context: MangaLoaderContext, link: HttpUrl): Manga? {
				return if (link.toString() == url) expected else null
			}
		}
		val dataRepository = Mockito.mock(MangaDataRepository::class.java)
		Mockito.`when`(dataRepository.findMangaByPublicUrl(url)).thenReturn(null)
		val resolver = MangaLinkResolver(
			repositoryFactory = Mockito.mock(MangaRepository.Factory::class.java),
			dataRepository = dataRepository,
			context = FakeLoaderContext(bundle),
            catalog = Mockito.mock(LinkCatalog::class.java),
            settings = Mockito.mock(AppSettings::class.java),
		)

		val actual = resolver.resolve(mockUri(url))

		assertSame(expected, actual)
	}

	@Test(expected = NotFoundException::class)
	fun resolveThrowsNotFoundForInvalidExternalUrl() = runTest {
		val badUrl = "custom://not-http/123"
		val bundle = Mockito.mock(ParsersBundle::class.java)
		val dataRepository = Mockito.mock(MangaDataRepository::class.java)
		Mockito.`when`(dataRepository.findMangaByPublicUrl(badUrl)).thenReturn(null)
		val resolver = MangaLinkResolver(
			repositoryFactory = Mockito.mock(MangaRepository.Factory::class.java),
			dataRepository = dataRepository,
			context = FakeLoaderContext(bundle),
            catalog = Mockito.mock(LinkCatalog::class.java),
            settings = Mockito.mock(AppSettings::class.java),
		)

		resolver.resolve(mockUri(badUrl, scheme = "custom", host = "not-http"))
	}
    private fun parser(name: String, locale: String = "") =
        object : ParserMangaSource(name, name, locale, ContentType.MANGA, false) {}

    private fun linkSettings() = Mockito.mock(AppSettings::class.java).also {
        Mockito.`when`(it.handleLinks).thenReturn(true)
    }

    @Test
    fun sharedWebsiteStaysRegisteredUntilLastEligibleSourceIsDisabled() {
        val en = LinkSource("example.org", parser("EN", "en"), "", false, false, "Site_example_org")
        val fr = en.copy(source = parser("FR", "fr"))
        val mirror = fr.copy(host = "mirror.org", alias = "Site_mirror_org")
        val shareOnly = en.copy(host = "other.org", alias = "")
        val rows = listOf(en, fr, mirror, shareOnly)
        fun active(names: Set<String>, master: Boolean = true, onlyEnabled: Boolean = true) =
            rows.map { it.withSettings(names, master, onlyEnabled) }.activeBrowserAliases()

        assertEquals(setOf(en.alias, mirror.alias), active(setOf("FR")))
        assertEquals(setOf(en.alias), active(setOf("EN")))
        assertEquals(emptySet<String>(), active(emptySet()))
        assertEquals(setOf(en.alias, mirror.alias), active(emptySet(), onlyEnabled = false))
        assertEquals(emptySet<String>(), active(setOf("EN", "FR"), master = false, onlyEnabled = false))
    }

    @Test
    fun disabledGenericSourceCanResolveUncachedLinksWithoutBrowserRegistration() = runTest {
        val source = parser("EXAMPLE")
        val row = LinkSource("example.org", source, "", false, false, "")
        val catalog = Mockito.mock(LinkCatalog::class.java)
        Mockito.`when`(catalog.current()).thenReturn(listOf(row))
        Mockito.`when`(catalog.isUnique(row.host)).thenReturn(true)
        val bundle = Mockito.mock(ParsersBundle::class.java)
        val context = FakeLoaderContext(bundle)
        val url = "https://example.org/series/1"
        val title = dummyManga(url).copy(source = source)
        Mockito.`when`(bundle.resolveLink(context, url.toHttpUrl())).thenReturn(title)
        val resolver = MangaLinkResolver(
            Mockito.mock(MangaRepository.Factory::class.java), Mockito.mock(MangaDataRepository::class.java),
            context, catalog, linkSettings(),
        )
        assertEquals(emptySet<String>(), listOf(row).activeBrowserAliases())
        assertSame(title, resolver.incoming(sequenceOf(url))?.manga)
        Mockito.`when`(catalog.inventory).thenReturn(listOf(row))
        assertSame(title, resolver.shared("Read $url?utm_source=test")?.manga)
    }

    @Test
    fun shareUsesRunningBundleEvenWithBrowserOffAndNoManifestEntry() = runTest {
        val catalog = Mockito.mock(LinkCatalog::class.java)
        val bundle = Mockito.mock(ParsersBundle::class.java)
        val context = FakeLoaderContext(bundle)
        val settings = Mockito.mock(AppSettings::class.java)
        val resolver = MangaLinkResolver(
            Mockito.mock(MangaRepository.Factory::class.java), Mockito.mock(MangaDataRepository::class.java),
            context, catalog, settings,
        )
        val url = "https://new.example.org/title/42"
        val manga = dummyManga(url).copy(source = parser("NEW"))
        Mockito.`when`(catalog.inventory).thenReturn(emptyList())
        Mockito.`when`(bundle.resolveLink(context, url.toHttpUrl())).thenReturn(
            manga, manga.copy(contentRating = org.koitharu.kotatsu.parsers.model.ContentRating.ADULT),
        )
        assertNull(resolver.incoming(sequenceOf(url)))
        assertSame(manga, resolver.shared("Read $url?fbclid=test")?.manga)
        Mockito.`when`(settings.isNsfwContentDisabled).thenReturn(true)
        assertNull(resolver.shared(url))
        Mockito.verify(catalog, Mockito.never()).current()
    }

    @Test
    fun disabledSourceStillOpensDeliveredAndSharedLinks() = runTest {
        val catalog = Mockito.mock(LinkCatalog::class.java)
        val data = Mockito.mock(MangaDataRepository::class.java)
        val factory = Mockito.mock(MangaRepository.Factory::class.java)
        val settings = linkSettings()
        val resolver = MangaLinkResolver(
            factory, data, FakeLoaderContext(Mockito.mock(ParsersBundle::class.java)), catalog, settings,
        )
        val source = parser("MANGADEX")
        val row = LinkSource("mangadex.org", source, "MangaDex", false, false, "MangaDex")
        val url = "https://mangadex.org/title/01234567-89ab-cdef-1234-56789abcdef0"
        val title = dummyManga(url).copy(source = source)
        Mockito.`when`(catalog.current()).thenReturn(listOf(row))
        Mockito.`when`(data.findMangaByPublicUrl(url)).thenReturn(title)

        assertSame(title, resolver.incoming(sequenceOf(url))?.manga)
        Mockito.`when`(catalog.inventory).thenReturn(listOf(row))
        Mockito.`when`(settings.handleLinks).thenReturn(false)
        assertSame(title, resolver.shared("Read $url/slug")?.manga)
        Mockito.`when`(settings.handleLinks).thenReturn(true)
        Mockito.`when`(settings.isNsfwContentDisabled).thenReturn(true)
        Mockito.`when`(data.findMangaByPublicUrl(url)).thenReturn(
            title.copy(contentRating = org.koitharu.kotatsu.parsers.model.ContentRating.ADULT),
        )
        assertNull(resolver.incoming(sequenceOf(url)))
        Mockito.verifyNoInteractions(factory)
    }

    @Test
    fun masterSwitchAndImpostorDomainsNeverReachCacheOrParser() = runTest {
        val catalog = Mockito.mock(LinkCatalog::class.java)
        val factory = Mockito.mock(MangaRepository.Factory::class.java)
        val data = Mockito.mock(MangaDataRepository::class.java)
        val bundle = Mockito.mock(ParsersBundle::class.java)
        val settings = Mockito.mock(AppSettings::class.java)
        val resolver = MangaLinkResolver(factory, data, FakeLoaderContext(bundle), catalog, settings)
        val row = LinkSource("mangadex.org", parser("MANGADEX"), "MangaDex", false, false, "MangaDex")
        val path = "/title/01234567-89ab-cdef-1234-56789abcdef0"
        Mockito.`when`(catalog.current()).thenReturn(listOf(row))
        assertNull(resolver.incoming(sequenceOf("https://mangadex.org$path")))
        Mockito.`when`(settings.handleLinks).thenReturn(true)
        assertNull(resolver.incoming(sequenceOf("https://mangadex.org.invalid$path")))
        Mockito.verifyNoInteractions(factory, data, bundle)
    }

    @Test
    fun webtoonsUsesOnlyTheRequestedLanguageAndNormalizesBeforeLookup() = runTest {
        val catalog = Mockito.mock(LinkCatalog::class.java)
        val factory = Mockito.mock(MangaRepository.Factory::class.java)
        val data = Mockito.mock(MangaDataRepository::class.java)
        val resolver = MangaLinkResolver(
            factory, data, FakeLoaderContext(Mockito.mock(ParsersBundle::class.java)), catalog, linkSettings(),
        )
        val fr = parser("WEBTOONS_FR", "fr")
        val en = parser("WEBTOONS_EN", "en")
        Mockito.`when`(catalog.current()).thenReturn(listOf(
            LinkSource("webtoons.com", en, "Webtoons", false, false, "Webtoons"),
            LinkSource("webtoons.com", fr, "Webtoons", true, true, "Webtoons"),
        ))
        val canonical = "https://www.webtoons.com/fr/drama/test/list?title_no=12"
        val cached = dummyManga(canonical).copy(source = fr)
        Mockito.`when`(data.findMangaByPublicUrl(canonical)).thenReturn(cached)
        assertEquals(cached, resolver.incoming(sequenceOf("$canonical&other=1"))?.manga)
        val englishUrl = canonical.replace("/fr/", "/en/")
        val english = dummyManga(englishUrl).copy(source = en)
        Mockito.`when`(data.findMangaByPublicUrl(englishUrl)).thenReturn(english)
        assertSame(english, resolver.incoming(sequenceOf(englishUrl))?.manga)
        assertNull(resolver.incoming(sequenceOf(canonical.replace("/fr/", "/unsupported/"))))
        Mockito.verifyNoInteractions(factory)
    }

    @Test
    fun sharedDomainBoundsRetriesAndRespectsLanguageAndCache() = runTest {
        val catalog = Mockito.mock(LinkCatalog::class.java)
        val factory = Mockito.mock(MangaRepository.Factory::class.java)
        val data = Mockito.mock(MangaDataRepository::class.java)
        val resolver = MangaLinkResolver(
            factory, data, FakeLoaderContext(Mockito.mock(ParsersBundle::class.java)), catalog, linkSettings(),
        )
        val rows = (1..42).map { index ->
            val locale = if (index == 42) "fr" else "en"
            LinkSource("example.org", parser("SOURCE_$index", locale), "", index == 3, false, "Site_example_org")
        }
        Mockito.`when`(catalog.current()).thenReturn(rows)
        val url = "https://example.org/series/1"
        assertNull(resolver.incoming(sequenceOf(url)))
        val order = Mockito.inOrder(factory)
        order.verify(factory).create(rows[2].source)
        order.verify(factory).create(rows[0].source)
        Mockito.verifyNoMoreInteractions(factory)

        assertNull(resolver.incoming(sequenceOf("$url?lang=fr-FR&utm_source=test")))
        Mockito.verify(factory).create(rows.last().source)
        Mockito.verifyNoMoreInteractions(factory)
        val cached = dummyManga(url).copy(source = rows.last().source)
        Mockito.`when`(data.findMangaByPublicUrl(url)).thenReturn(cached)
        assertSame(cached, resolver.incoming(sequenceOf("$url?fbclid=abc"))?.manga)
        Mockito.verifyNoMoreInteractions(factory)
    }

    @Test
    fun chapterUsesExactBranchOrFallsBackToParent() = runTest {
        val parent = "01234567-89ab-cdef-1234-56789abcdef0"
        val id = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"
        val response = """{"data":{"id":"$id","relationships":[{"type":"manga","id":"$parent"}]}}"""
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            assertEquals("https://api.mangadex.org/chapter/$id", chain.request().url.toString())
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(response.toResponseBody()).build()
        }.build()
        val catalog = Mockito.mock(LinkCatalog::class.java)
        val factory = Mockito.mock(MangaRepository.Factory::class.java)
        val data = Mockito.mock(MangaDataRepository::class.java)
        val source = parser("MANGADEX")
        val repo = Mockito.mock(MangaRepository::class.java)
        val resolver = MangaLinkResolver(
            factory, data, FakeLoaderContext(Mockito.mock(ParsersBundle::class.java), client),
            catalog, linkSettings(),
        )
        val row = LinkSource("mangadex.org", source, "MangaDex", false, false, "MangaDex")
        val title = dummyManga("https://mangadex.org/title/$parent").copy(source = source, url = parent)
        val chapter = MangaChapter(5L, null, 1f, 1, id, null, 0L, "French", source)
        val other = chapter.copy(id = 6L, url = "different", branch = "English")
        Mockito.`when`(catalog.current()).thenReturn(listOf(row))
        Mockito.`when`(data.findMangaByPublicUrl(title.publicUrl)).thenReturn(title)
        Mockito.`when`(factory.create(source)).thenReturn(repo)
        Mockito.`when`(repo.getDetails(title)).thenReturn(
            title.copy(chapters = listOf(other, chapter)), title.copy(chapters = listOf(other)),
        )
        val links = sequenceOf("https://mangadex.org/chapter/$id/4")
        val destination = requireNotNull(resolver.incoming(links))
        assertEquals(chapter, destination.chapter)
        assertEquals(3, destination.page)
        val fallback = requireNotNull(resolver.incoming(links))
        assertEquals(parent, fallback.manga.url)
        assertNull(fallback.chapter)
    }
}
