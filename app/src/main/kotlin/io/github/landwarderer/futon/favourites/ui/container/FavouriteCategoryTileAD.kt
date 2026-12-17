package io.github.landwarderer.futon.favourites.ui.container

import com.hannesdorfmann.adapterdelegates4.dsl.adapterDelegateViewBinding
import io.github.landwarderer.futon.R
import io.github.landwarderer.futon.core.ui.list.OnListItemClickListener
import io.github.landwarderer.futon.core.util.ext.getQuantityStringSafe
import io.github.landwarderer.futon.databinding.ItemFavouriteCategoryTileBinding
import io.github.landwarderer.futon.list.ui.model.ListModel

fun favouriteCategoryTileAD(
	clickListener: OnListItemClickListener<FavouriteCategoryTileModel>,
) = adapterDelegateViewBinding<FavouriteCategoryTileModel, ListModel, ItemFavouriteCategoryTileBinding>(
	{ inflater, parent -> ItemFavouriteCategoryTileBinding.inflate(inflater, parent, false) },
) {
	itemView.setOnClickListener { v -> clickListener.onItemClick(item, v) }

	bind {
		binding.textViewTitle.text = item.category?.title ?: getString(R.string.all_favourites)
		binding.textViewSubtitle.text = if (item.mangaCount == 0) {
			getString(R.string.empty)
		} else {
			context.resources.getQuantityStringSafe(R.plurals.items, item.mangaCount, item.mangaCount)
		}
		binding.coversView.setCoversAsync(item.covers)
	}
}
