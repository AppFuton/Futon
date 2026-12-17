package io.github.landwarderer.futon.settings.favourites

import android.os.Bundle
import dagger.hilt.android.AndroidEntryPoint
import io.github.landwarderer.futon.R
import io.github.landwarderer.futon.core.ui.BasePreferenceFragment
import io.github.landwarderer.futon.settings.utils.NewBadgePreference

/** How the Favourites tab shows categories: tabs over a pager, or a grid of category tiles. */
@AndroidEntryPoint
class FavouritesSettingsFragment : BasePreferenceFragment(R.string.favourites) {

	override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
		NewBadgePreference.markSeen(requireContext(), "favourites_views")
		addPreferencesFromResource(R.xml.pref_favourites)
	}
}
