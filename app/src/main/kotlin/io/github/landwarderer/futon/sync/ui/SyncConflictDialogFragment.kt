package io.github.landwarderer.futon.sync.ui

import android.app.Dialog
import android.os.Bundle
import androidx.core.os.bundleOf
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.landwarderer.futon.R
import io.github.landwarderer.futon.sync.domain.ConflictResolution

/**
 * Dialog surfaced when POST /api/vault/sync returns HTTP 412 Precondition Failed.
 */
class SyncConflictDialogFragment : DialogFragment() {

	override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
		val options = arrayOf(
			getString(R.string.sync_conflict_merge),
			getString(R.string.sync_conflict_keep_local),
			getString(R.string.sync_conflict_use_server),
		)
		val resolutions = arrayOf(
			ConflictResolution.MERGE,
			ConflictResolution.KEEP_LOCAL,
			ConflictResolution.USE_SERVER,
		)
		return MaterialAlertDialogBuilder(requireContext())
			.setTitle(R.string.sync_conflict_title)
			.setItems(options) { _, which ->
				parentFragmentManager.setFragmentResult(
					REQUEST_KEY,
					bundleOf(KEY_RESOLUTION to resolutions[which].name),
				)
			}
			.setNegativeButton(android.R.string.cancel, null)
			.create()
	}

	companion object {
		private const val TAG = "SyncConflictDialogFragment"
		const val REQUEST_KEY = "sync_conflict_resolution"
		const val KEY_RESOLUTION = "resolution"

		fun show(fm: FragmentManager) = SyncConflictDialogFragment().show(fm, TAG)
	}
}
