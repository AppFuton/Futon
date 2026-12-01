package io.github.landwarderer.futon.sync.crypto

import com.lambdapioneer.argon2kt.Argon2Kt
import com.lambdapioneer.argon2kt.Argon2Mode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Derives a 256-bit Master Key from a password and salt using Argon2id.
 */
interface Argon2KeyDeriver {

	suspend fun deriveMasterKey(
		password: ByteArray,
		salt: ByteArray,
		memoryKb: Int,
		iterations: Int,
		parallelism: Int,
	): ByteArray
}

@Singleton
class Argon2KtKeyDeriver @Inject constructor() : Argon2KeyDeriver {

	private val argon2Kt by lazy { Argon2Kt() }

	override suspend fun deriveMasterKey(
		password: ByteArray,
		salt: ByteArray,
		memoryKb: Int,
		iterations: Int,
		parallelism: Int,
	): ByteArray = withContext(Dispatchers.Default) {
		val result = argon2Kt.hash(
			mode = Argon2Mode.ARGON2_ID,
			password = password,
			salt = salt,
			tCostInIterations = iterations,
			mCostInKibibyte = memoryKb,
			parallelism = parallelism,
		)
		val raw = result.rawHashAsByteArray()
		require(raw.size == MASTER_KEY_BYTES) {
			"Expected $MASTER_KEY_BYTES-byte Argon2id key, got ${raw.size}"
		}
		raw
	}

	private companion object {
		const val MASTER_KEY_BYTES = 32
	}
}
