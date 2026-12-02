package io.github.landwarderer.futon.sync.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class HealthResponse(
	@SerialName("status") val status: String,
	@SerialName("version") val version: String,
	@SerialName("timestamp") val timestamp: Long,
)

@Serializable
data class AuthParamsResponse(
	@SerialName("kdf_salt") val kdfSalt: String,
	@SerialName("kdf_memory_kb") val kdfMemoryKb: Int,
	@SerialName("kdf_iterations") val kdfIterations: Int,
	@SerialName("kdf_parallelism") val kdfParallelism: Int,
)

@Serializable
data class RegisterRequest(
	@SerialName("email") val email: String,
	@SerialName("client_auth_key") val clientAuthKey: String,
	@SerialName("kdf_salt") val kdfSalt: String,
	@SerialName("kdf_memory_kb") val kdfMemoryKb: Int,
	@SerialName("kdf_iterations") val kdfIterations: Int,
	@SerialName("kdf_parallelism") val kdfParallelism: Int,
	@SerialName("wrapped_vault_key") val wrappedVaultKey: String,
)

@Serializable
data class RegisterResponse(
	@SerialName("token") val token: String,
	@SerialName("user_id") val userId: String,
	@SerialName("email") val email: String,
)

@Serializable
data class LoginRequest(
	@SerialName("email") val email: String,
	@SerialName("client_auth_key") val clientAuthKey: String,
)

@Serializable
data class LoginResponse(
	@SerialName("token") val token: String,
	@SerialName("user_id") val userId: String,
	@SerialName("wrapped_vault_key") val wrappedVaultKey: String,
	@SerialName("kdf_salt") val kdfSalt: String,
	@SerialName("kdf_memory_kb") val kdfMemoryKb: Int,
	@SerialName("kdf_iterations") val kdfIterations: Int,
	@SerialName("kdf_parallelism") val kdfParallelism: Int,
)

@Serializable
data class UserResponse(
	@SerialName("user_id") val userId: String,
	@SerialName("email") val email: String,
	@SerialName("wrapped_vault_key") val wrappedVaultKey: String,
	@SerialName("kdf_salt") val kdfSalt: String,
	@SerialName("kdf_memory_kb") val kdfMemoryKb: Int,
	@SerialName("kdf_iterations") val kdfIterations: Int,
	@SerialName("kdf_parallelism") val kdfParallelism: Int,
	@SerialName("created_at") val createdAt: Long,
	@SerialName("updated_at") val updatedAt: Long,
)

@Serializable
data class RotatePasswordRequest(
	@SerialName("old_client_auth_key") val oldClientAuthKey: String,
	@SerialName("new_client_auth_key") val newClientAuthKey: String,
	@SerialName("new_kdf_salt") val newKdfSalt: String,
	@SerialName("new_kdf_memory_kb") val newKdfMemoryKb: Int,
	@SerialName("new_kdf_iterations") val newKdfIterations: Int,
	@SerialName("new_kdf_parallelism") val newKdfParallelism: Int,
	@SerialName("new_wrapped_vault_key") val newWrappedVaultKey: String,
)

@Serializable
data class RotatePasswordResponse(
	@SerialName("status") val status: String,
)

@Serializable
data class VaultSnapshotResponse(
	@SerialName("version") val version: Long,
	@SerialName("updated_at") val updatedAt: Long,
	@SerialName("size_bytes") val sizeBytes: Long,
)

@Serializable
data class VaultSyncMetaResponse(
	@SerialName("exists") val exists: Boolean,
	@SerialName("version") val version: Long? = null,
	@SerialName("updated_at") val updatedAt: Long? = null,
	@SerialName("size_bytes") val sizeBytes: Long = 0L,
)

@Serializable
data class VaultItemDto(
	@SerialName("id") val id: String,
	@SerialName("user_id") val userId: String? = null,
	@SerialName("encrypted_payload") val encryptedPayload: String,
	@SerialName("version") val version: Long,
	@SerialName("deleted_at") val deletedAt: Long? = null,
	@SerialName("created_at") val createdAt: Long,
	@SerialName("updated_at") val updatedAt: Long,
)

@Serializable
data class GetItemsResponse(
	@SerialName("items") val items: List<VaultItemDto>,
	@SerialName("server_timestamp") val serverTimestamp: Long,
	@SerialName("next_cursor") val nextCursor: String? = null,
	@SerialName("has_more") val hasMore: Boolean = false,
)

@Serializable
data class VaultItemUpsertDto(
	@SerialName("id") val id: String,
	@SerialName("encrypted_payload") val encryptedPayload: String,
	@SerialName("deleted_at") val deletedAt: Long? = null,
)

@Serializable
data class PostItemsRequest(
	@SerialName("items") val items: List<VaultItemUpsertDto>,
)

@Serializable
data class VaultItemSyncResultDto(
	@SerialName("id") val id: String,
	@SerialName("version") val version: Long,
	@SerialName("updated_at") val updatedAt: Long,
)

@Serializable
data class PostItemsResponse(
	@SerialName("synced") val synced: List<VaultItemSyncResultDto>,
	@SerialName("server_timestamp") val serverTimestamp: Long,
)

@Serializable
data class ServerErrorResponse(
	@SerialName("error") val error: String,
)

sealed interface VaultDownloadResult {
	data object NotModified : VaultDownloadResult
	data object NotFound : VaultDownloadResult
	data class Snapshot(
		val version: Long,
		val encryptedBlob: ByteArray,
	) : VaultDownloadResult
}
