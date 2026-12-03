package io.github.landwarderer.futon.sync.crypto

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Resources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.mockito.Mockito
import io.github.landwarderer.futon.R
import java.security.GeneralSecurityException
import java.util.concurrent.ConcurrentHashMap

class VaultKeyStoreTest {

	private fun createContext(prefs: SharedPreferences): Context {
		val resources = Mockito.mock(Resources::class.java)
		Mockito.`when`(resources.getStringArray(R.array.sync_url_list))
			.thenReturn(arrayOf("https://sync.futonapp.pages.dev"))
		val context = Mockito.mock(Context::class.java)
		Mockito.`when`(context.getSharedPreferences(Mockito.anyString(), Mockito.anyInt())).thenReturn(prefs)
		Mockito.`when`(context.resources).thenReturn(resources)
		return context
	}

	@Test
	fun clearSession_clearsKnownBookmarkIds() {
		val prefs = InMemoryPrefs()
		val cipher = object : AndroidKeystoreCipher() {
			override fun encrypt(plaintext: ByteArray): String =
				java.util.Base64.getEncoder().encodeToString(plaintext)

			override fun decrypt(encoded: String): ByteArray =
				java.util.Base64.getDecoder().decode(encoded)

			override fun deleteKey() = Unit
		}
		val store = VaultKeyStore(createContext(prefs), cipher)
		store.saveSession("https://sync.futonapp.pages.dev", "uid-1", "a@b.com", "tok", ByteArray(32) { 1 })
		store.saveKnownBookmarkIds(setOf("bookmark:1:2", "bookmark:3:4"))
		assertEquals(setOf("bookmark:1:2", "bookmark:3:4"), store.getKnownBookmarkIds())

		store.clearSession()
		assertFalse(store.isSignedIn())
		assertTrue(store.getKnownBookmarkIds().isEmpty())
	}

	@Test
	fun keystoreDecryptFailure_clearsSessionAndSetsLastError() {
		val prefs = InMemoryPrefs()
		val cipher = object : AndroidKeystoreCipher() {
			override fun encrypt(plaintext: ByteArray): String = "enc-blob"
			override fun decrypt(encoded: String): ByteArray =
				throw GeneralSecurityException("Keystore key missing after restore")

			override fun deleteKey() = Unit
		}

		val store = VaultKeyStore(createContext(prefs), cipher)
		store.saveSession("https://sync.futonapp.pages.dev", "uid-1", "a@b.com", "tok", ByteArray(32) { 2 })
		store.lockInMemory()
		assertTrue(store.isSignedIn())

		val key = store.getVaultKey()
		assertNull(key)
		assertFalse(store.isSignedIn())
		assertTrue(store.sessionState.value.lastError?.isNotBlank() == true)
	}

	@Test
	fun syncUrl_rejectsHttpAndSignsOutLegacyHttpSession() {
		val prefs = InMemoryPrefs()
		prefs.edit()
			.putString("sync_url", "http://legacy.example.com")
			.putString("user_id", "uid-1")
			.putString("email", "a@b.com")
			.putString("vault_key_enc", "enc")
			.putString("jwt_enc", "tok")
			.commit()
		val cipher = object : AndroidKeystoreCipher() {
			override fun encrypt(plaintext: ByteArray): String = ""
			override fun decrypt(encoded: String): ByteArray = ByteArray(0)
			override fun deleteKey() = Unit
		}
		val store = VaultKeyStore(createContext(prefs), cipher)

		// Must clear legacy HTTP session instead of sending old token to defaultSyncUrl
		assertFalse(store.isSignedIn())
		assertEquals("https://sync.futonapp.pages.dev", store.syncUrl)
		assertEquals(VaultKeyStore.INSECURE_SERVER_ERROR, store.sessionState.value.lastError)
		try {
			store.syncUrl = "http://insecure.example.com"
			fail("Expected IllegalArgumentException for http:// sync URL")
		} catch (_: IllegalArgumentException) {
		}
	}

	private class InMemoryPrefs : SharedPreferences {
		private val map = ConcurrentHashMap<String, Any?>()
		override fun getAll(): MutableMap<String, *> = map.toMutableMap()
		override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
		@Suppress("UNCHECKED_CAST")
		override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
			(map[key] as? Set<String>)?.toMutableSet() ?: defValues
		override fun getInt(key: String?, defValue: Int): Int = map[key] as? Int ?: defValue
		override fun getLong(key: String?, defValue: Long): Long = map[key] as? Long ?: defValue
		override fun getFloat(key: String?, defValue: Float): Float = map[key] as? Float ?: defValue
		override fun getBoolean(key: String?, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
		override fun contains(key: String?): Boolean = map.containsKey(key)
		override fun edit(): SharedPreferences.Editor = EditorImpl(map)
		override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
		override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

		private class EditorImpl(private val map: ConcurrentHashMap<String, Any?>) : SharedPreferences.Editor {
			private var clear = false
			private val updates = LinkedHashMap<String, Any?>()
			override fun putString(key: String, value: String?): SharedPreferences.Editor = apply { updates[key] = value }
			override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor =
				apply { updates[key] = values?.toSet() }
			override fun putInt(key: String, value: Int): SharedPreferences.Editor = apply { updates[key] = value }
			override fun putLong(key: String, value: Long): SharedPreferences.Editor = apply { updates[key] = value }
			override fun putFloat(key: String, value: Float): SharedPreferences.Editor = apply { updates[key] = value }
			override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = apply { updates[key] = value }
			override fun remove(key: String): SharedPreferences.Editor = apply { updates[key] = null }
			override fun clear(): SharedPreferences.Editor = apply { clear = true }
			override fun commit(): Boolean { apply(); return true }
			override fun apply() {
				if (clear) map.clear()
				for ((k, v) in updates) {
					if (v == null) map.remove(k) else map[k] = v
				}
			}
		}
	}
}
