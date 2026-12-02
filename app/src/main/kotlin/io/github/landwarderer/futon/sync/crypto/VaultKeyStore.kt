package io.github.landwarderer.futon.sync.crypto

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.landwarderer.futon.R
import io.github.landwarderer.futon.core.util.ext.printStackTraceDebug
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.koitharu.kotatsu.parsers.util.runCatchingCancellable
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

data class SyncConflictInfo(
	val expectedVersion: Long,
	val detectedAt: Long,
	val message: String,
)

data class SyncSessionState(
	val isSignedIn: Boolean = false,
	val isUnlocked: Boolean = false,
	val email: String? = null,
	val userId: String? = null,
	val syncUrl: String = "",
	val autoSyncEnabled: Boolean = true,
	val biometricUnlockEnabled: Boolean = false,
	val snapshotVersion: Long = 0L,
	val lastSyncTimestamp: Long = 0L,
	val itemsSinceTimestamp: Long = 0L,
	val conflict: SyncConflictInfo? = null,
	val lastError: String? = null,
)

/**
 * Manages the active sync session, Keystore-wrapped Vault Key & JWT, and live sync state.
 * Master Password and Master Key are never persisted.
 */
@Singleton
class VaultKeyStore @Inject constructor(
	@ApplicationContext context: Context,
	private val keystoreCipher: AndroidKeystoreCipher,
) {

	private val prefs: SharedPreferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
	private val defaultSyncUrl = context.resources.getStringArray(R.array.sync_url_list).first()
	private val cachedVaultKey = AtomicReference<ByteArray?>(null)
	private val cachedToken = AtomicReference<String?>(null)

	private val _sessionState = MutableStateFlow(readSessionStateLocked())
	val sessionState: StateFlow<SyncSessionState> = _sessionState.asStateFlow()

	var syncUrl: String
		get() {
			val stored = prefs.getString(KEY_SYNC_URL, null)?.trim()?.trimEnd('/')
			return if (!stored.isNullOrBlank() && stored.startsWith("https://", ignoreCase = true)) {
				stored
			} else {
				defaultSyncUrl
			}
		}
		set(value) {
			val normalized = value.trim().trimEnd('/')
			require(normalized.startsWith("https://", ignoreCase = true)) {
				"Sync server URL must use HTTPS"
			}
			prefs.edit { putString(KEY_SYNC_URL, normalized) }
			refreshState()
		}

	var autoSyncEnabled: Boolean
		get() = prefs.getBoolean(KEY_AUTO_SYNC, true)
		set(value) {
			prefs.edit { putBoolean(KEY_AUTO_SYNC, value) }
			refreshState()
		}

	var biometricUnlockEnabled: Boolean
		get() = prefs.getBoolean(KEY_BIOMETRIC_UNLOCK, false)
		set(value) {
			prefs.edit { putBoolean(KEY_BIOMETRIC_UNLOCK, value) }
			refreshState()
		}

	var snapshotVersion: Long
		get() = prefs.getLong(KEY_SNAPSHOT_VERSION, 0L)
		set(value) {
			prefs.edit { putLong(KEY_SNAPSHOT_VERSION, value) }
			refreshState()
		}

	var itemsSinceTimestamp: Long
		get() = prefs.getLong(KEY_ITEMS_SINCE_TS, 0L)
		set(value) {
			prefs.edit { putLong(KEY_ITEMS_SINCE_TS, value) }
			refreshState()
		}

	var lastLocalPushTimestamp: Long
		get() = prefs.getLong(KEY_LAST_LOCAL_PUSH_TS, 0L)
		set(value) {
			prefs.edit { putLong(KEY_LAST_LOCAL_PUSH_TS, value) }
		}

	var lastSyncTimestamp: Long
		get() = prefs.getLong(KEY_LAST_SYNC_TS, 0L)
		set(value) {
			prefs.edit { putLong(KEY_LAST_SYNC_TS, value) }
			refreshState()
		}

	fun saveSession(
		syncUrl: String,
		userId: String,
		email: String,
		token: String,
		vaultKey: ByteArray,
	) {
		val vaultKeyCopy = vaultKey.copyOf()
		val wrappedVaultKey = keystoreCipher.encrypt(vaultKeyCopy)
		val wrappedToken = keystoreCipher.encrypt(token.toByteArray(Charsets.UTF_8))
		cachedVaultKey.getAndSet(vaultKeyCopy)?.fill(0)
		cachedToken.set(token)
		prefs.edit {
			putString(KEY_SYNC_URL, syncUrl.trim().trimEnd('/'))
			putString(KEY_USER_ID, userId)
			putString(KEY_EMAIL, email)
			putString(KEY_VAULT_KEY_ENC, wrappedVaultKey)
			putString(KEY_JWT_ENC, wrappedToken)
			remove(KEY_CONFLICT_VERSION)
			remove(KEY_CONFLICT_TIME)
			remove(KEY_CONFLICT_MESSAGE)
			remove(KEY_LAST_ERROR)
		}
		refreshState()
	}

	fun getUserId(): String? = prefs.getString(KEY_USER_ID, null)?.takeIf { it.isNotBlank() }

	fun getEmail(): String? = prefs.getString(KEY_EMAIL, null)?.takeIf { it.isNotBlank() }

	fun isSignedIn(): Boolean = getUserId() != null && prefs.contains(KEY_JWT_ENC) && prefs.contains(KEY_VAULT_KEY_ENC)

	fun getToken(): String? {
		cachedToken.get()?.let { return it }
		val enc = prefs.getString(KEY_JWT_ENC, null) ?: return null
		return runCatchingCancellable {
			keystoreCipher.decrypt(enc).toString(Charsets.UTF_8)
		}.onSuccess {
			cachedToken.set(it)
		}.onFailure {
			it.printStackTraceDebug()
			handleKeystoreDecryptFailure()
		}.getOrNull()
	}

	fun getVaultKey(): ByteArray? {
		cachedVaultKey.get()?.let { return it.copyOf() }
		val enc = prefs.getString(KEY_VAULT_KEY_ENC, null) ?: return null
		return runCatchingCancellable {
			keystoreCipher.decrypt(enc)
		}.onSuccess { decrypted ->
			cachedVaultKey.getAndSet(decrypted.copyOf())?.fill(0)
			refreshState()
		}.onFailure {
			it.printStackTraceDebug()
			handleKeystoreDecryptFailure()
		}.getOrNull()
	}

	fun getKnownBookmarkIds(): Set<String> =
		prefs.getStringSet(KEY_KNOWN_BOOKMARKS, emptySet()).orEmpty().toSet()

	fun saveKnownBookmarkIds(ids: Set<String>) {
		prefs.edit { putStringSet(KEY_KNOWN_BOOKMARKS, ids.toSet()) }
	}

	fun updateToken(token: String) {
		val wrappedToken = keystoreCipher.encrypt(token.toByteArray(Charsets.UTF_8))
		cachedToken.set(token)
		prefs.edit {
			putString(KEY_JWT_ENC, wrappedToken)
			remove(KEY_LAST_ERROR)
		}
		refreshState()
	}

	fun setConflict(conflict: SyncConflictInfo?) {
		prefs.edit {
			if (conflict == null) {
				remove(KEY_CONFLICT_VERSION)
				remove(KEY_CONFLICT_TIME)
				remove(KEY_CONFLICT_MESSAGE)
			} else {
				putLong(KEY_CONFLICT_VERSION, conflict.expectedVersion)
				putLong(KEY_CONFLICT_TIME, conflict.detectedAt)
				putString(KEY_CONFLICT_MESSAGE, conflict.message)
			}
		}
		refreshState()
	}

	fun setLastError(message: String?) {
		prefs.edit {
			if (message == null) remove(KEY_LAST_ERROR) else putString(KEY_LAST_ERROR, message)
		}
		refreshState()
	}

	fun lockInMemory() {
		cachedVaultKey.getAndSet(null)?.fill(0)
		refreshState()
	}

	fun clearSession() {
		cachedVaultKey.getAndSet(null)?.fill(0)
		cachedToken.set(null)
		prefs.edit {
			remove(KEY_USER_ID)
			remove(KEY_EMAIL)
			remove(KEY_VAULT_KEY_ENC)
			remove(KEY_JWT_ENC)
			remove(KEY_SNAPSHOT_VERSION)
			remove(KEY_ITEMS_SINCE_TS)
			remove(KEY_LAST_LOCAL_PUSH_TS)
			remove(KEY_LAST_SYNC_TS)
			remove(KEY_KNOWN_BOOKMARKS)
			remove(KEY_CONFLICT_VERSION)
			remove(KEY_CONFLICT_TIME)
			remove(KEY_CONFLICT_MESSAGE)
			remove(KEY_LAST_ERROR)
		}
		runCatchingCancellable { keystoreCipher.deleteKey() }.onFailure { it.printStackTraceDebug() }
		refreshState()
	}

	private fun handleKeystoreDecryptFailure() {
		clearSession()
		setLastError("Sync credentials could not be unlocked on this device. Please sign in again.")
	}

	private fun refreshState() {
		_sessionState.value = readSessionStateLocked()
	}

	private fun readSessionStateLocked(): SyncSessionState {
		val conflictVersion = prefs.getLong(KEY_CONFLICT_VERSION, -1L)
		val conflict = if (conflictVersion >= 0L) {
			SyncConflictInfo(
				expectedVersion = conflictVersion,
				detectedAt = prefs.getLong(KEY_CONFLICT_TIME, 0L),
				message = prefs.getString(KEY_CONFLICT_MESSAGE, null).orEmpty(),
			)
		} else {
			null
		}
		val signedIn = isSignedIn()
		return SyncSessionState(
			isSignedIn = signedIn,
			isUnlocked = signedIn && (cachedVaultKey.get() != null || prefs.contains(KEY_VAULT_KEY_ENC)),
			email = getEmail(),
			userId = getUserId(),
			syncUrl = syncUrl,
			autoSyncEnabled = autoSyncEnabled,
			biometricUnlockEnabled = biometricUnlockEnabled,
			snapshotVersion = snapshotVersion,
			lastSyncTimestamp = lastSyncTimestamp,
			itemsSinceTimestamp = itemsSinceTimestamp,
			conflict = conflict,
			lastError = prefs.getString(KEY_LAST_ERROR, null),
		)
	}

	private companion object {
		const val PREFS_NAME = "futon_sync_vault"
		const val KEY_SYNC_URL = "sync_url"
		const val KEY_USER_ID = "user_id"
		const val KEY_EMAIL = "email"
		const val KEY_VAULT_KEY_ENC = "vault_key_enc"
		const val KEY_JWT_ENC = "jwt_enc"
		const val KEY_SNAPSHOT_VERSION = "snapshot_version"
		const val KEY_ITEMS_SINCE_TS = "items_since_ts"
		const val KEY_LAST_LOCAL_PUSH_TS = "last_local_push_ts"
		const val KEY_LAST_SYNC_TS = "last_sync_ts"
		const val KEY_KNOWN_BOOKMARKS = "known_bookmark_ids"
		const val KEY_AUTO_SYNC = "auto_sync"
		const val KEY_BIOMETRIC_UNLOCK = "biometric_unlock"
		const val KEY_CONFLICT_VERSION = "conflict_version"
		const val KEY_CONFLICT_TIME = "conflict_time"
		const val KEY_CONFLICT_MESSAGE = "conflict_message"
		const val KEY_LAST_ERROR = "last_error"
	}
}
