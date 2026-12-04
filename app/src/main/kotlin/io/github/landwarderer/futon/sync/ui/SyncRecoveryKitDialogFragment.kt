package io.github.landwarderer.futon.sync.ui

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.DialogInterface
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.view.LayoutInflater
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.FragmentManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.landwarderer.futon.R
import io.github.landwarderer.futon.core.ui.AlertDialogFragment
import io.github.landwarderer.futon.core.util.ext.withArgs
import io.github.landwarderer.futon.databinding.DialogSyncRecoveryKitBinding

class SyncRecoveryKitDialogFragment : AlertDialogFragment<DialogSyncRecoveryKitBinding>() {

	private val saveKitCall = registerForActivityResult(
		ActivityResultContracts.CreateDocument("application/json"),
	) { uri ->
		val kitJson = arguments?.getString(KEY_KIT_JSON) ?: return@registerForActivityResult
		if (uri != null) {
			requireContext().contentResolver.openOutputStream(uri)?.use { out ->
				out.write(kitJson.toByteArray(Charsets.UTF_8))
			}
			Toast.makeText(requireContext(), R.string.sync_recovery_saved, Toast.LENGTH_SHORT).show()
		}
	}

	override fun onCreateViewBinding(
		inflater: LayoutInflater,
		container: ViewGroup?,
	) = DialogSyncRecoveryKitBinding.inflate(inflater, container, false)

	override fun onBuildDialog(builder: MaterialAlertDialogBuilder): MaterialAlertDialogBuilder {
		val code = arguments?.getString(KEY_CODE).orEmpty()
		return super.onBuildDialog(builder)
			.setTitle(R.string.sync_recovery_title)
			.setPositiveButton(android.R.string.copy) { _, _ ->
				val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
				val clip = ClipData.newPlainText(getString(R.string.sync_recovery_title), code).apply {
					if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
						description.extras = PersistableBundle().apply {
							val key = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
								ClipDescription.EXTRA_IS_SENSITIVE
							} else {
								"android.content.extra.IS_SENSITIVE"
							}
							putBoolean(key, true)
						}
					}
				}
				cm.setPrimaryClip(clip)
				Toast.makeText(requireContext(), R.string.sync_recovery_copied, Toast.LENGTH_SHORT).show()
			}
			.setNeutralButton(R.string.sync_recovery_save_kit, null)
			.setNegativeButton(R.string.close, null)
	}

	override fun onStart() {
		super.onStart()
		dialog?.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
		(dialog as? AlertDialog)?.getButton(DialogInterface.BUTTON_NEUTRAL)?.setOnClickListener {
			saveKitCall.launch("futon-recovery-kit.json")
		}
	}

	override fun onViewBindingCreated(
		binding: DialogSyncRecoveryKitBinding,
		savedInstanceState: Bundle?,
	) {
		super.onViewBindingCreated(binding, savedInstanceState)
		binding.textRecoveryCode.text = arguments?.getString(KEY_CODE).orEmpty()
	}

	companion object {
		private const val TAG = "SyncRecoveryKitDialog"
		private const val KEY_CODE = "code"
		private const val KEY_KIT_JSON = "kit_json"

		fun show(fm: FragmentManager, code: String, kitJson: String) =
			SyncRecoveryKitDialogFragment().withArgs(2) {
				putString(KEY_CODE, code)
				putString(KEY_KIT_JSON, kitJson)
			}.show(fm, TAG)
	}
}
