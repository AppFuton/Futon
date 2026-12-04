package io.github.landwarderer.futon.sync.ui

import android.content.DialogInterface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.ViewGroup
import android.view.ViewGroup.MarginLayoutParams
import android.widget.ArrayAdapter
import androidx.appcompat.app.AlertDialog
import androidx.core.os.bundleOf
import androidx.core.view.updateLayoutParams
import androidx.fragment.app.FragmentManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dagger.hilt.android.AndroidEntryPoint
import org.koitharu.kotatsu.parsers.util.ifNullOrEmpty
import io.github.landwarderer.futon.R
import io.github.landwarderer.futon.core.ui.AlertDialogFragment
import io.github.landwarderer.futon.core.util.ext.withArgs
import io.github.landwarderer.futon.databinding.PreferenceDialogAutocompletetextviewBinding
import io.github.landwarderer.futon.settings.utils.validation.UrlValidator
import io.github.landwarderer.futon.sync.data.SyncSettings
import javax.inject.Inject

@AndroidEntryPoint
class SyncHostDialogFragment : AlertDialogFragment<PreferenceDialogAutocompletetextviewBinding>() {

	@Inject
	lateinit var syncSettings: SyncSettings

	override fun onCreateViewBinding(
		inflater: LayoutInflater,
		container: ViewGroup?,
	) = PreferenceDialogAutocompletetextviewBinding.inflate(inflater, container, false)

	override fun onBuildDialog(builder: MaterialAlertDialogBuilder): MaterialAlertDialogBuilder {
		return super.onBuildDialog(builder)
			.setPositiveButton(android.R.string.ok, null)
			.setNegativeButton(android.R.string.cancel, null)
			.setCancelable(false)
			.setTitle(R.string.server_address)
	}

	override fun onStart() {
		super.onStart()
		(dialog as? AlertDialog)?.getButton(DialogInterface.BUTTON_POSITIVE)?.setOnClickListener {
			val binding = requireViewBinding()
			val result = binding.edit.text?.toString()?.trim().orEmpty()
			val normalized = runCatching { SyncSettings.normalizeHttpsUrl(result) }.getOrElse { error ->
				binding.edit.error = error.message ?: getString(R.string.invalid_server_address_message)
				return@setOnClickListener
			}
			syncSettings.syncUrl = normalized
			parentFragmentManager.setFragmentResult(REQUEST_KEY, bundleOf(KEY_SYNC_URL to normalized))
			dismiss()
		}
	}

	override fun onViewBindingCreated(
		binding: PreferenceDialogAutocompletetextviewBinding,
		savedInstanceState: Bundle?,
	) {
		super.onViewBindingCreated(binding, savedInstanceState)
		binding.message.updateLayoutParams<MarginLayoutParams> {
			topMargin = binding.root.resources.getDimensionPixelOffset(R.dimen.screen_padding)
			bottomMargin = topMargin
		}
		binding.message.setText(R.string.sync_host_description)
		val entries = binding.root.resources.getStringArray(R.array.sync_url_list)
		val editText = binding.edit
		editText.setText(arguments?.getString(KEY_SYNC_URL).ifNullOrEmpty { syncSettings.syncUrl })
		editText.threshold = 0
		editText.setAdapter(ArrayAdapter(binding.root.context, android.R.layout.simple_spinner_dropdown_item, entries))
		binding.dropdown.setOnClickListener {
			editText.showDropDown()
		}
		UrlValidator().attachToEditText(editText)
	}

	companion object {

		private const val TAG = "SyncHostDialogFragment"
		const val REQUEST_KEY = "host"
		const val KEY_SYNC_URL = "host"

		fun show(fm: FragmentManager, syncURL: String?) = SyncHostDialogFragment().withArgs(1) {
			putString(KEY_SYNC_URL, syncURL)
		}.show(fm, TAG)
	}
}
