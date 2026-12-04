package io.github.landwarderer.futon.sync.ui

import android.content.DialogInterface
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.ViewGroup
import android.view.WindowManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koitharu.kotatsu.parsers.util.runCatchingCancellable
import io.github.landwarderer.futon.R
import io.github.landwarderer.futon.core.ui.AlertDialogFragment
import io.github.landwarderer.futon.core.util.ext.getDisplayMessage
import io.github.landwarderer.futon.databinding.DialogSyncRestoreRecoveryBinding
import io.github.landwarderer.futon.sync.crypto.ZeroKnowledgeCrypto
import io.github.landwarderer.futon.sync.data.SyncServerApi
import io.github.landwarderer.futon.sync.domain.ZeroKnowledgeSyncRepository
import javax.inject.Inject

@AndroidEntryPoint
class SyncRecoveryRestoreDialogFragment : AlertDialogFragment<DialogSyncRestoreRecoveryBinding>() {

	@Inject
	lateinit var crypto: ZeroKnowledgeCrypto

	@Inject
	lateinit var syncRepository: ZeroKnowledgeSyncRepository

	private var kitUri: Uri? = null
	private var vaultUri: Uri? = null

	private val pickKitLauncher = registerForActivityResult(
		ActivityResultContracts.OpenDocument(),
	) { uri ->
		if (uri != null) {
			kitUri = uri
			viewBinding?.textKitStatus?.text = uri.lastPathSegment ?: getString(R.string.sync_recovery_file_selected)
		}
	}

	private val pickVaultLauncher = registerForActivityResult(
		ActivityResultContracts.OpenDocument(),
	) { uri ->
		if (uri != null) {
			vaultUri = uri
			viewBinding?.textVaultStatus?.text = uri.lastPathSegment ?: getString(R.string.sync_recovery_file_selected)
		}
	}

	override fun onCreateViewBinding(
		inflater: LayoutInflater,
		container: ViewGroup?,
	) = DialogSyncRestoreRecoveryBinding.inflate(inflater, container, false)

	override fun onBuildDialog(builder: MaterialAlertDialogBuilder): MaterialAlertDialogBuilder {
		return super.onBuildDialog(builder)
			.setTitle(R.string.sync_import_recovery_key)
			.setPositiveButton(R.string.sync_recovery_restore_action, null)
			.setNegativeButton(android.R.string.cancel, null)
	}

	override fun onViewBindingCreated(
		binding: DialogSyncRestoreRecoveryBinding,
		savedInstanceState: Bundle?,
	) {
		super.onViewBindingCreated(binding, savedInstanceState)
		binding.buttonPickKit.setOnClickListener {
			pickKitLauncher.launch(arrayOf("application/json", "*/*"))
		}
		binding.buttonPickVault.setOnClickListener {
			pickVaultLauncher.launch(arrayOf("application/octet-stream", "*/*"))
		}
	}

	override fun onStart() {
		super.onStart()
		dialog?.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
		(dialog as? AlertDialog)?.getButton(DialogInterface.BUTTON_POSITIVE)?.setOnClickListener {
			performRestore()
		}
	}

	private fun performRestore() {
		val binding = requireViewBinding()
		val currentKitUri = kitUri
		val currentVaultUri = vaultUri
		val code = binding.editRecoveryCode.text?.toString().orEmpty()
		if (currentKitUri == null || currentVaultUri == null || code.isBlank()) {
			binding.textError.setText(R.string.sync_recovery_restore_missing_inputs)
			binding.textError.isVisible = true
			return
		}
		binding.textError.isVisible = false
		val positiveButton = (dialog as? AlertDialog)?.getButton(DialogInterface.BUTTON_POSITIVE)
		positiveButton?.isEnabled = false
		val isMerge = binding.checkMerge.isChecked

		lifecycleScope.launch {
			runCatchingCancellable {
				withContext(Dispatchers.IO) {
					val kitBytes = readUriBounded(currentKitUri, MAX_KIT_BYTES)
					val vaultBytes = readUriBounded(currentVaultUri, SyncServerApi.MAX_VAULT_BYTES)
					val recoveryKey = crypto.parseRecoveryCode(code)
					var vaultKey: ByteArray? = null
					try {
						val (doc, recoveredKey) = crypto.importRecoveryKit(
							recoveryKitJson = kitBytes.toString(Charsets.UTF_8),
							recoveryKey = recoveryKey,
						)
						vaultKey = recoveredKey
						syncRepository.decryptAndRestoreSnapshotBytes(
							encryptedBlob = vaultBytes,
							vaultKey = recoveredKey,
							userId = doc.userId,
							isMerge = isMerge,
						)
					} finally {
						recoveryKey.fill(0)
						vaultKey?.fill(0)
					}
				}
			}.onSuccess {
				parentFragmentManager.setFragmentResult(REQUEST_KEY, bundleOf(KEY_RESTORED to true))
				dismiss()
			}.onFailure { e ->
				positiveButton?.isEnabled = true
				binding.textError.text = e.getDisplayMessage(resources)
				binding.textError.isVisible = true
			}
		}
	}

	private fun readUriBounded(uri: Uri, maxBytes: Int): ByteArray {
		val stream = requireContext().contentResolver.openInputStream(uri)
			?: throw IllegalStateException("Unable to open selected file")
		return stream.use { input ->
			val buffer = java.io.ByteArrayOutputStream()
			val chunk = ByteArray(8192)
			var total = 0
			while (true) {
				val n = input.read(chunk)
				if (n <= 0) break
				total += n
				require(total <= maxBytes) { "Selected file exceeds $maxBytes byte limit" }
				buffer.write(chunk, 0, n)
			}
			buffer.toByteArray()
		}
	}

	companion object {
		private const val TAG = "SyncRecoveryRestoreDialog"
		private const val MAX_KIT_BYTES = 1024 * 1024
		const val REQUEST_KEY = "sync_recovery_restore"
		const val KEY_RESTORED = "restored"

		fun show(fm: FragmentManager) = SyncRecoveryRestoreDialogFragment().show(fm, TAG)
	}
}
