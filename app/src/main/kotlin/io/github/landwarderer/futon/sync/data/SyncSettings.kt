package io.github.landwarderer.futon.sync.data

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.landwarderer.futon.core.util.ext.isHttpUrl
import io.github.landwarderer.futon.sync.crypto.VaultKeyStore
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SyncSettings @Inject constructor(
	@ApplicationContext context: Context,
	private val vaultKeyStore: VaultKeyStore,
) {

	var syncUrl: String
		get() = vaultKeyStore.syncUrl.withHttpSchema()
		set(value) {
			vaultKeyStore.syncUrl = value.withHttpSchema()
		}

	companion object {

		private fun String.withHttpSchema(): String = if (isHttpUrl()) {
			this
		} else {
			"https://$this"
		}

		const val KEY_SYNC_URL = "host"
	}
}
