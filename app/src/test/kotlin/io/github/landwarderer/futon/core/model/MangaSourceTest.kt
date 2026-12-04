package io.github.landwarderer.futon.core.model

import io.github.landwarderer.futon.novel.data.source.NovelParserSource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.koitharu.kotatsu.parsers.DirectParsersAccess
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaParser
import org.koitharu.kotatsu.parsers.ParsersBundle
import org.koitharu.kotatsu.parsers.core.ParsersBundleImpl
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.ParserMangaSource
import org.mockito.Mockito
import okhttp3.HttpUrl
import java.util.Locale

@OptIn(DirectParsersAccess::class)
class MangaSourceTest {

	@After
	fun tearDown() {
		setActiveParsersBundle(ParsersBundleImpl)
	}

	@Test
	fun resolvesBuiltInAndSpecialSources() {
		val mangadex = checkNotNull(ParsersBundleImpl.findSource("MANGADEX"))
		assertEquals(mangadex, MangaSource("MANGADEX"))
		assertEquals(LocalMangaSource, MangaSource(LocalMangaSource.name))
		assertEquals(LocalNovelSource, MangaSource(LocalNovelSource.name))
		assertEquals(UnknownMangaSource, MangaSource(null))
		assertEquals(UnknownMangaSource, MangaSource("NON_EXISTENT_SOURCE_XYZ"))
		assertEquals(NovelParserSource.ROYALROAD, MangaSource(NovelParserSource.ROYALROAD.name))
		assertTrue(MangaSource("mihon:123", "Test Mihon") is AnonymousMangaSource)
	}

	@Test
	fun usesUpdatedActiveParsersBundleForLookup() {
		val customSource = object : ParserMangaSource(
			name = "CUSTOM_DYNAMIC_SOURCE",
			title = "Custom Dynamic",
			locale = "en",
			contentType = ContentType.HENTAI,
			isBroken = true,
		) {}
		val customBundle = object : ParsersBundle {
			override val apiVersion: Int = 1
			override val version: Long = 999L
			override val revision: String = "custom"
			override val sources: List<ParserMangaSource> = listOf(customSource)
			override fun findSource(name: String): ParserMangaSource? = sources.find { it.name == name }
			override fun newParser(source: ParserMangaSource, context: MangaLoaderContext): MangaParser =
				Mockito.mock(MangaParser::class.java)
			override suspend fun resolveLink(context: MangaLoaderContext, link: HttpUrl): Manga? = null
		}

		setActiveParsersBundle(customBundle)

		assertSame(customSource, MangaSource("CUSTOM_DYNAMIC_SOURCE"))
		assertEquals(Locale.ENGLISH, customSource.getLocale())
		assertTrue(customSource.isNsfw())
		assertTrue(customSource.isBroken)
		assertFalse(MangaSource(LocalMangaSource.name).isBroken)
	}
}
