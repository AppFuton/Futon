package io.github.landwarderer.futon.sync.crypto

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Hardware-backed Android Keystore AES-256-GCM cipher used to wrap the Vault Key
 * and JWT token at rest so background sync can run without persisting the Master Password.
 */
@Singleton
open class AndroidKeystoreCipher @Inject constructor() {

	open fun encrypt(plaintext: ByteArray): String {
		val cipher = Cipher.getInstance(TRANSFORMATION)
		cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
		val iv = cipher.iv
		val ciphertext = cipher.doFinal(plaintext)
		return "${iv.toByteString().base64()}.${ciphertext.toByteString().base64()}"
	}

	open fun decrypt(encoded: String): ByteArray {
		val parts = encoded.split('.')
		require(parts.size == 2) { "Malformed keystore blob" }
		val iv = parts[0].decodeBase64()?.toByteArray()
			?: throw IllegalArgumentException("Invalid keystore IV")
		val ciphertext = parts[1].decodeBase64()?.toByteArray()
			?: throw IllegalArgumentException("Invalid keystore ciphertext")
		val cipher = Cipher.getInstance(TRANSFORMATION)
		cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
		return cipher.doFinal(ciphertext)
	}

	open fun deleteKey() {
		val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
		if (keyStore.containsAlias(KEY_ALIAS)) {
			keyStore.deleteEntry(KEY_ALIAS)
		}
	}

	@Synchronized
	private fun getOrCreateSecretKey(): SecretKey {
		val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
		val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
		if (existing != null) {
			return existing
		}
		val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
		val spec = KeyGenParameterSpec.Builder(
			KEY_ALIAS,
			KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
		)
			.setBlockModes(KeyProperties.BLOCK_MODE_GCM)
			.setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
			.setKeySize(256)
			.setRandomizedEncryptionRequired(true)
			.build()
		keyGen.init(spec)
		return keyGen.generateKey()
	}

	private companion object {
		const val KEYSTORE_PROVIDER = "AndroidKeyStore"
		const val KEY_ALIAS = "futon_sync_vault_keystore_v1"
		const val TRANSFORMATION = "AES/GCM/NoPadding"
		const val GCM_TAG_BITS = 128
	}
}
