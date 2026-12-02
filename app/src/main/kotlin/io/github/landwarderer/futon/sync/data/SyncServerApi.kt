package io.github.landwarderer.futon.sync.data

import dagger.Reusable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import org.koitharu.kotatsu.parsers.util.await
import io.github.landwarderer.futon.core.exceptions.SyncApiException
import io.github.landwarderer.futon.core.network.BaseHttpClient
import io.github.landwarderer.futon.core.network.CommonHeaders
import io.github.landwarderer.futon.sync.data.model.AuthParamsResponse
import io.github.landwarderer.futon.sync.data.model.GetItemsResponse
import io.github.landwarderer.futon.sync.data.model.HealthResponse
import io.github.landwarderer.futon.sync.data.model.LoginRequest
import io.github.landwarderer.futon.sync.data.model.LoginResponse
import io.github.landwarderer.futon.sync.data.model.PostItemsRequest
import io.github.landwarderer.futon.sync.data.model.PostItemsResponse
import io.github.landwarderer.futon.sync.data.model.RegisterRequest
import io.github.landwarderer.futon.sync.data.model.RegisterResponse
import io.github.landwarderer.futon.sync.data.model.RotatePasswordRequest
import io.github.landwarderer.futon.sync.data.model.RotatePasswordResponse
import io.github.landwarderer.futon.sync.data.model.ServerErrorResponse
import io.github.landwarderer.futon.sync.data.model.UserResponse
import io.github.landwarderer.futon.sync.data.model.VaultDownloadResult
import io.github.landwarderer.futon.sync.data.model.VaultSnapshotResponse
import io.github.landwarderer.futon.sync.data.model.VaultSyncMetaResponse
import java.net.HttpURLConnection
import javax.inject.Inject

/**
 * HTTP client for syncserver-rs endpoints (/api/health, /api/auth/ *, /api/vault/ *, /api/items).
 */
@Reusable
class SyncServerApi @Inject constructor(
	@BaseHttpClient private val okHttpClient: OkHttpClient,
) {

	private val json = Json {
		ignoreUnknownKeys = true
		encodeDefaults = true
	}

	suspend fun health(baseUrl: String): HealthResponse = withContext(Dispatchers.IO) {
		val url = normalizeBaseUrl(baseUrl).toHttpUrl().newBuilder()
			.addPathSegments("api/health")
			.build()
		val request = Request.Builder().url(url).get().build()
		executeJson(request, HealthResponse.serializer())
	}

	suspend fun getAuthParams(baseUrl: String, email: String): AuthParamsResponse = withContext(Dispatchers.IO) {
		val url = normalizeBaseUrl(baseUrl).toHttpUrl().newBuilder()
			.addPathSegments("api/auth/params")
			.addQueryParameter("email", email)
			.build()
		val request = Request.Builder().url(url).get().build()
		executeJson(request, AuthParamsResponse.serializer())
	}

	suspend fun register(baseUrl: String, payload: RegisterRequest): RegisterResponse = withContext(Dispatchers.IO) {
		val url = normalizeBaseUrl(baseUrl).toHttpUrl().newBuilder()
			.addPathSegments("api/auth/register")
			.build()
		val request = Request.Builder()
			.url(url)
			.post(encodeBody(RegisterRequest.serializer(), payload))
			.build()
		executeJson(request, RegisterResponse.serializer())
	}

	suspend fun login(baseUrl: String, payload: LoginRequest): LoginResponse = withContext(Dispatchers.IO) {
		val url = normalizeBaseUrl(baseUrl).toHttpUrl().newBuilder()
			.addPathSegments("api/auth/login")
			.build()
		val request = Request.Builder()
			.url(url)
			.post(encodeBody(LoginRequest.serializer(), payload))
			.build()
		executeJson(request, LoginResponse.serializer())
	}

	suspend fun me(baseUrl: String, token: String): UserResponse = withContext(Dispatchers.IO) {
		val url = normalizeBaseUrl(baseUrl).toHttpUrl().newBuilder()
			.addPathSegments("api/auth/me")
			.build()
		val request = Request.Builder()
			.url(url)
			.header(CommonHeaders.AUTHORIZATION, "Bearer $token")
			.get()
			.build()
		executeJson(request, UserResponse.serializer())
	}

	suspend fun rotatePassword(
		baseUrl: String,
		token: String,
		payload: RotatePasswordRequest,
	): RotatePasswordResponse = withContext(Dispatchers.IO) {
		val url = normalizeBaseUrl(baseUrl).toHttpUrl().newBuilder()
			.addPathSegments("api/auth/rotate-password")
			.build()
		val request = Request.Builder()
			.url(url)
			.header(CommonHeaders.AUTHORIZATION, "Bearer $token")
			.post(encodeBody(RotatePasswordRequest.serializer(), payload))
			.build()
		executeJson(request, RotatePasswordResponse.serializer())
	}

	suspend fun getVaultSyncMeta(baseUrl: String, token: String): VaultSyncMetaResponse = withContext(Dispatchers.IO) {
		val url = normalizeBaseUrl(baseUrl).toHttpUrl().newBuilder()
			.addPathSegments("api/vault/sync/meta")
			.build()
		val request = Request.Builder()
			.url(url)
			.header(CommonHeaders.AUTHORIZATION, "Bearer $token")
			.get()
			.build()
		executeJson(request, VaultSyncMetaResponse.serializer())
	}

	suspend fun downloadVaultSnapshot(
		baseUrl: String,
		token: String,
		ifNoneMatchVersion: Long? = null,
	): VaultDownloadResult = withContext(Dispatchers.IO) {
		val url = normalizeBaseUrl(baseUrl).toHttpUrl().newBuilder()
			.addPathSegments("api/vault/sync")
			.build()
		val builder = Request.Builder()
			.url(url)
			.header(CommonHeaders.AUTHORIZATION, "Bearer $token")
			.get()
		if (ifNoneMatchVersion != null && ifNoneMatchVersion > 0L) {
			builder.header(HEADER_IF_NONE_MATCH, "\"$ifNoneMatchVersion\"")
		}
		okHttpClient.newCall(builder.build()).await().use { response ->
			when (response.code) {
				HttpURLConnection.HTTP_NOT_MODIFIED -> VaultDownloadResult.NotModified
				HttpURLConnection.HTTP_NOT_FOUND -> VaultDownloadResult.NotFound
				in 200..299 -> {
					val version = parseEtagVersion(response.header(HEADER_ETAG))
						?: throw SyncApiException("Missing or invalid ETag header", response.code)
					val blob = readBodyBytesBounded(response, MAX_VAULT_BYTES)
					VaultDownloadResult.Snapshot(version = version, encryptedBlob = blob)
				}

				else -> throw parseError(response)
			}
		}
	}

	suspend fun uploadVaultSnapshot(
		baseUrl: String,
		token: String,
		encryptedBlob: ByteArray,
		ifMatchVersion: Long? = null,
	): VaultSnapshotResponse = withContext(Dispatchers.IO) {
		require(encryptedBlob.size <= MAX_VAULT_BYTES) {
			"Encrypted vault snapshot (${encryptedBlob.size} bytes) exceeds 25 MB server limit"
		}
		val url = normalizeBaseUrl(baseUrl).toHttpUrl().newBuilder()
			.addPathSegments("api/vault/sync")
			.build()
		val builder = Request.Builder()
			.url(url)
			.header(CommonHeaders.AUTHORIZATION, "Bearer $token")
			.post(encryptedBlob.toRequestBody(MEDIA_TYPE_OCTET))
		if (ifMatchVersion != null && ifMatchVersion > 0L) {
			builder.header(HEADER_IF_MATCH, "\"$ifMatchVersion\"")
		}
		executeJson(builder.build(), VaultSnapshotResponse.serializer())
	}

	suspend fun getItems(
		baseUrl: String,
		token: String,
		sinceTimestampMs: Long? = null,
		limit: Int? = null,
		cursor: String? = null,
	): GetItemsResponse = withContext(Dispatchers.IO) {
		val urlBuilder = normalizeBaseUrl(baseUrl).toHttpUrl().newBuilder()
			.addPathSegments("api/items")
		if (sinceTimestampMs != null && sinceTimestampMs > 0L) {
			urlBuilder.addQueryParameter("since", sinceTimestampMs.toString())
		}
		if (limit != null && limit > 0) {
			urlBuilder.addQueryParameter("limit", limit.toString())
		}
		if (!cursor.isNullOrBlank()) {
			urlBuilder.addQueryParameter("cursor", cursor)
		}
		val request = Request.Builder()
			.url(urlBuilder.build())
			.header(CommonHeaders.AUTHORIZATION, "Bearer $token")
			.get()
			.build()
		executeJson(request, GetItemsResponse.serializer())
	}

	suspend fun postItems(
		baseUrl: String,
		token: String,
		payload: PostItemsRequest,
	): PostItemsResponse = withContext(Dispatchers.IO) {
		val bodyBytes = json.encodeToString(PostItemsRequest.serializer(), payload).toByteArray(Charsets.UTF_8)
		require(bodyBytes.size <= MAX_ITEMS_BYTES) {
			"Items payload (${bodyBytes.size} bytes) exceeds 2 MB server limit"
		}
		val url = normalizeBaseUrl(baseUrl).toHttpUrl().newBuilder()
			.addPathSegments("api/items")
			.build()
		val request = Request.Builder()
			.url(url)
			.header(CommonHeaders.AUTHORIZATION, "Bearer $token")
			.post(bodyBytes.toRequestBody(MEDIA_TYPE_JSON))
			.build()
		executeJson(request, PostItemsResponse.serializer())
	}

	private fun <T> encodeBody(serializer: SerializationStrategy<T>, value: T) =
		json.encodeToString(serializer, value).toRequestBody(MEDIA_TYPE_JSON)

	private suspend fun <T> executeJson(
		request: Request,
		deserializer: DeserializationStrategy<T>,
	): T {
		return okHttpClient.newCall(request).await().use { response ->
			if (!response.isSuccessful) {
				throw parseError(response)
			}
			val raw = readBodyBytesBounded(response, MAX_JSON_RESPONSE_BYTES).toString(Charsets.UTF_8)
			json.decodeFromString(deserializer, raw)
		}
	}

	private fun readBodyBytesBounded(response: Response, maxBytes: Int): ByteArray {
		val body = response.body
		val contentLength = body.contentLength()
		if (contentLength > maxBytes) {
			throw SyncApiException(
				"Response size ($contentLength bytes) exceeds $maxBytes byte limit",
				response.code,
			)
		}
		val source = body.source()
		val buffer = Buffer()
		var total = 0L
		while (true) {
			val read = source.read(buffer, 8192L)
			if (read == -1L) break
			total += read
			if (total > maxBytes) {
				throw SyncApiException("Response exceeds $maxBytes byte limit", response.code)
			}
		}
		return buffer.readByteArray()
	}

	private fun parseError(response: Response): SyncApiException {
		val rawBody = runCatching {
			readBodyBytesBounded(response, MAX_ERROR_BODY_BYTES).toString(Charsets.UTF_8)
		}.getOrNull().orEmpty()
		val parsedMessage = runCatching {
			json.decodeFromString(ServerErrorResponse.serializer(), rawBody).error
		}.getOrNull()
		val message = parsedMessage?.takeIf { it.isNotBlank() }
			?: rawBody.trim('"').ifBlank { response.message.ifBlank { "HTTP ${response.code}" } }
		return SyncApiException(message, response.code)
	}

	internal fun parseEtagVersion(etag: String?): Long? {
		if (etag.isNullOrBlank()) return null
		val cleaned = etag.trim()
			.removePrefix("W/")
			.trim()
			.trim('"')
			.trim()
		return cleaned.toLongOrNull()
	}

	internal fun normalizeBaseUrl(baseUrl: String): String {
		val trimmed = baseUrl.trim().trimEnd('/')
		require(trimmed.isNotEmpty()) { "Sync server URL cannot be blank" }
		val withScheme = when {
			trimmed.startsWith("https://", ignoreCase = true) -> trimmed
			trimmed.contains("://") -> throw IllegalArgumentException("Sync server URL must use HTTPS")
			else -> "https://$trimmed"
		}
		val parsed = withScheme.toHttpUrl()
		require(parsed.isHttps) { "Sync server URL must use HTTPS" }
		return withScheme
	}

	companion object {
		const val MAX_VAULT_BYTES = 25 * 1024 * 1024
		const val MAX_ITEMS_BYTES = 2 * 1024 * 1024
		const val MAX_JSON_RESPONSE_BYTES = 16 * 1024 * 1024
		private const val MAX_ERROR_BODY_BYTES = 64 * 1024
		private const val HEADER_ETAG = "ETag"
		private const val HEADER_IF_MATCH = "If-Match"
		private const val HEADER_IF_NONE_MATCH = "If-None-Match"
		private val MEDIA_TYPE_JSON = "application/json; charset=utf-8".toMediaType()
		private val MEDIA_TYPE_OCTET = "application/octet-stream".toMediaType()
	}
}
