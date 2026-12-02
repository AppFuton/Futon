package io.github.landwarderer.futon.sync.data

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import io.github.landwarderer.futon.sync.crypto.VaultKeyStore
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SyncSettings @Inject constructor(
	@ApplicationContext context: Context,
	private val vaultKeyStore: VaultKeyStore,
) {

	var syncUrl: String
		get() = vaultKeyStore.syncUrl
		set(value) {
			vaultKeyStore.syncUrl = normalizeHttpsUrl(value)
		}

	companion object {

		fun normalizeHttpsUrl(raw: String): String {
			val trimmed = raw.trim().trimEnd('/')
			require(trimmed.isNotEmpty()) { "Sync server URL cannot be blank" }
			val withScheme = when {
				trimmed.startsWith("https://", ignoreCase = true) -> trimmed
				trimmed.contains("://") -> throw IllegalArgumentException("Sync server URL must use HTTPS")
				else -> "https://$trimmed"
			}
			val parsed = withScheme.toHttpUrlOrNull()
				?: throw IllegalArgumentException("Invalid sync server URL")
			require(parsed.isHttps) { "Sync server URL must use HTTPS" }
			return withScheme
		}

		const val KEY_SYNC_URL = "host"
	}
}
