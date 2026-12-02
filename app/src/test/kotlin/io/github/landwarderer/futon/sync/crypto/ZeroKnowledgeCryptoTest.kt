package io.github.landwarderer.futon.sync.crypto

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.GeneralSecurityException
import java.security.MessageDigest
import javax.crypto.AEADBadTagException

class ZeroKnowledgeCryptoTest {

	private val fakeDeriver = object : Argon2KeyDeriver {
		override suspend fun deriveMasterKey(
			password: ByteArray,
			salt: ByteArray,
			memoryKb: Int,
			iterations: Int,
			parallelism: Int,
		): ByteArray {
			val md = MessageDigest.getInstance("SHA-256")
			md.update(password)
			md.update(salt)
			return md.digest()
		}
	}

	private val crypto = ZeroKnowledgeCrypto(fakeDeriver)

	@Test
	fun normalizeEmail_trimsAndLowercases() {
		assertEquals("user@example.com", crypto.normalizeEmail("  User@Example.COM \n"))
	}

	@Test
	fun deriveKeys_producesDistinctAuthAndWrappingKeys() = runTest {
		val salt = crypto.generateKdfSaltBase64()
		val password = "correct-horse-battery-staple".toCharArray()
		val keys1 = crypto.deriveKeys(password, salt)
		val keys2 = crypto.deriveKeys(password, salt)
		try {
			assertEquals(keys1.clientAuthKeyBase64, keys2.clientAuthKeyBase64)
			assertArrayEquals(keys1.wrappingKey, keys2.wrappingKey)
			assertFalse(keys1.clientAuthKeyBase64.isBlank())
			assertEquals(32, keys1.wrappingKey.size)
		} finally {
			keys1.clear()
			keys2.clear()
		}
	}

	@Test
	fun envelopeEncryptDecrypt_rejectsSwappedAad() {
		val vaultKey = crypto.generateVaultKey()
		val aadUser1Item1 = crypto.aadForItem("user-1", "history:42")
		val aadUser2Item1 = crypto.aadForItem("user-2", "history:42")
		val aadUser1Item2 = crypto.aadForItem("user-1", "history:99")

		val plaintext = """{"title":"Test Manga","percent":0.5}""".toByteArray(Charsets.UTF_8)
		val envelope1 = crypto.encryptEnvelope(vaultKey, plaintext, aadUser1Item1)
		val envelope2 = crypto.encryptEnvelope(vaultKey, plaintext, aadUser1Item1)

		// Fresh random 12-byte IV on every encrypt call
		assertNotEquals(envelope1, envelope2)
		assertTrue(envelope1.startsWith("v1."))

		val decrypted = crypto.decryptEnvelope(vaultKey, envelope1, aadUser1Item1)
		assertArrayEquals(plaintext, decrypted)

		assertThrows(AEADBadTagException::class.java) {
			crypto.decryptEnvelope(vaultKey, envelope1, aadUser2Item1)
		}
		assertThrows(AEADBadTagException::class.java) {
			crypto.decryptEnvelope(vaultKey, envelope1, aadUser1Item2)
		}
	}

	@Test
	fun wrapAndUnwrapVaultKey_supportsEmailAndCanonicalUserIdAad() {
		val wrappingKey = crypto.generateVaultKey()
		val vaultKey = crypto.generateVaultKey()

		// At registration, client only knows normalized email
		val wrappedAtSignup = crypto.wrapVaultKey(wrappingKey, vaultKey, "alice@example.com")
		val unwrappedAtLogin = crypto.unwrapVaultKey(
			wrappingKey = wrappingKey,
			wrappedVaultKey = wrappedAtSignup,
			userId = "user-uuid-123",
			normalizedEmail = "Alice@Example.com",
		)
		assertArrayEquals(vaultKey, unwrappedAtLogin)

		// After rotation, client wraps with canonical userId
		val wrappedAtRotation = crypto.wrapVaultKey(wrappingKey, vaultKey, "user-uuid-123")
		val unwrappedAfterRotation = crypto.unwrapVaultKey(
			wrappingKey = wrappingKey,
			wrappedVaultKey = wrappedAtRotation,
			userId = "user-uuid-123",
			normalizedEmail = "alice@example.com",
		)
		assertArrayEquals(vaultKey, unwrappedAfterRotation)
	}

	@Test
	fun snapshotZstdAndAeadPipeline_roundtripsAndEnforcesUserAad() {
		val vaultKey = crypto.generateVaultKey()
		val jsonSample = buildString {
			append("""{"schema_version":1,"history":[""")
			repeat(50) { idx ->
				if (idx > 0) append(',')
				append("""{"manga_id":$idx,"percent":0.75,"title":"Repeated Manga Title $idx"}""")
			}
			append("""]}""")
		}.toByteArray(Charsets.UTF_8)

		val compressed = ZstdCodec.compress(jsonSample, level = 3)
		assertTrue("Expected zstd to shrink repetitive JSON", compressed.size < jsonSample.size)

		val blob = crypto.encryptSnapshotBlob(vaultKey, compressed, "user-uuid-abc")
		val decryptedCompressed = crypto.decryptSnapshotBlob(vaultKey, blob, "user-uuid-abc")
		val restoredJson = ZstdCodec.decompress(decryptedCompressed)

		assertArrayEquals(jsonSample, restoredJson)

		assertThrows(GeneralSecurityException::class.java) {
			crypto.decryptSnapshotBlob(vaultKey, blob, "other-user-uuid")
		}
	}

	@Test
	fun recoveryCodeAndKit_roundtripAndRejectWrongCode() {
		val vaultKey = crypto.generateVaultKey()
		val (code, recoveryKey) = crypto.generateRecoveryCode()
		val parsedKey = crypto.parseRecoveryCode(code.lowercase().replace("-", " "))
		assertArrayEquals(recoveryKey, parsedKey)

		val kitJson = crypto.exportRecoveryKit(
			email = "Alice@Example.com",
			userId = "user-uuid-777",
			syncUrl = "https://sync.example.com",
			vaultKey = vaultKey,
			recoveryKey = recoveryKey,
		)
		val (doc, recoveredVaultKey) = crypto.importRecoveryKit(kitJson, parsedKey)
		assertEquals("alice@example.com", doc.email)
		assertEquals("user-uuid-777", doc.userId)
		assertArrayEquals(vaultKey, recoveredVaultKey)

		val (_, wrongKey) = crypto.generateRecoveryCode()
		assertThrows(AEADBadTagException::class.java) {
			crypto.importRecoveryKit(kitJson, wrongKey)
		}
	}

	@Test
	fun validateKdfParams_enforcesFloorCeilingAndSaltLength() {
		val validSalt = crypto.generateKdfSaltBase64()
		crypto.validateKdfParams(validSalt, 65536, 3, 1)

		// Memory below 64 MiB floor
		assertThrows(IllegalArgumentException::class.java) {
			crypto.validateKdfParams(validSalt, 8, 3, 1)
		}
		// Memory above ceiling
		assertThrows(IllegalArgumentException::class.java) {
			crypto.validateKdfParams(validSalt, 1_048_576, 3, 1)
		}
		// Iterations below floor
		assertThrows(IllegalArgumentException::class.java) {
			crypto.validateKdfParams(validSalt, 65536, 1, 1)
		}
		// Iterations above ceiling
		assertThrows(IllegalArgumentException::class.java) {
			crypto.validateKdfParams(validSalt, 65536, 64, 1)
		}
		// Parallelism below floor
		assertThrows(IllegalArgumentException::class.java) {
			crypto.validateKdfParams(validSalt, 65536, 3, 0)
		}
		// Salt shorter than 16 bytes
		assertThrows(IllegalArgumentException::class.java) {
			crypto.validateKdfParams("c2hvcnQ=", 65536, 3, 1)
		}
	}
}
