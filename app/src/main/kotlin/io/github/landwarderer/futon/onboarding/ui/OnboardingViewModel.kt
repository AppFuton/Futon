package io.github.landwarderer.futon.onboarding.ui

import android.content.Context
import androidx.core.os.ConfigurationCompat
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import io.github.landwarderer.futon.core.LocalizedAppContext
import io.github.landwarderer.futon.core.model.MangaSourceInfo
import io.github.landwarderer.futon.core.prefs.AppSettings
import io.github.landwarderer.futon.core.ui.BaseViewModel
import io.github.landwarderer.futon.core.util.LocaleComparator
import io.github.landwarderer.futon.core.util.ext.mapSortedByCount
import io.github.landwarderer.futon.core.util.ext.sortedWithSafe
import io.github.landwarderer.futon.core.util.ext.toList
import io.github.landwarderer.futon.core.util.ext.toLocale
import io.github.landwarderer.futon.explore.data.MangaSourcesRepository
import io.github.landwarderer.futon.filter.ui.model.FilterProperty
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.ParserMangaSource
import org.koitharu.kotatsu.parsers.util.mapToSet
import java.util.Locale
import javax.inject.Inject

@HiltViewModel
class OnboardingViewModel internal constructor(
	private val repository: MangaSourcesRepository,
	private val settings: AppSettings,
	private val systemLocalesProvider: () -> List<Locale>,
	private val ioDispatcher: CoroutineDispatcher,
) : BaseViewModel() {

	@Inject
	constructor(
		repository: MangaSourcesRepository,
		settings: AppSettings,
		@LocalizedAppContext context: Context,
	) : this(
		repository = repository,
		settings = settings,
		systemLocalesProvider = {
			ConfigurationCompat.getLocales(context.resources.configuration).toList()
		},
		ioDispatcher = Dispatchers.IO,
	)

	private val allSources = repository.allMangaSources
	private val localesGroups by lazy { allSources.groupBy { it.locale.toLocale() } }

	private var updateJob: Job

	val locales = MutableStateFlow(
		FilterProperty<Locale>(
			availableItems = listOf(Locale.ROOT),
			selectedItems = setOf(Locale.ROOT),
			isLoading = true,
			error = null,
		),
	)

	val types = MutableStateFlow(
		FilterProperty(
			availableItems = listOf(ContentType.MANGA),
			selectedItems = setOf(ContentType.MANGA),
			isLoading = true,
			error = null,
		),
	)

	private val _enabledSourcesCount = MutableStateFlow(0)
	val enabledSourcesCount: StateFlow<Int> = _enabledSourcesCount.asStateFlow()

	private val _isCrashReportingEnabled = MutableStateFlow(settings.isCrashAnalyticsEnabled)
	val isCrashReportingEnabled: StateFlow<Boolean> = _isCrashReportingEnabled.asStateFlow()

	init {
		updateJob = launchJob(ioDispatcher) {
			val contentTypes = allSources.mapSortedByCount { it.contentType }
			val availableLocales = localesGroups.keys.sortedWithSafe(LocaleComparator())

			if (repository.isSetupRequired()) {
				val languages = localesGroups.keys.associateBy { it.language }
				val selectedLocales = HashSet<Locale>(2)
				systemLocalesProvider()
					.firstNotNullOfOrNull { lc -> languages[lc.language] }
					?.let { selectedLocales += it }
				selectedLocales += Locale.ROOT
				val selectedTypes = setOf(ContentType.MANGA)

				types.value = types.value.copy(
					availableItems = contentTypes,
					selectedItems = selectedTypes,
					isLoading = false,
				)
				locales.value = locales.value.copy(
					availableItems = availableLocales,
					selectedItems = selectedLocales,
					isLoading = false,
				)
				repository.clearNewSourcesBadge()
				commit(selectedLocales, selectedTypes)
			} else {
				val enabledSources = repository.getEnabledSources()
				val enabledParserSources = enabledSources.mapNotNull { source ->
					when (source) {
						is MangaSourceInfo -> source.mangaSource as? ParserMangaSource
						is ParserMangaSource -> source
						else -> null
					}
				}
				val selectedLocales = enabledParserSources.mapToSet { it.locale.toLocale() }
				val selectedTypes = enabledParserSources.mapToSet { it.contentType }

				types.value = types.value.copy(
					availableItems = contentTypes,
					selectedItems = selectedTypes,
					isLoading = false,
				)
				locales.value = locales.value.copy(
					availableItems = availableLocales,
					selectedItems = selectedLocales,
					isLoading = false,
				)
				_enabledSourcesCount.value = enabledParserSources.size
			}
		}
	}

	fun setLocaleChecked(locale: Locale, isChecked: Boolean) {
		val snapshot = locales.value
		val updated = if (isChecked) {
			snapshot.selectedItems + locale
		} else {
			snapshot.selectedItems - locale
		}
		locales.value = snapshot.copy(selectedItems = updated)
		enqueueCommit()
	}

	fun setTypeChecked(type: ContentType, isChecked: Boolean) {
		val snapshot = types.value
		val updated = if (isChecked) {
			snapshot.selectedItems + type
		} else {
			snapshot.selectedItems - type
		}
		types.value = snapshot.copy(selectedItems = updated)
		enqueueCommit()
	}

	fun setCrashReportingEnabled(isEnabled: Boolean) {
		settings.isCrashAnalyticsEnabled = isEnabled
		_isCrashReportingEnabled.value = isEnabled
	}

	suspend fun awaitPendingSetup() {
		updateJob.join()
	}

	private fun enqueueCommit() {
		val prevJob = updateJob
		updateJob = launchJob(ioDispatcher) {
			prevJob.join()
			commit(locales.value.selectedItems, types.value.selectedItems)
		}
	}

	private suspend fun commit(
		selectedLocales: Set<Locale>,
		selectedTypes: Set<ContentType>,
	) {
		val languages = selectedLocales.mapToSet { it.language }
		val enabledSources = allSources.filterTo(HashSet()) { x ->
			x.contentType in selectedTypes && x.locale in languages
		}
		_enabledSourcesCount.value = enabledSources.size
		repository.setSourcesEnabledExclusive(enabledSources)
	}
}
