package io.github.landwarderer.futon.sync.crypto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Zero-knowledge cryptographic primitives matching the syncserver-rs specification:
 * Argon2id -> HKDF-SHA256 ("auth" / "enc") -> AES-256-GCM with canonical AAD binding.
 */
@Singleton
class ZeroKnowledgeCrypto @Inject constructor(
	private val argon2KeyDeriver: Argon2KeyDeriver,
) {

	private val random = SecureRandom()
	private val json = Json {
		ignoreUnknownKeys = true
		encodeDefaults = true
	}

	class DerivedMasterKeys(
		val clientAuthKeyBase64: String,
		val wrappingKey: ByteArray,
	) {
		fun clear() {
			wrappingKey.fill(0)
		}
	}

	@Serializable
	data class RecoveryKitDocument(
		@SerialName("version") val version: Int = 1,
		@SerialName("email") val email: String,
		@SerialName("user_id") val userId: String,
		@SerialName("sync_url") val syncUrl: String,
		@SerialName("encrypted_vault_key") val encryptedVaultKey: String,
		@SerialName("created_at") val createdAt: Long,
	)

	fun normalizeEmail(email: String): String = email.trim().lowercase(Locale.ROOT)

	fun generateKdfSaltBase64(): String {
		val salt = ByteArray(KDF_SALT_BYTES)
		random.nextBytes(salt)
		return salt.toBase64()
	}

	fun generateVaultKey(): ByteArray {
		val key = ByteArray(KEY_BYTES)
		random.nextBytes(key)
		return key
	}

	fun validateKdfParams(
		kdfSaltBase64: String,
		memoryKb: Int,
		iterations: Int,
		parallelism: Int,
	): ByteArray {
		require(memoryKb in MIN_KDF_MEMORY_KB..MAX_KDF_MEMORY_KB) {
			"Argon2 memory ($memoryKb KB) outside allowed bounds ($MIN_KDF_MEMORY_KB..$MAX_KDF_MEMORY_KB)"
		}
		require(iterations in MIN_KDF_ITERATIONS..MAX_KDF_ITERATIONS) {
			"Argon2 iterations ($iterations) outside allowed bounds ($MIN_KDF_ITERATIONS..$MAX_KDF_ITERATIONS)"
		}
		require(parallelism in MIN_KDF_PARALLELISM..MAX_KDF_PARALLELISM) {
			"Argon2 parallelism ($parallelism) outside allowed bounds ($MIN_KDF_PARALLELISM..$MAX_KDF_PARALLELISM)"
		}
		val saltBytes = decodeBase64Strict(kdfSaltBase64, "kdf_salt")
		require(saltBytes.size >= MIN_KDF_SALT_BYTES) {
			"KDF salt length (${saltBytes.size} bytes) must be at least $MIN_KDF_SALT_BYTES bytes"
		}
		return saltBytes
	}

	suspend fun deriveKeys(
		password: CharArray,
		kdfSaltBase64: String,
		memoryKb: Int = DEFAULT_KDF_MEMORY_KB,
		iterations: Int = DEFAULT_KDF_ITERATIONS,
		parallelism: Int = DEFAULT_KDF_PARALLELISM,
	): DerivedMasterKeys {
		val saltBytes = validateKdfParams(
			kdfSaltBase64 = kdfSaltBase64,
			memoryKb = memoryKb,
			iterations = iterations,
			parallelism = parallelism,
		)
		val passwordBytes = charsToUtf8(password)
		var masterKey: ByteArray? = null
		return try {
			masterKey = argon2KeyDeriver.deriveMasterKey(
				password = passwordBytes,
				salt = saltBytes,
				memoryKb = memoryKb,
				iterations = iterations,
				parallelism = parallelism,
			)
			val authKeyBytes = hkdfSha256(
				ikm = masterKey,
				salt = ByteArray(0),
				info = INFO_AUTH,
				outputLenBytes = KEY_BYTES,
			)
			val wrappingKey = hkdfSha256(
				ikm = masterKey,
				salt = ByteArray(0),
				info = INFO_ENC,
				outputLenBytes = KEY_BYTES,
			)
			val authKeyB64 = authKeyBytes.toBase64()
			authKeyBytes.fill(0)
			DerivedMasterKeys(
				clientAuthKeyBase64 = authKeyB64,
				wrappingKey = wrappingKey,
			)
		} finally {
			passwordBytes.fill(0)
			masterKey?.fill(0)
		}
	}

	/**
	 * RFC 5869 HKDF-SHA256 (Extract + Expand). Matches Web Crypto's HKDF with empty salt.
	 */
	fun hkdfSha256(
		ikm: ByteArray,
		salt: ByteArray,
		info: ByteArray,
		outputLenBytes: Int,
	): ByteArray {
		require(outputLenBytes in 1..(255 * SHA256_HASH_LEN)) {
			"Invalid HKDF output length: $outputLenBytes"
		}
		val effectiveSalt = if (salt.isEmpty()) ByteArray(SHA256_HASH_LEN) else salt
		val prk = hmacSha256(effectiveSalt, ikm)
		val result = ByteArray(outputLenBytes)
		val mac = Mac.getInstance(HMAC_SHA256)
		mac.init(SecretKeySpec(prk, HMAC_SHA256))
		var t = ByteArray(0)
		var offset = 0
		var counter = 1
		try {
			while (offset < outputLenBytes) {
				mac.reset()
				if (t.isNotEmpty()) {
					mac.update(t)
				}
				mac.update(info)
				mac.update(counter.toByte())
				t = mac.doFinal()
				val copyLen = minOf(t.size, outputLenBytes - offset)
				System.arraycopy(t, 0, result, offset, copyLen)
				offset += copyLen
				counter++
			}
		} finally {
			prk.fill(0)
			t.fill(0)
		}
		return result
	}

	fun wrapVaultKey(
		wrappingKey: ByteArray,
		vaultKey: ByteArray,
		aadSubject: String,
	): String {
		require(vaultKey.size == KEY_BYTES) { "Vault key must be $KEY_BYTES bytes" }
		return encryptEnvelope(
			key = wrappingKey,
			plaintext = vaultKey,
			aad = aadForWrappedVaultKey(aadSubject),
		)
	}

	/**
	 * Unwraps the server-stored `wrapped_vault_key`. Tries canonical `auth:vault_key:<userId>` first,
	 * falling back to `auth:vault_key:<normalizedEmail>` for accounts created before `userId` was assigned.
	 */
	fun unwrapVaultKey(
		wrappingKey: ByteArray,
		wrappedVaultKey: String,
		userId: String,
		normalizedEmail: String,
	): ByteArray {
		val primaryAad = aadForWrappedVaultKey(userId)
		return try {
			decryptEnvelope(wrappingKey, wrappedVaultKey, primaryAad)
		} catch (e: GeneralSecurityException) {
			val fallbackAad = aadForWrappedVaultKey(normalizeEmail(normalizedEmail))
			if (fallbackAad == primaryAad) throw e
			decryptEnvelope(wrappingKey, wrappedVaultKey, fallbackAad)
		}
	}

	fun encryptEnvelope(
		key: ByteArray,
		plaintext: ByteArray,
		aad: String,
	): String {
		require(key.size == KEY_BYTES) { "AES-256-GCM key must be $KEY_BYTES bytes" }
		val iv = ByteArray(GCM_IV_BYTES)
		random.nextBytes(iv)
		val ciphertext = aesGcmEncrypt(key, iv, plaintext, aad.toByteArray(Charsets.UTF_8))
		return "$ENVELOPE_VERSION.${iv.toBase64()}.${ciphertext.toBase64()}"
	}

	fun decryptEnvelope(
		key: ByteArray,
		envelope: String,
		aad: String,
	): ByteArray {
		require(key.size == KEY_BYTES) { "AES-256-GCM key must be $KEY_BYTES bytes" }
		val parts = envelope.split('.')
		require(parts.size == 3 && parts[0] == ENVELOPE_VERSION) {
			"Unsupported or malformed cipher envelope"
		}
		val iv = decodeBase64Strict(parts[1], "envelope_iv")
		require(iv.size == GCM_IV_BYTES) { "Invalid GCM IV length: ${iv.size}" }
		val ciphertext = decodeBase64Strict(parts[2], "envelope_ciphertext")
		return aesGcmDecrypt(key, iv, ciphertext, aad.toByteArray(Charsets.UTF_8))
	}

	/**
	 * Binary format for `/api/vault/sync`:
	 * [4B magic "FSK1"] [12B IV] [AES-256-GCM(Zstd-compressed snapshot, AAD="snapshot:v1:<userId>")]
	 */
	fun encryptSnapshotBlob(
		vaultKey: ByteArray,
		compressedSnapshot: ByteArray,
		userId: String,
	): ByteArray {
		require(vaultKey.size == KEY_BYTES) { "Vault key must be $KEY_BYTES bytes" }
		val iv = ByteArray(GCM_IV_BYTES)
		random.nextBytes(iv)
		val aad = aadForSnapshot(userId).toByteArray(Charsets.UTF_8)
		val ciphertext = aesGcmEncrypt(vaultKey, iv, compressedSnapshot, aad)
		return ByteArray(SNAPSHOT_MAGIC.size + iv.size + ciphertext.size).apply {
			System.arraycopy(SNAPSHOT_MAGIC, 0, this, 0, SNAPSHOT_MAGIC.size)
			System.arraycopy(iv, 0, this, SNAPSHOT_MAGIC.size, iv.size)
			System.arraycopy(ciphertext, 0, this, SNAPSHOT_MAGIC.size + iv.size, ciphertext.size)
		}
	}

	fun decryptSnapshotBlob(
		vaultKey: ByteArray,
		blob: ByteArray,
		userId: String,
	): ByteArray {
		require(vaultKey.size == KEY_BYTES) { "Vault key must be $KEY_BYTES bytes" }
		val minSize = SNAPSHOT_MAGIC.size + GCM_IV_BYTES + GCM_TAG_BYTES
		require(blob.size >= minSize) { "Snapshot blob too short (${blob.size} bytes)" }
		for (i in SNAPSHOT_MAGIC.indices) {
			require(blob[i] == SNAPSHOT_MAGIC[i]) { "Invalid snapshot header magic" }
		}
		val iv = blob.copyOfRange(SNAPSHOT_MAGIC.size, SNAPSHOT_MAGIC.size + GCM_IV_BYTES)
		val ciphertext = blob.copyOfRange(SNAPSHOT_MAGIC.size + GCM_IV_BYTES, blob.size)
		val aad = aadForSnapshot(userId).toByteArray(Charsets.UTF_8)
		return aesGcmDecrypt(vaultKey, iv, ciphertext, aad)
	}

	fun generateRecoveryCode(): Pair<String, ByteArray> {
		val key = ByteArray(KEY_BYTES)
		random.nextBytes(key)
		val hex = key.joinToString(separator = "") { "%02X".format(Locale.ROOT, it) }
		val formatted = hex.chunked(4).joinToString(separator = "-")
		return formatted to key
	}

	fun parseRecoveryCode(code: String): ByteArray {
		val clean = code.trim().replace("-", "").replace(" ", "").uppercase(Locale.ROOT)
		require(clean.length == KEY_BYTES * 2 && clean.all { it in '0'..'9' || it in 'A'..'F' }) {
			"Invalid recovery key format (expected 64 hex characters)"
		}
		return ByteArray(KEY_BYTES) { i ->
			clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
		}
	}

	fun exportRecoveryKit(
		email: String,
		userId: String,
		syncUrl: String,
		vaultKey: ByteArray,
		recoveryKey: ByteArray,
	): String {
		val normalized = normalizeEmail(email)
		val encryptedVaultKey = encryptEnvelope(
			key = recoveryKey,
			plaintext = vaultKey,
			aad = aadForRecoveryKit(userId),
		)
		val doc = RecoveryKitDocument(
			email = normalized,
			userId = userId,
			syncUrl = syncUrl,
			encryptedVaultKey = encryptedVaultKey,
			createdAt = System.currentTimeMillis(),
		)
		return json.encodeToString(RecoveryKitDocument.serializer(), doc)
	}

	fun importRecoveryKit(
		recoveryKitJson: String,
		recoveryKey: ByteArray,
	): Pair<RecoveryKitDocument, ByteArray> {
		val doc = json.decodeFromString(RecoveryKitDocument.serializer(), recoveryKitJson)
		require(doc.version == 1) { "Unsupported recovery kit version: ${doc.version}" }
		val vaultKey = decryptEnvelope(
			key = recoveryKey,
			envelope = doc.encryptedVaultKey,
			aad = aadForRecoveryKit(doc.userId),
		)
		return doc to vaultKey
	}

	fun aadForWrappedVaultKey(subject: String): String = "auth:vault_key:$subject"

	fun aadForItem(userId: String, itemId: String): String = "item:$userId:$itemId"

	fun aadForSnapshot(userId: String): String = "snapshot:v1:$userId"

	fun aadForRecoveryKit(userId: String): String = "recovery:vault_key:$userId"

	private fun aesGcmEncrypt(
		key: ByteArray,
		iv: ByteArray,
		plaintext: ByteArray,
		aad: ByteArray,
	): ByteArray {
		val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
		cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
		if (aad.isNotEmpty()) {
			cipher.updateAAD(aad)
		}
		return cipher.doFinal(plaintext)
	}

	private fun aesGcmDecrypt(
		key: ByteArray,
		iv: ByteArray,
		ciphertext: ByteArray,
		aad: ByteArray,
	): ByteArray {
		val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
		cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
		if (aad.isNotEmpty()) {
			cipher.updateAAD(aad)
		}
		return cipher.doFinal(ciphertext)
	}

	private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
		val mac = Mac.getInstance(HMAC_SHA256)
		mac.init(SecretKeySpec(key, HMAC_SHA256))
		return mac.doFinal(data)
	}

	private fun charsToUtf8(chars: CharArray): ByteArray {
		val byteBuf = Charsets.UTF_8.encode(CharBuffer.wrap(chars))
		val bytes = ByteArray(byteBuf.remaining())
		byteBuf.get(bytes)
		if (byteBuf.hasArray()) {
			byteBuf.array().fill(0)
		}
		return bytes
	}

	private fun ByteArray.toBase64(): String = toByteString().base64()

	private fun decodeBase64Strict(value: String, label: String): ByteArray {
		return value.decodeBase64()?.toByteArray()
			?: throw IllegalArgumentException("Invalid base64 encoding for $label")
	}

	companion object {
		const val DEFAULT_KDF_MEMORY_KB = 65536
		const val DEFAULT_KDF_ITERATIONS = 3
		const val DEFAULT_KDF_PARALLELISM = 1

		const val MIN_KDF_MEMORY_KB = 65536
		const val MAX_KDF_MEMORY_KB = 524288
		const val MIN_KDF_ITERATIONS = 3
		const val MAX_KDF_ITERATIONS = 32
		const val MIN_KDF_PARALLELISM = 1
		const val MAX_KDF_PARALLELISM = 8
		const val MIN_KDF_SALT_BYTES = 16

		private const val ENVELOPE_VERSION = "v1"
		private const val KEY_BYTES = 32
		private const val KDF_SALT_BYTES = 16
		private const val GCM_IV_BYTES = 12
		private const val GCM_TAG_BITS = 128
		private const val GCM_TAG_BYTES = 16
		private const val SHA256_HASH_LEN = 32
		private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
		private const val HMAC_SHA256 = "HmacSHA256"
		private val INFO_AUTH = "auth".toByteArray(Charsets.UTF_8)
		private val INFO_ENC = "enc".toByteArray(Charsets.UTF_8)
		private val SNAPSHOT_MAGIC = byteArrayOf('F'.code.toByte(), 'S'.code.toByte(), 'K'.code.toByte(), 1)
	}
}
