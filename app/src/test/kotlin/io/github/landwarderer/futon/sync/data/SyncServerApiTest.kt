package io.github.landwarderer.futon.sync.data

import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import io.github.landwarderer.futon.core.exceptions.SyncApiException
import io.github.landwarderer.futon.sync.data.model.LoginRequest
import io.github.landwarderer.futon.sync.data.model.PostItemsRequest
import io.github.landwarderer.futon.sync.data.model.RegisterRequest
import io.github.landwarderer.futon.sync.data.model.RotatePasswordRequest
import io.github.landwarderer.futon.sync.data.model.VaultDownloadResult
import io.github.landwarderer.futon.sync.data.model.VaultItemUpsertDto

class SyncServerApiTest {

	private fun createApi(handler: (okhttp3.Request) -> Response): SyncServerApi {
		val client = OkHttpClient.Builder()
			.addInterceptor(Interceptor { chain -> handler(chain.request()) })
			.build()
		return SyncServerApi(client)
	}

	private fun jsonResponse(
		request: okhttp3.Request,
		code: Int,
		body: String,
		headers: Map<String, String> = emptyMap(),
	): Response {
		val builder = Response.Builder()
			.request(request)
			.protocol(Protocol.HTTP_1_1)
			.code(code)
			.message("OK")
			.body(body.toResponseBody("application/json".toMediaType()))
		headers.forEach { (k, v) -> builder.header(k, v) }
		return builder.build()
	}

	@Test
	fun authFlow_parsesParamsRegisterLoginAndRotate() = runTest {
		val api = createApi { req ->
			when (req.url.encodedPath) {
				"/api/auth/params" -> {
					assertEquals("alice@example.com", req.url.queryParameter("email"))
					jsonResponse(
						req,
						200,
						"""{"kdf_salt":"c2FsdA==","kdf_memory_kb":65536,"kdf_iterations":3,"kdf_parallelism":1}""",
					)
				}

				"/api/auth/register" -> jsonResponse(
					req,
					201,
					"""{"token":"jwt-1","user_id":"uid-1","email":"alice@example.com"}""",
				)

				"/api/auth/login" -> jsonResponse(
					req,
					200,
					"""{"token":"jwt-2","user_id":"uid-1","wrapped_vault_key":"v1.a.b","kdf_salt":"c2FsdA==","kdf_memory_kb":65536,"kdf_iterations":3,"kdf_parallelism":1}""",
				)

				"/api/auth/rotate-password" -> {
					assertEquals("Bearer jwt-2", req.header("Authorization"))
					jsonResponse(req, 200, """{"status":"password_rotated"}""")
				}

				else -> error("Unexpected path ${req.url.encodedPath}")
			}
		}

		val params = api.getAuthParams("https://sync.example.com", "alice@example.com")
		assertEquals("c2FsdA==", params.kdfSalt)
		assertEquals(65536, params.kdfMemoryKb)

		val reg = api.register(
			"https://sync.example.com",
			RegisterRequest("alice@example.com", "authKey", "c2FsdA==", 65536, 3, 1, "v1.a.b"),
		)
		assertEquals("uid-1", reg.userId)

		val login = api.login("https://sync.example.com", LoginRequest("alice@example.com", "authKey"))
		assertEquals("jwt-2", login.token)

		val rotated = api.rotatePassword(
			"https://sync.example.com",
			login.token,
			RotatePasswordRequest("authKey", "newAuth", "bmV3", 65536, 3, 1, "v1.c.d"),
		)
		assertEquals("password_rotated", rotated.status)
	}

	@Test
	fun vaultSync_handlesEtag304And412Conflict() = runTest {
		val payload = byteArrayOf(1, 2, 3, 4, 5)
		val api = createApi { req ->
			when {
				req.method == "GET" && req.header("If-None-Match") == "\"3\"" -> {
					Response.Builder()
						.request(req)
						.protocol(Protocol.HTTP_1_1)
						.code(304)
						.message("Not Modified")
						.header("ETag", "\"3\"")
						.body(ByteArray(0).toResponseBody(null))
						.build()
				}

				req.method == "GET" -> {
					Response.Builder()
						.request(req)
						.protocol(Protocol.HTTP_1_1)
						.code(200)
						.message("OK")
						.header("ETag", "\"3\"")
						.body(payload.toResponseBody("application/octet-stream".toMediaType()))
						.build()
				}

				req.method == "POST" && req.header("If-Match") == "\"2\"" -> {
					jsonResponse(req, 412, """{"error":"ETag mismatch"}""")
				}

				req.method == "POST" && req.header("If-Match") == "\"3\"" -> {
					jsonResponse(req, 200, """{"version":4,"updated_at":1700000000000,"size_bytes":5}""")
				}

				else -> error("Unexpected request")
			}
		}

		val downloaded = api.downloadVaultSnapshot("https://sync.example.com", "tok")
		assertTrue(downloaded is VaultDownloadResult.Snapshot)
		downloaded as VaultDownloadResult.Snapshot
		assertEquals(3L, downloaded.version)
		assertArrayEquals(payload, downloaded.encryptedBlob)

		val cached = api.downloadVaultSnapshot("https://sync.example.com", "tok", ifNoneMatchVersion = 3L)
		assertEquals(VaultDownloadResult.NotModified, cached)

		try {
			api.uploadVaultSnapshot("https://sync.example.com", "tok", payload, ifMatchVersion = 2L)
			fail("Expected 412 SyncApiException")
		} catch (conflictEx: SyncApiException) {
			assertEquals(412, conflictEx.code)
			assertEquals("ETag mismatch", conflictEx.message)
		}

		val uploaded = api.uploadVaultSnapshot("https://sync.example.com", "tok", payload, ifMatchVersion = 3L)
		assertEquals(4L, uploaded.version)
	}

	@Test
	fun granularItems_fetchesDeltasAndPostsTombstones() = runTest {
		val api = createApi { req ->
			when (req.method) {
				"GET" -> {
					assertEquals("1700000000000", req.url.queryParameter("since"))
					jsonResponse(
						req,
						200,
						"""{"items":[{"id":"history:1","encrypted_payload":"v1.a.b","version":2,"deleted_at":1700000005000,"created_at":1700000000000,"updated_at":1700000005000}],"server_timestamp":1700000006000}""",
					)
				}

				"POST" -> jsonResponse(
					req,
					200,
					"""{"synced":[{"id":"history:1","version":3,"updated_at":1700000007000}],"server_timestamp":1700000007000}""",
				)

				else -> error("Unexpected method")
			}
		}

		val delta = api.getItems("https://sync.example.com", "tok", sinceTimestampMs = 1700000000000L)
		assertEquals(1, delta.items.size)
		assertEquals(1700000005000L, delta.items.first().deletedAt)

		val pushed = api.postItems(
			"https://sync.example.com",
			"tok",
			PostItemsRequest(listOf(VaultItemUpsertDto("history:1", "v1.x.y", deletedAt = 1700000005000L))),
		)
		assertEquals(3L, pushed.synced.first().version)
		assertEquals(1700000007000L, pushed.serverTimestamp)
	}

	@Test
	fun normalizeBaseUrl_rejectsHttpAndAllowsHttps() {
		assertEquals("https://sync.example.com", createApi { error("unused") }.normalizeBaseUrl("https://sync.example.com/"))
		assertEquals("https://sync.example.com", createApi { error("unused") }.normalizeBaseUrl("sync.example.com"))
		try {
			createApi { error("unused") }.normalizeBaseUrl("http://sync.example.com")
			fail("Expected IllegalArgumentException for http://")
		} catch (_: IllegalArgumentException) {
		}
	}

	@Test
	fun getItems_supportsCursorPaginationAndRejectsOversizedBody() = runTest {
		val api = createApi { req ->
			when (req.url.queryParameter("cursor")) {
				null -> jsonResponse(
					req,
					200,
					"""{"items":[{"id":"history:1","encrypted_payload":"v1.a.b","version":1,"created_at":10,"updated_at":10}],"server_timestamp":100,"next_cursor":"c2","has_more":true}""",
				)

				"c2" -> jsonResponse(
					req,
					200,
					"""{"items":[{"id":"history:2","encrypted_payload":"v1.c.d","version":2,"created_at":20,"updated_at":20}],"server_timestamp":110,"has_more":false}""",
				)

				else -> error("Unexpected cursor")
			}
		}

		val p1 = api.getItems("https://sync.example.com", "tok", sinceTimestampMs = 1L, limit = 1)
		assertTrue(p1.hasMore)
		assertEquals("c2", p1.nextCursor)

		val p2 = api.getItems("https://sync.example.com", "tok", sinceTimestampMs = 1L, limit = 1, cursor = p1.nextCursor)
		assertEquals(false, p2.hasMore)
		assertEquals("history:2", p2.items.single().id)

		val oversizedApi = createApi { req ->
			val oversizedBody = ByteArray(SyncServerApi.MAX_JSON_RESPONSE_BYTES + 1) { 'a'.code.toByte() }
			Response.Builder()
				.request(req)
				.protocol(Protocol.HTTP_1_1)
				.code(200)
				.message("OK")
				.body(oversizedBody.toResponseBody("application/json".toMediaType()))
				.build()
		}
		try {
			oversizedApi.health("https://sync.example.com")
			fail("Expected SyncApiException for oversized body")
		} catch (e: SyncApiException) {
			assertTrue(e.message!!.contains("exceeds"))
		}
	}
}
