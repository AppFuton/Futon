package io.github.landwarderer.futon.sync.ui

import android.content.DialogInterface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.os.bundleOf
import androidx.fragment.app.FragmentManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.landwarderer.futon.R
import io.github.landwarderer.futon.core.ui.AlertDialogFragment
import io.github.landwarderer.futon.databinding.DialogSyncRotatePasswordBinding

class SyncPasswordRotateDialogFragment : AlertDialogFragment<DialogSyncRotatePasswordBinding>(),
	DialogInterface.OnClickListener {

	override fun onCreateViewBinding(
		inflater: LayoutInflater,
		container: ViewGroup?,
	) = DialogSyncRotatePasswordBinding.inflate(inflater, container, false)

	override fun onBuildDialog(builder: MaterialAlertDialogBuilder): MaterialAlertDialogBuilder {
		return super.onBuildDialog(builder)
			.setTitle(R.string.sync_change_password)
			.setPositiveButton(android.R.string.ok, this)
			.setNegativeButton(android.R.string.cancel, null)
	}

	override fun onClick(dialog: DialogInterface, which: Int) {
		if (which == DialogInterface.BUTTON_POSITIVE) {
			val binding = requireViewBinding()
			val oldPwd = binding.editOldPassword.text?.toString().orEmpty()
			val newPwd = binding.editNewPassword.text?.toString().orEmpty()
			val confirmPwd = binding.editConfirmPassword.text?.toString().orEmpty()
			parentFragmentManager.setFragmentResult(
				REQUEST_KEY,
				bundleOf(
					KEY_OLD_PASSWORD to oldPwd,
					KEY_NEW_PASSWORD to newPwd,
					KEY_CONFIRM_PASSWORD to confirmPwd,
				),
			)
		}
		dialog.dismiss()
	}

	companion object {
		private const val TAG = "SyncPasswordRotateDialog"
		const val REQUEST_KEY = "sync_rotate_password"
		const val KEY_OLD_PASSWORD = "old_password"
		const val KEY_NEW_PASSWORD = "new_password"
		const val KEY_CONFIRM_PASSWORD = "confirm_password"

		fun show(fm: FragmentManager) = SyncPasswordRotateDialogFragment().show(fm, TAG)
	}
}
