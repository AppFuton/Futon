package io.github.landwarderer.futon.settings

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.format.DateUtils
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.FragmentResultListener
import androidx.preference.Preference
import androidx.preference.SwitchPreferenceCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koitharu.kotatsu.parsers.util.runCatchingCancellable
import io.github.landwarderer.futon.R
import io.github.landwarderer.futon.core.ui.BasePreferenceFragment
import io.github.landwarderer.futon.core.util.ext.getDisplayMessage
import io.github.landwarderer.futon.core.util.ext.observe
import io.github.landwarderer.futon.core.util.ext.printStackTraceDebug
import io.github.landwarderer.futon.core.util.ext.viewLifecycleScope
import io.github.landwarderer.futon.sync.crypto.SyncSessionState
import io.github.landwarderer.futon.sync.crypto.VaultKeyStore
import io.github.landwarderer.futon.sync.data.SyncServerApi
import io.github.landwarderer.futon.sync.data.SyncSettings
import io.github.landwarderer.futon.sync.domain.ConflictResolution
import io.github.landwarderer.futon.sync.domain.SyncAccountRepository
import io.github.landwarderer.futon.sync.domain.SyncController
import io.github.landwarderer.futon.sync.domain.VaultSyncOutcome
import io.github.landwarderer.futon.sync.domain.ZeroKnowledgeSyncRepository
import io.github.landwarderer.futon.sync.ui.CredentialUnlockHelper
import io.github.landwarderer.futon.sync.ui.SyncAuthActivity
import io.github.landwarderer.futon.sync.ui.SyncConflictDialogFragment
import io.github.landwarderer.futon.sync.ui.SyncHostDialogFragment
import io.github.landwarderer.futon.sync.ui.SyncPasswordRotateDialogFragment
import io.github.landwarderer.futon.sync.ui.SyncRecoveryKitDialogFragment
import io.github.landwarderer.futon.sync.ui.SyncRecoveryRestoreDialogFragment
import javax.inject.Inject

@AndroidEntryPoint
class SyncSettingsFragment : BasePreferenceFragment(R.string.sync_settings),
	FragmentResultListener,
	Preference.OnPreferenceChangeListener {

	private val saveEncryptedVaultCall = registerForActivityResult(
		ActivityResultContracts.CreateDocument("application/octet-stream"),
	) { uri ->
		if (uri != null) {
			exportEncryptedVaultFile(uri)
		}
	}

	@Inject
	lateinit var syncSettings: SyncSettings

	@Inject
	lateinit var vaultKeyStore: VaultKeyStore

	@Inject
	lateinit var syncController: SyncController

	@Inject
	lateinit var accountRepository: SyncAccountRepository

	@Inject
	lateinit var syncRepository: ZeroKnowledgeSyncRepository

	@Inject
	lateinit var syncServerApi: SyncServerApi

	override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
		addPreferencesFromResource(R.xml.pref_sync)
		findPreference<SwitchPreferenceCompat>(KEY_AUTO_SYNC)?.onPreferenceChangeListener = this
		findPreference<SwitchPreferenceCompat>(KEY_BIOMETRIC_UNLOCK)?.onPreferenceChangeListener = this
	}

	override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
		super.onViewCreated(view, savedInstanceState)
		childFragmentManager.setFragmentResultListener(SyncHostDialogFragment.REQUEST_KEY, viewLifecycleOwner, this)
		childFragmentManager.setFragmentResultListener(SyncConflictDialogFragment.REQUEST_KEY, viewLifecycleOwner, this)
		childFragmentManager.setFragmentResultListener(
			SyncPasswordRotateDialogFragment.REQUEST_KEY,
			viewLifecycleOwner,
			this,
		)
		childFragmentManager.setFragmentResultListener(
			SyncRecoveryRestoreDialogFragment.REQUEST_KEY,
			viewLifecycleOwner,
			this,
		)

		combine(
			vaultKeyStore.sessionState,
			syncController.observeSyncStatus(),
		) { state, isSyncing ->
			state to isSyncing
		}.observe(viewLifecycleOwner) { (state, isSyncing) ->
			bindState(state, isSyncing)
		}
	}

	override fun onPreferenceChange(preference: Preference, newValue: Any?): Boolean {
		val enabled = newValue as? Boolean ?: return false
		return when (preference.key) {
			KEY_AUTO_SYNC -> {
				vaultKeyStore.autoSyncEnabled = enabled
				if (enabled && vaultKeyStore.isSignedIn()) {
					viewLifecycleScope.launch { syncController.requestDeltaSync() }
				}
				true
			}

			KEY_BIOMETRIC_UNLOCK -> {
				vaultKeyStore.biometricUnlockEnabled = enabled
				true
			}

			else -> false
		}
	}

	override fun onPreferenceTreeClick(preference: Preference): Boolean {
		return when (preference.key) {
			KEY_ACCOUNT -> {
				if (vaultKeyStore.isSignedIn()) {
					confirmSignOut()
				} else {
					startActivity(Intent(requireContext(), SyncAuthActivity::class.java))
				}
				true
			}

			SyncSettings.KEY_SYNC_URL -> {
				SyncHostDialogFragment.show(childFragmentManager, vaultKeyStore.syncUrl)
				true
			}

			KEY_TEST_CONNECTION -> {
				testServerHealth()
				true
			}

			KEY_CONFLICT -> {
				SyncConflictDialogFragment.show(childFragmentManager)
				true
			}

			KEY_SYNC_NOW -> {
				triggerManualSync()
				true
			}

			KEY_UPLOAD_SNAPSHOT -> {
				uploadSnapshot()
				true
			}

			KEY_RESTORE_SNAPSHOT -> {
				runWithUnlockGate { confirmRestoreSnapshot() }
				true
			}

			KEY_CHANGE_PASSWORD -> {
				runWithUnlockGate { SyncPasswordRotateDialogFragment.show(childFragmentManager) }
				true
			}

			KEY_EXPORT_RECOVERY -> {
				runWithUnlockGate { showRecoveryKit() }
				true
			}

			KEY_EXPORT_VAULT_FILE -> {
				runWithUnlockGate { saveEncryptedVaultCall.launch("futon-backup.futon-vault") }
				true
			}

			KEY_IMPORT_RECOVERY -> {
				SyncRecoveryRestoreDialogFragment.show(childFragmentManager)
				true
			}

			else -> super.onPreferenceTreeClick(preference)
		}
	}

	override fun onFragmentResult(requestKey: String, result: Bundle) {
		when (requestKey) {
			SyncHostDialogFragment.REQUEST_KEY -> bindState(vaultKeyStore.sessionState.value, false)

			SyncConflictDialogFragment.REQUEST_KEY -> {
				val name = result.getString(SyncConflictDialogFragment.KEY_RESOLUTION) ?: return
				val resolution = ConflictResolution.valueOf(name)
				resolveConflict(resolution)
			}

			SyncPasswordRotateDialogFragment.REQUEST_KEY -> {
				val oldPwd = result.getString(SyncPasswordRotateDialogFragment.KEY_OLD_PASSWORD).orEmpty()
				val newPwd = result.getString(SyncPasswordRotateDialogFragment.KEY_NEW_PASSWORD).orEmpty()
				val confirmPwd = result.getString(SyncPasswordRotateDialogFragment.KEY_CONFIRM_PASSWORD).orEmpty()
				rotatePassword(oldPwd, newPwd, confirmPwd)
			}

			SyncRecoveryRestoreDialogFragment.REQUEST_KEY -> {
				if (result.getBoolean(SyncRecoveryRestoreDialogFragment.KEY_RESTORED, false)) {
					Snackbar.make(listView, R.string.sync_recovery_restored, Snackbar.LENGTH_SHORT).show()
				}
			}
		}
	}

	private fun bindState(state: SyncSessionState, isSyncing: Boolean) {
		val signedIn = state.isSignedIn
		findPreference<Preference>(KEY_ACCOUNT)?.apply {
			title = getString(if (signedIn) R.string.sync_sign_out else R.string.sync_sign_in)
			summary = if (signedIn && state.email != null) {
				getString(R.string.sync_signed_in_as, state.email)
			} else {
				getString(R.string.sync_not_signed_in)
			}
		}
		findPreference<Preference>(SyncSettings.KEY_SYNC_URL)?.summary = state.syncUrl
		findPreference<Preference>(KEY_STATUS)?.summary = buildStatusSummary(state, isSyncing)
		findPreference<Preference>(KEY_CONFLICT)?.apply {
			val conflict = state.conflict
			isVisible = conflict != null
			if (conflict != null) {
				summary = getString(R.string.sync_conflict_summary, conflict.expectedVersion)
			}
		}
		findPreference<SwitchPreferenceCompat>(KEY_AUTO_SYNC)?.apply {
			isEnabled = signedIn
			isChecked = state.autoSyncEnabled
		}
		findPreference<SwitchPreferenceCompat>(KEY_BIOMETRIC_UNLOCK)?.apply {
			isEnabled = signedIn && CredentialUnlockHelper.canAuthenticateWithBiometricOrDevice(requireContext())
			isChecked = state.biometricUnlockEnabled
		}
		listOf(
			KEY_SYNC_NOW,
			KEY_UPLOAD_SNAPSHOT,
			KEY_RESTORE_SNAPSHOT,
			KEY_CHANGE_PASSWORD,
			KEY_EXPORT_RECOVERY,
			KEY_EXPORT_VAULT_FILE,
		).forEach { key ->
			findPreference<Preference>(key)?.isEnabled = signedIn
		}
	}

	private fun buildStatusSummary(state: SyncSessionState, isSyncing: Boolean): String {
		if (!state.isSignedIn) return getString(R.string.sync_not_signed_in)
		if (isSyncing) return getString(R.string.sync_status_syncing)
		if (!state.lastError.isNullOrBlank()) return state.lastError
		if (state.lastSyncTimestamp <= 0L) return getString(R.string.sync_status_never)
		val rel = DateUtils.getRelativeTimeSpanString(
			state.lastSyncTimestamp,
			System.currentTimeMillis(),
			DateUtils.MINUTE_IN_MILLIS,
		).toString()
		return if (state.snapshotVersion > 0L) {
			getString(R.string.sync_status_version, state.snapshotVersion, rel)
		} else {
			getString(R.string.sync_status_idle, rel)
		}
	}

	private fun runWithUnlockGate(action: () -> Unit) {
		if (!vaultKeyStore.biometricUnlockEnabled) {
			action()
			return
		}
		viewLifecycleScope.launch {
			val ok = CredentialUnlockHelper.authenticate(
				activity = requireActivity(),
				title = getString(R.string.sync_auth_verify_title),
				subtitle = getString(R.string.sync_auth_verify_subtitle),
			)
			if (ok) {
				action()
			}
		}
	}

	private fun confirmSignOut() {
		MaterialAlertDialogBuilder(requireContext())
			.setTitle(R.string.sync_sign_out)
			.setMessage(R.string.sync_sign_out_confirm)
			.setPositiveButton(R.string.sync_sign_out) { _, _ ->
				syncController.onSignedOut()
				accountRepository.signOut()
			}
			.setNegativeButton(android.R.string.cancel, null)
			.show()
	}

	private fun testServerHealth() {
		viewLifecycleScope.launch {
			val message = withContext(Dispatchers.IO) {
				runCatchingCancellable {
					val health = syncServerApi.health(vaultKeyStore.syncUrl)
					getString(R.string.sync_server_healthy, health.version)
				}.getOrElse {
					it.printStackTraceDebug()
					it.getDisplayMessage(resources)
				}
			}
			Snackbar.make(listView, message, Snackbar.LENGTH_SHORT).show()
		}
	}

	private fun triggerManualSync() {
		viewLifecycleScope.launch {
			runCatchingCancellable {
				val outcome = syncRepository.syncAll(includeVaultSnapshot = true)
				val msg = when (outcome) {
					is VaultSyncOutcome.Success -> getString(R.string.sync_snapshot_uploaded, outcome.version)
					VaultSyncOutcome.UpToDate -> getString(R.string.sync_snapshot_up_to_date)
					is VaultSyncOutcome.Conflict -> getString(R.string.sync_conflict_summary, outcome.expectedVersion)
					VaultSyncOutcome.NoRemoteSnapshot -> getString(R.string.sync_snapshot_none)
				}
				Snackbar.make(listView, msg, Snackbar.LENGTH_SHORT).show()
			}.onFailure {
				it.printStackTraceDebug()
				Snackbar.make(listView, it.getDisplayMessage(resources), Snackbar.LENGTH_LONG).show()
			}
		}
	}

	private fun uploadSnapshot() {
		viewLifecycleScope.launch {
			runCatchingCancellable {
				when (val outcome = syncRepository.uploadVaultSnapshot()) {
					is VaultSyncOutcome.Success -> Snackbar.make(
						listView,
						getString(R.string.sync_snapshot_uploaded, outcome.version),
						Snackbar.LENGTH_SHORT,
					).show()

					is VaultSyncOutcome.Conflict -> SyncConflictDialogFragment.show(childFragmentManager)
					else -> Unit
				}
			}.onFailure {
				it.printStackTraceDebug()
				Snackbar.make(listView, it.getDisplayMessage(resources), Snackbar.LENGTH_LONG).show()
			}
		}
	}

	private fun confirmRestoreSnapshot() {
		val items = arrayOf(
			getString(R.string.sync_restore_mode_merge),
			getString(R.string.sync_restore_mode_replace),
		)
		MaterialAlertDialogBuilder(requireContext())
			.setTitle(R.string.sync_restore_mode_title)
			.setItems(items) { _, which ->
				restoreSnapshot(isMerge = which == 0)
			}
			.setNegativeButton(android.R.string.cancel, null)
			.show()
	}

	private fun restoreSnapshot(isMerge: Boolean) {
		viewLifecycleScope.launch {
			runCatchingCancellable {
				val msg = when (val outcome = syncRepository.downloadAndRestoreVaultSnapshot(isMerge = isMerge, forceDownload = true)) {
					is VaultSyncOutcome.Success -> getString(R.string.sync_snapshot_restored, outcome.version)
					VaultSyncOutcome.UpToDate -> getString(R.string.sync_snapshot_up_to_date)
					VaultSyncOutcome.NoRemoteSnapshot -> getString(R.string.sync_snapshot_none)
					is VaultSyncOutcome.Conflict -> getString(R.string.sync_conflict_summary, outcome.expectedVersion)
				}
				Snackbar.make(listView, msg, Snackbar.LENGTH_SHORT).show()
			}.onFailure {
				it.printStackTraceDebug()
				Snackbar.make(listView, it.getDisplayMessage(resources), Snackbar.LENGTH_LONG).show()
			}
		}
	}

	private fun resolveConflict(resolution: ConflictResolution) {
		viewLifecycleScope.launch {
			runCatchingCancellable {
				when (val outcome = syncRepository.resolveConflict(resolution)) {
					is VaultSyncOutcome.Success -> Snackbar.make(
						listView,
						getString(R.string.sync_snapshot_uploaded, outcome.version),
						Snackbar.LENGTH_SHORT,
					).show()

					else -> Unit
				}
			}.onFailure {
				it.printStackTraceDebug()
				Snackbar.make(listView, it.getDisplayMessage(resources), Snackbar.LENGTH_LONG).show()
			}
		}
	}

	private fun rotatePassword(oldPwd: String, newPwd: String, confirmPwd: String) {
		if (newPwd.length < 8) {
			Snackbar.make(listView, R.string.sync_password_too_short_register, Snackbar.LENGTH_SHORT).show()
			return
		}
		if (newPwd != confirmPwd) {
			Snackbar.make(listView, R.string.sync_passwords_do_not_match, Snackbar.LENGTH_SHORT).show()
			return
		}
		viewLifecycleScope.launch {
			runCatchingCancellable {
				val oldChars = oldPwd.toCharArray()
				val newChars = newPwd.toCharArray()
				try {
					withContext(Dispatchers.IO) {
						accountRepository.rotateMasterPassword(oldChars, newChars)
					}
				} finally {
					oldChars.fill('\u0000')
					newChars.fill('\u0000')
				}
				Snackbar.make(listView, R.string.sync_password_rotated, Snackbar.LENGTH_SHORT).show()
			}.onFailure {
				it.printStackTraceDebug()
				Snackbar.make(listView, it.getDisplayMessage(resources), Snackbar.LENGTH_LONG).show()
			}
		}
	}

	private fun showRecoveryKit() {
		runCatchingCancellable {
			val (code, kitJson) = accountRepository.generateRecoveryKit()
			SyncRecoveryKitDialogFragment.show(childFragmentManager, code, kitJson)
		}.onFailure {
			it.printStackTraceDebug()
			Snackbar.make(listView, it.getDisplayMessage(resources), Snackbar.LENGTH_LONG).show()
		}
	}

	private fun exportEncryptedVaultFile(uri: Uri) {
		viewLifecycleScope.launch {
			runCatchingCancellable {
				val blob = syncRepository.exportEncryptedSnapshotBytes()
				withContext(Dispatchers.IO) {
					val output = requireContext().contentResolver.openOutputStream(uri)
						?: throw IllegalStateException("Unable to open output file")
					output.use { it.write(blob) }
				}
				Snackbar.make(listView, R.string.sync_vault_file_saved, Snackbar.LENGTH_SHORT).show()
			}.onFailure {
				it.printStackTraceDebug()
				Snackbar.make(listView, it.getDisplayMessage(resources), Snackbar.LENGTH_LONG).show()
			}
		}
	}

	private companion object {
		const val KEY_ACCOUNT = "sync_account"
		const val KEY_STATUS = "sync_status"
		const val KEY_CONFLICT = "sync_conflict"
		const val KEY_TEST_CONNECTION = "sync_test_connection"
		const val KEY_AUTO_SYNC = "sync_auto"
		const val KEY_SYNC_NOW = "sync_now"
		const val KEY_UPLOAD_SNAPSHOT = "sync_upload_snapshot"
		const val KEY_RESTORE_SNAPSHOT = "sync_restore_snapshot"
		const val KEY_BIOMETRIC_UNLOCK = "sync_biometric_unlock"
		const val KEY_CHANGE_PASSWORD = "sync_change_password"
		const val KEY_EXPORT_RECOVERY = "sync_export_recovery"
		const val KEY_EXPORT_VAULT_FILE = "sync_export_vault_file"
		const val KEY_IMPORT_RECOVERY = "sync_import_recovery"
	}
}
