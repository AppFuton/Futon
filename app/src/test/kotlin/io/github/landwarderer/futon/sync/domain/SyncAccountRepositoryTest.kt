package io.github.landwarderer.futon.sync.domain

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Resources
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertFalse
import org.junit.Assert.fail
import org.junit.Test
import org.mockito.Mockito
import io.github.landwarderer.futon.R
import io.github.landwarderer.futon.sync.crypto.AndroidKeystoreCipher
import io.github.landwarderer.futon.sync.crypto.Argon2KeyDeriver
import io.github.landwarderer.futon.sync.crypto.VaultKeyStore
import io.github.landwarderer.futon.sync.crypto.ZeroKnowledgeCrypto
import io.github.landwarderer.futon.sync.data.SyncServerApi
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

class SyncAccountRepositoryTest {

	private class CountingDeriver : Argon2KeyDeriver {
		var calls = 0
		override suspend fun deriveMasterKey(
			password: ByteArray,
			salt: ByteArray,
			memoryKb: Int,
			iterations: Int,
			parallelism: Int,
		): ByteArray {
			calls++
			return MessageDigest.getInstance("SHA-256").digest(password + salt)
		}
	}

	private fun createVaultKeyStore(): VaultKeyStore {
		val prefs = InMemoryPrefs()
		val resources = Mockito.mock(Resources::class.java)
		Mockito.`when`(resources.getStringArray(R.array.sync_url_list))
			.thenReturn(arrayOf("https://sync.example.com"))
		val context = Mockito.mock(Context::class.java)
		Mockito.`when`(context.getSharedPreferences(Mockito.anyString(), Mockito.anyInt())).thenReturn(prefs)
		Mockito.`when`(context.resources).thenReturn(resources)
		val cipher = object : AndroidKeystoreCipher() {
			override fun encrypt(plaintext: ByteArray): String =
				java.util.Base64.getEncoder().encodeToString(plaintext)

			override fun decrypt(encoded: String): ByteArray =
				java.util.Base64.getDecoder().decode(encoded)

			override fun deleteKey() = Unit
		}
		return VaultKeyStore(context, cipher)
	}

	private fun jsonResponse(req: okhttp3.Request, body: String): Response = Response.Builder()
		.request(req)
		.protocol(Protocol.HTTP_1_1)
		.code(200)
		.message("OK")
		.body(body.toResponseBody("application/json".toMediaType()))
		.build()

	@Test
	fun login_rejectsWeakKdfParamsFromAuthParamsBeforeCallingArgon2() = runTest {
		val deriver = CountingDeriver()
		val api = SyncServerApi(
			OkHttpClient.Builder().addInterceptor(
				Interceptor { chain ->
					val req = chain.request()
					jsonResponse(
						req,
						"""{"kdf_salt":"MDEyMzQ1Njc4OWFiY2RlZg==","kdf_memory_kb":8,"kdf_iterations":1,"kdf_parallelism":1}""",
					)
				},
			).build(),
		)
		val repo = SyncAccountRepository(api, ZeroKnowledgeCrypto(deriver), createVaultKeyStore())
		try {
			repo.login("https://sync.example.com", "alice@example.com", "password123".toCharArray())
			fail("Expected IllegalArgumentException for weak KDF params")
		} catch (_: IllegalArgumentException) {
		}
		assertFalse(deriver.calls > 0)
	}

	@Test
	fun login_rejectsWeakKdfParamsInLoginResponse() = runTest {
		val deriver = CountingDeriver()
		val api = SyncServerApi(
			OkHttpClient.Builder().addInterceptor(
				Interceptor { chain ->
					val req = chain.request()
					when (req.url.encodedPath) {
						"/api/auth/params" -> jsonResponse(
							req,
							"""{"kdf_salt":"MDEyMzQ1Njc4OWFiY2RlZg==","kdf_memory_kb":65536,"kdf_iterations":3,"kdf_parallelism":1}""",
						)

						"/api/auth/login" -> jsonResponse(
							req,
							"""{"token":"jwt","user_id":"uid-1","wrapped_vault_key":"v1.a.b","kdf_salt":"c2hvcnQ=","kdf_memory_kb":1024,"kdf_iterations":1,"kdf_parallelism":1}""",
						)

						else -> error("Unexpected ${req.url.encodedPath}")
					}
				},
			).build(),
		)
		val repo = SyncAccountRepository(api, ZeroKnowledgeCrypto(deriver), createVaultKeyStore())
		try {
			repo.login("https://sync.example.com", "alice@example.com", "password123".toCharArray())
			fail("Expected IllegalArgumentException for weak login response KDF params")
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
