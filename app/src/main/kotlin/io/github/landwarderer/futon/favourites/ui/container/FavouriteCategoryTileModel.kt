package io.github.landwarderer.futon.favourites.ui.container

import io.github.landwarderer.futon.core.model.FavouriteCategory
import io.github.landwarderer.futon.favourites.domain.model.Cover
import io.github.landwarderer.futon.list.ui.model.ListModel

/** One tile of the Favourites grid. [category] is null for the "All favorites" tile. */
data class FavouriteCategoryTileModel(
	val category: FavouriteCategory?,
	val mangaCount: Int,
	val covers: List<Cover>,
) : ListModel {

	override fun areItemsTheSame(other: ListModel): Boolean {
		return other is FavouriteCategoryTileModel && other.category?.id == category?.id
	}
}
