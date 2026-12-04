package io.github.landwarderer.futon.sync.domain

import io.github.landwarderer.futon.sync.crypto.VaultKeyStore
import io.github.landwarderer.futon.sync.crypto.ZeroKnowledgeCrypto
import io.github.landwarderer.futon.sync.data.SyncServerApi
import io.github.landwarderer.futon.sync.data.model.LoginRequest
import io.github.landwarderer.futon.sync.data.model.RegisterRequest
import io.github.landwarderer.futon.sync.data.model.RotatePasswordRequest
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Handles zero-knowledge registration, login, master password rotation, and recovery kit export.
 */
@Singleton
class SyncAccountRepository @Inject constructor(
	private val api: SyncServerApi,
	private val crypto: ZeroKnowledgeCrypto,
	private val vaultKeyStore: VaultKeyStore,
) {

	suspend fun register(
		syncUrl: String,
		email: String,
		masterPassword: CharArray,
	) {
		val normalizedEmail = crypto.normalizeEmail(email)
		val kdfSalt = crypto.generateKdfSaltBase64()
		val derived = crypto.deriveKeys(
			password = masterPassword,
			kdfSaltBase64 = kdfSalt,
			memoryKb = ZeroKnowledgeCrypto.DEFAULT_KDF_MEMORY_KB,
			iterations = ZeroKnowledgeCrypto.DEFAULT_KDF_ITERATIONS,
			parallelism = ZeroKnowledgeCrypto.DEFAULT_KDF_PARALLELISM,
		)
		val vaultKey = crypto.generateVaultKey()
		try {
			val wrappedVaultKey = crypto.wrapVaultKey(
				wrappingKey = derived.wrappingKey,
				vaultKey = vaultKey,
				aadSubject = normalizedEmail,
			)
			val response = api.register(
				baseUrl = syncUrl,
				payload = RegisterRequest(
					email = normalizedEmail,
					clientAuthKey = derived.clientAuthKeyBase64,
					kdfSalt = kdfSalt,
					kdfMemoryKb = ZeroKnowledgeCrypto.DEFAULT_KDF_MEMORY_KB,
					kdfIterations = ZeroKnowledgeCrypto.DEFAULT_KDF_ITERATIONS,
					kdfParallelism = ZeroKnowledgeCrypto.DEFAULT_KDF_PARALLELISM,
					wrappedVaultKey = wrappedVaultKey,
				),
			)
			vaultKeyStore.saveSession(
				syncUrl = syncUrl,
				userId = response.userId,
				email = response.email,
				token = response.token,
				vaultKey = vaultKey,
			)
		} finally {
			derived.clear()
			vaultKey.fill(0)
		}
	}

	suspend fun login(
		syncUrl: String,
		email: String,
		masterPassword: CharArray,
	) {
		val normalizedEmail = crypto.normalizeEmail(email)
		val params = api.getAuthParams(syncUrl, normalizedEmail)
		crypto.validateKdfParams(
			kdfSaltBase64 = params.kdfSalt,
			memoryKb = params.kdfMemoryKb,
			iterations = params.kdfIterations,
			parallelism = params.kdfParallelism,
		)
		val derived = crypto.deriveKeys(
			password = masterPassword,
			kdfSaltBase64 = params.kdfSalt,
			memoryKb = params.kdfMemoryKb,
			iterations = params.kdfIterations,
			parallelism = params.kdfParallelism,
		)
		var vaultKey: ByteArray? = null
		try {
			val response = api.login(
				baseUrl = syncUrl,
				payload = LoginRequest(
					email = normalizedEmail,
					clientAuthKey = derived.clientAuthKeyBase64,
				),
			)
			crypto.validateKdfParams(
				kdfSaltBase64 = response.kdfSalt,
				memoryKb = response.kdfMemoryKb,
				iterations = response.kdfIterations,
				parallelism = response.kdfParallelism,
			)
			val loginKeys = if (
				response.kdfSalt == params.kdfSalt &&
				response.kdfMemoryKb == params.kdfMemoryKb &&
				response.kdfIterations == params.kdfIterations &&
				response.kdfParallelism == params.kdfParallelism
			) {
				derived
			} else {
				crypto.deriveKeys(
					password = masterPassword,
					kdfSaltBase64 = response.kdfSalt,
					memoryKb = response.kdfMemoryKb,
					iterations = response.kdfIterations,
					parallelism = response.kdfParallelism,
				)
			}
			try {
				vaultKey = crypto.unwrapVaultKey(
					wrappingKey = loginKeys.wrappingKey,
					wrappedVaultKey = response.wrappedVaultKey,
					userId = response.userId,
					normalizedEmail = normalizedEmail,
				)
			} finally {
				if (loginKeys !== derived) {
					loginKeys.clear()
				}
			}
			vaultKeyStore.saveSession(
				syncUrl = syncUrl,
				userId = response.userId,
				email = normalizedEmail,
				token = response.token,
				vaultKey = vaultKey,
			)
		} finally {
			derived.clear()
			vaultKey?.fill(0)
		}
	}

	/**
	 * Atomically rotates the Master Password on the server without re-encrypting vault data.
	 */
	suspend fun rotateMasterPassword(
		oldMasterPassword: CharArray,
		newMasterPassword: CharArray,
	) {
		val syncUrl = vaultKeyStore.syncUrl
		val token = checkNotNull(vaultKeyStore.getToken()) { "Not signed in" }
		val userId = checkNotNull(vaultKeyStore.getUserId()) { "Missing user id" }
		val me = api.me(syncUrl, token)
		crypto.validateKdfParams(
			kdfSaltBase64 = me.kdfSalt,
			memoryKb = me.kdfMemoryKb,
			iterations = me.kdfIterations,
			parallelism = me.kdfParallelism,
		)
		val oldDerived = crypto.deriveKeys(
			password = oldMasterPassword,
			kdfSaltBase64 = me.kdfSalt,
			memoryKb = me.kdfMemoryKb,
			iterations = me.kdfIterations,
			parallelism = me.kdfParallelism,
		)
		val newSalt = crypto.generateKdfSaltBase64()
		val newDerived = crypto.deriveKeys(
			password = newMasterPassword,
			kdfSaltBase64 = newSalt,
			memoryKb = ZeroKnowledgeCrypto.DEFAULT_KDF_MEMORY_KB,
			iterations = ZeroKnowledgeCrypto.DEFAULT_KDF_ITERATIONS,
			parallelism = ZeroKnowledgeCrypto.DEFAULT_KDF_PARALLELISM,
		)
		var vaultKey: ByteArray? = null
		try {
			vaultKey = crypto.unwrapVaultKey(
				wrappingKey = oldDerived.wrappingKey,
				wrappedVaultKey = me.wrappedVaultKey,
				userId = userId,
				normalizedEmail = me.email,
			)
			val rewrappedVaultKey = crypto.wrapVaultKey(
				wrappingKey = newDerived.wrappingKey,
				vaultKey = vaultKey,
				aadSubject = userId,
			)
			api.rotatePassword(
				baseUrl = syncUrl,
				token = token,
				payload = RotatePasswordRequest(
					oldClientAuthKey = oldDerived.clientAuthKeyBase64,
					newClientAuthKey = newDerived.clientAuthKeyBase64,
					newKdfSalt = newSalt,
					newKdfMemoryKb = ZeroKnowledgeCrypto.DEFAULT_KDF_MEMORY_KB,
					newKdfIterations = ZeroKnowledgeCrypto.DEFAULT_KDF_ITERATIONS,
					newKdfParallelism = ZeroKnowledgeCrypto.DEFAULT_KDF_PARALLELISM,
					newWrappedVaultKey = rewrappedVaultKey,
				),
			)
			vaultKeyStore.saveSession(
				syncUrl = syncUrl,
				userId = userId,
				email = me.email,
				token = token,
				vaultKey = vaultKey,
			)
		} finally {
			oldDerived.clear()
			newDerived.clear()
			vaultKey?.fill(0)
		}
	}

	fun generateRecoveryKit(): Pair<String, String> {
		val email = checkNotNull(vaultKeyStore.getEmail()) { "Not signed in" }
		val userId = checkNotNull(vaultKeyStore.getUserId()) { "Missing user id" }
		val vaultKey = checkNotNull(vaultKeyStore.getVaultKey()) { "Vault is locked" }
		val (code, recoveryKey) = crypto.generateRecoveryCode()
		return try {
			val kitJson = crypto.exportRecoveryKit(
				email = email,
				userId = userId,
				syncUrl = vaultKeyStore.syncUrl,
				vaultKey = vaultKey,
				recoveryKey = recoveryKey,
			)
			code to kitJson
		} finally {
			vaultKey.fill(0)
			recoveryKey.fill(0)
		}
	}

	fun signOut() {
		vaultKeyStore.clearSession()
	}
}
