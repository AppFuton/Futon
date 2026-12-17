package io.github.landwarderer.futon.settings.favourites

import android.content.Context
import android.util.AttributeSet
import android.view.LayoutInflater
import android.widget.LinearLayout
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder
import io.github.landwarderer.futon.R
import io.github.landwarderer.futon.databinding.ItemHistoryViewBinding
import io.github.landwarderer.futon.favourites.domain.FavouritesViewMode
import com.google.android.material.R as materialR

private const val VIEWS_PER_ROW = 3

/** Picks the Favourites tab's view from cards that each sketch it. */
class FavouritesViewPreference @JvmOverloads constructor(
	context: Context,
	attrs: AttributeSet? = null,
) : Preference(context, attrs) {

	var value: FavouritesViewMode = FavouritesViewMode.TABS
		private set

	init {
		layoutResource = R.layout.preference_card_grid
		isSelectable = false
	}

	override fun onSetInitialValue(defaultValue: Any?) {
		val name = getPersistedString(defaultValue as? String ?: FavouritesViewMode.TABS.name)
		value = FavouritesViewMode.entries.find { it.name == name } ?: FavouritesViewMode.TABS
	}

	override fun onBindViewHolder(holder: PreferenceViewHolder) {
		super.onBindViewHolder(holder)
		holder.isDividerAllowedAbove = false
		val grid = holder.itemView as LinearLayout
		grid.removeAllViews()
		val inflater = LayoutInflater.from(grid.context)
		val stroke = grid.resources.getDimensionPixelSize(materialR.dimen.m3_comp_outlined_card_outline_width) * 2
		for (row in ORDER.chunked(VIEWS_PER_ROW)) {
			val line = LinearLayout(grid.context)
			for (mode in row) {
				val item = ItemHistoryViewBinding.inflate(inflater, line, false)
				item.imageViewThumb.setImageResource(mode.thumbnail)
				item.textViewTitle.setText(mode.title)
				item.textViewSummary.setText(mode.summary)
				item.card.isChecked = mode == value
				item.card.strokeWidth = if (mode == value) stroke else 0
				item.card.setOnClickListener { select(mode) }
				line.addView(item.root)
			}
			// Keep the last row's cards the same width as the others.
			repeat(VIEWS_PER_ROW - row.size) {
				line.addView(
					android.view.View(grid.context),
					LinearLayout.LayoutParams(0, 0, 1f),
				)
			}
			grid.addView(line)
		}
	}

	private fun select(mode: FavouritesViewMode) {
		if (mode == value || !callChangeListener(mode.name)) {
			return
		}
		value = mode
		persistString(mode.name)
		notifyChanged()
	}

	private companion object {

		/** Tabs first, as the default. */
		val ORDER = listOf(
			FavouritesViewMode.TABS,
			FavouritesViewMode.GRID,
		)

		@get:StringRes
		val FavouritesViewMode.title: Int
			get() = when (this) {
				FavouritesViewMode.TABS -> R.string.favourites_view_tabs
				FavouritesViewMode.GRID -> R.string.favourites_view_grid
			}

		@get:StringRes
		val FavouritesViewMode.summary: Int
			get() = when (this) {
				FavouritesViewMode.TABS -> R.string.favourites_view_tabs_summary
				FavouritesViewMode.GRID -> R.string.favourites_view_grid_summary
			}

		@get:DrawableRes
		val FavouritesViewMode.thumbnail: Int
			get() = when (this) {
				FavouritesViewMode.TABS -> R.drawable.thumb_favourites_tabs
				FavouritesViewMode.GRID -> R.drawable.thumb_favourites_grid
			}
	}
}
