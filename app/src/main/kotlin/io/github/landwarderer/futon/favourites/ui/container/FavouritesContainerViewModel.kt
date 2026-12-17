package io.github.landwarderer.futon.favourites.ui.container

import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.plus
import io.github.landwarderer.futon.R
import io.github.landwarderer.futon.core.model.FavouriteCategory
import io.github.landwarderer.futon.core.prefs.AppSettings
import io.github.landwarderer.futon.core.prefs.observeAsFlow
import io.github.landwarderer.futon.core.prefs.observeAsStateFlow
import io.github.landwarderer.futon.core.ui.BaseViewModel
import io.github.landwarderer.futon.core.ui.util.ReversibleAction
import io.github.landwarderer.futon.core.ui.util.ReversibleHandle
import io.github.landwarderer.futon.core.util.ext.MutableEventFlow
import io.github.landwarderer.futon.core.util.ext.call
import io.github.landwarderer.futon.favourites.domain.FavouritesRepository
import io.github.landwarderer.futon.favourites.domain.FavouritesViewMode
import io.github.landwarderer.futon.favourites.domain.model.Cover
import io.github.landwarderer.futon.favourites.ui.list.FavouritesListFragment.Companion.NO_ID
import javax.inject.Inject

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class FavouritesContainerViewModel @Inject constructor(
	private val settings: AppSettings,
	private val favouritesRepository: FavouritesRepository,
) : BaseViewModel() {

	val onActionDone = MutableEventFlow<ReversibleAction>()

	private val categoriesStateFlow = favouritesRepository.observeCategoriesForLibrary()
		.withErrorHandling()
		.stateIn(viewModelScope + Dispatchers.IO, SharingStarted.Eagerly, null)

	val categories = combine(
		categoriesStateFlow.filterNotNull(),
		observeAllFavouritesVisibility(),
	) { list, showAll ->
		list.toUi(showAll)
	}.stateIn(viewModelScope + Dispatchers.IO, SharingStarted.Eagerly, emptyList())

	val isEmpty = categoriesStateFlow.map {
		it?.isEmpty() == true
	}.stateIn(viewModelScope + Dispatchers.IO, SharingStarted.Eagerly, false)

	val viewMode: StateFlow<FavouritesViewMode> = settings.observeAsStateFlow(
		scope = viewModelScope + Dispatchers.IO,
		key = AppSettings.KEY_FAVOURITES_VIEW_MODE,
		valueProducer = { favouritesViewMode },
	)

	/** Category tiles for [FavouritesViewMode.GRID]; covers are only queried while that mode is on. */
	val gridItems = viewMode.flatMapLatest { mode ->
		if (mode == FavouritesViewMode.GRID) {
			combine(
				favouritesRepository.observeCategoriesWithCovers(),
				observeAllFavouritesTile(),
				observeAllFavouritesVisibility(),
			) { categories, allTile, showAll ->
				categories.toTiles(allTile.takeIf { showAll })
			}
		} else {
			flowOf(emptyList())
		}
	}.withErrorHandling()
		.stateIn(viewModelScope + Dispatchers.IO, SharingStarted.Eagerly, emptyList())

	private fun List<FavouriteCategory>.toUi(showAll: Boolean): List<FavouriteTabModel> {
		if (isEmpty()) {
			return emptyList()
		}
		val result = ArrayList<FavouriteTabModel>(if (showAll) size + 1 else size)
		if (showAll) {
			result.add(FavouriteTabModel(NO_ID, null))
		}
		mapTo(result) { FavouriteTabModel(it.id, it.title) }
		return result
	}

	private fun Map<FavouriteCategory, List<Cover>>.toTiles(
		allTile: FavouriteCategoryTileModel?,
	): List<FavouriteCategoryTileModel> {
		val result = ArrayList<FavouriteCategoryTileModel>(size + 1)
		if (allTile != null) {
			result.add(allTile)
		}
		for ((category, covers) in this) {
			if (category.isVisibleInLibrary) {
				result.add(
					FavouriteCategoryTileModel(
						category = category,
						mangaCount = covers.size,
						covers = covers.take(COVERS_PER_TILE),
					),
				)
			}
		}
		return result
	}

	private fun observeAllFavouritesTile(): Flow<FavouriteCategoryTileModel> = combine(
		settings.observeAsFlow(AppSettings.KEY_FAVORITES_ORDER) { allFavoritesSortOrder },
		favouritesRepository.observeMangaCount(),
	) { order, count ->
		order to count
	}.mapLatest { (order, count) ->
		FavouriteCategoryTileModel(
			category = null,
			mangaCount = count,
			covers = favouritesRepository.getAllFavoritesCovers(order, limit = COVERS_PER_TILE),
		)
	}

	fun hide(categoryId: Long) {
		launchJob(Dispatchers.IO) {
			if (categoryId == NO_ID) {
				settings.isAllFavouritesVisible = false
			} else {
				favouritesRepository.updateCategory(categoryId, isVisibleInLibrary = false)
				val reverse = ReversibleHandle {
					favouritesRepository.updateCategory(categoryId, isVisibleInLibrary = true)
				}
				onActionDone.call(ReversibleAction(R.string.category_hidden_done, reverse))
			}
		}
	}

	fun deleteCategory(categoryId: Long) {
		launchJob(Dispatchers.IO) {
			favouritesRepository.removeCategories(setOf(categoryId))
		}
	}

	private fun observeAllFavouritesVisibility() = settings.observeAsFlow(
		key = AppSettings.KEY_ALL_FAVOURITES_VISIBLE,
		valueProducer = { isAllFavouritesVisible },
	)

	private companion object {

		const val COVERS_PER_TILE = 3
	}
}
