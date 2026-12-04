package io.github.landwarderer.futon.onboarding.ui

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.koitharu.kotatsu.parsers.DirectParsersAccess
import org.koitharu.kotatsu.parsers.core.ParsersBundleImpl
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.MangaSource
import org.koitharu.kotatsu.parsers.model.ParserMangaSource
import org.mockito.Mockito
import io.github.landwarderer.futon.core.model.MangaSourceInfo
import io.github.landwarderer.futon.core.prefs.AppSettings
import io.github.landwarderer.futon.core.util.ext.toLocale
import io.github.landwarderer.futon.explore.data.MangaSourcesRepository
import java.util.Locale

@OptIn(ExperimentalCoroutinesApi::class)
class OnboardingViewModelTest {

	private val testDispatcher = StandardTestDispatcher()

	private lateinit var repository: MangaSourcesRepository
	private lateinit var settings: AppSettings

	@OptIn(DirectParsersAccess::class)
	private val allParserSources = ParsersBundleImpl.sources

	private val enMangaSource = allParserSources.first {
		it.locale == "en" && it.contentType == ContentType.MANGA
	}
	private val otherLocaleMangaSource = allParserSources.firstOrNull {
		it.locale.isNotEmpty() && it.locale != "en" && it.contentType == ContentType.MANGA
	} ?: enMangaSource
	private val rootOrExtraSource = allParserSources.firstOrNull {
		it.locale.isEmpty() && it.contentType == ContentType.MANGA
	}
	private val nonMangaSource = allParserSources.firstOrNull {
		it.locale == "en" && it.contentType != ContentType.MANGA
	}

	private val testCatalog: Set<ParserMangaSource> = listOfNotNull(
		enMangaSource,
		otherLocaleMangaSource,
		rootOrExtraSource,
		nonMangaSource,
	).toSet()

	@Before
	fun setUp() {
		Dispatchers.setMain(testDispatcher)
		repository = Mockito.mock(MangaSourcesRepository::class.java)
		settings = Mockito.mock(AppSettings::class.java)
		Mockito.`when`(repository.allMangaSources).thenReturn(testCatalog)
		Mockito.`when`(settings.isCrashAnalyticsEnabled).thenReturn(false)
	}

	@After
	fun tearDown() {
		Dispatchers.resetMain()
	}

	@Test
	fun freshInstallSelectsDefaultLocaleAndMangaAndCommitsSources() = runTest(testDispatcher) {
		Mockito.`when`(repository.isSetupRequired()).thenReturn(true)
		val committedSets = mutableListOf<Set<MangaSource>>()
		Mockito.doAnswer { invocation ->
			@Suppress("UNCHECKED_CAST")
			committedSets.add(invocation.getArgument<Set<MangaSource>>(0))
			Unit
		}.`when`(repository).setSourcesEnabledExclusive(Mockito.anySet())

		val viewModel = OnboardingViewModel(
			repository = repository,
			settings = settings,
			systemLocalesProvider = { listOf(Locale.ENGLISH) },
			ioDispatcher = testDispatcher,
		)

		viewModel.awaitPendingSetup()

		val expectedLocales = setOfNotNull(
			enMangaSource.locale.toLocale(),
			Locale.ROOT,
		)
		val expectedSources = testCatalog.filter {
			it.contentType == ContentType.MANGA &&
				it.locale in expectedLocales.map { lc -> lc.language }.toSet()
		}.toSet()

		assertEquals(expectedLocales, viewModel.locales.value.selectedItems)
		assertEquals(setOf(ContentType.MANGA), viewModel.types.value.selectedItems)
		assertEquals(expectedSources.size, viewModel.enabledSourcesCount.value)
		Mockito.verify(repository).clearNewSourcesBadge()
		assertEquals(1, committedSets.size)
		assertEquals(expectedSources, committedSets.first())
	}

	@Test
	fun reopenedFromSettingsPreservesExistingSourcesWithoutOverwriting() = runTest(testDispatcher) {
		Mockito.`when`(repository.isSetupRequired()).thenReturn(false)
		Mockito.`when`(repository.getEnabledSources()).thenReturn(
			listOf(
				MangaSourceInfo(otherLocaleMangaSource, isEnabled = true, isPinned = false),
			),
		)

		val viewModel = OnboardingViewModel(
			repository = repository,
			settings = settings,
			systemLocalesProvider = { listOf(Locale.ENGLISH) },
			ioDispatcher = testDispatcher,
		)

		viewModel.awaitPendingSetup()

		assertEquals(setOf(otherLocaleMangaSource.locale.toLocale()), viewModel.locales.value.selectedItems)
		assertEquals(setOf(otherLocaleMangaSource.contentType), viewModel.types.value.selectedItems)
		assertEquals(1, viewModel.enabledSourcesCount.value)
		Mockito.verify(repository, Mockito.never()).clearNewSourcesBadge()
		Mockito.verify(repository, Mockito.never()).setSourcesEnabledExclusive(Mockito.anySet())
	}

	@Test
	fun togglingLocaleAndTypeUpdatesCountAndCommits() = runTest(testDispatcher) {
		Mockito.`when`(repository.isSetupRequired()).thenReturn(true)
		val committedSets = mutableListOf<Set<MangaSource>>()
		Mockito.doAnswer { invocation ->
			@Suppress("UNCHECKED_CAST")
			committedSets.add(invocation.getArgument<Set<MangaSource>>(0))
			Unit
		}.`when`(repository).setSourcesEnabledExclusive(Mockito.anySet())

		val viewModel = OnboardingViewModel(
			repository = repository,
			settings = settings,
			systemLocalesProvider = { listOf(Locale.ENGLISH) },
			ioDispatcher = testDispatcher,
		)
		viewModel.awaitPendingSetup()

		val targetType = nonMangaSource?.contentType ?: ContentType.MANGA
		viewModel.setTypeChecked(targetType, true)
		if (otherLocaleMangaSource != enMangaSource) {
			viewModel.setLocaleChecked(otherLocaleMangaSource.locale.toLocale(), true)
		}
		advanceUntilIdle()
		viewModel.awaitPendingSetup()

		val activeLanguages = viewModel.locales.value.selectedItems.map { it.language }.toSet()
		val activeTypes = viewModel.types.value.selectedItems
		val expectedSources = testCatalog.filter {
			it.contentType in activeTypes && it.locale in activeLanguages
		}.toSet()

		assertEquals(expectedSources.size, viewModel.enabledSourcesCount.value)
		assertEquals(expectedSources, committedSets.last())
	}

	@Test
	fun togglingCrashReportingUpdatesSettingsAndState() = runTest(testDispatcher) {
		Mockito.`when`(repository.isSetupRequired()).thenReturn(false)
		Mockito.`when`(repository.getEnabledSources()).thenReturn(emptyList())

		val viewModel = OnboardingViewModel(
			repository = repository,
			settings = settings,
			systemLocalesProvider = { emptyList() },
			ioDispatcher = testDispatcher,
		)
		viewModel.awaitPendingSetup()

		assertFalse(viewModel.isCrashReportingEnabled.value)
		viewModel.setCrashReportingEnabled(true)

		assertTrue(viewModel.isCrashReportingEnabled.value)
		Mockito.verify(settings).isCrashAnalyticsEnabled = true
	}
}
