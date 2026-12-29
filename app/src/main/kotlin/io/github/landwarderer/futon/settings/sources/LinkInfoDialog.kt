package io.github.landwarderer.futon.settings.sources

import android.app.Dialog
import android.os.Bundle
import android.view.LayoutInflater
import android.widget.ScrollView
import androidx.fragment.app.DialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.landwarderer.futon.R
import io.github.landwarderer.futon.core.prefs.AppSettings
import io.github.landwarderer.futon.databinding.HeaderSupportedLinksBinding
import io.github.landwarderer.futon.links.bindSupportedLinksCard

class LinkInfoDialog : DialogFragment() {

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val builder = MaterialAlertDialogBuilder(requireContext())
            .setPositiveButton(R.string.close, null)
        if (requireArguments().getString(ARG_KEY) == AppSettings.KEY_LINKS_ENABLED_ONLY) {
            builder.setTitle(R.string.links_enabled_only)
                .setMessage(R.string.links_enabled_only_explanation)
        } else {
            val scroll = ScrollView(builder.context)
            val card = HeaderSupportedLinksBinding.inflate(LayoutInflater.from(builder.context), scroll, true)
            card.bindSupportedLinksCard()
            builder.setView(scroll)
        }
        return builder.create()
    }

    companion object {
        private const val ARG_KEY = "preference_key"

        fun forSetting(key: String) = LinkInfoDialog().apply {
            arguments = Bundle().apply { putString(ARG_KEY, key) }
        }
    }
}
