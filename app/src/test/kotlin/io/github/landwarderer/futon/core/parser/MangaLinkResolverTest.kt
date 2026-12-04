package io.github.landwarderer.futon.core.parser

import android.net.Uri
import kotlinx.coroutines.test.runTest
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Response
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
import io.github.landwarderer.futon.core.model.UnknownMangaSource

class MangaLinkResolverTest {

	private class FakeLoaderContext(
		override val parsers: ParsersBundle,
	) : MangaLoaderContext() {
		override val httpClient: OkHttpClient = Mockito.mock(OkHttpClient::class.java)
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
		)

		resolver.resolve(mockUri(badUrl, scheme = "custom", host = "not-http"))
	}
}
