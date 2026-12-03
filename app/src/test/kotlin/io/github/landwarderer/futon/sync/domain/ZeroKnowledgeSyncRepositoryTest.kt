package io.github.landwarderer.futon.sync.domain

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Resources
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.mockito.Mockito
import io.github.landwarderer.futon.R
import io.github.landwarderer.futon.backups.data.BackupRepository
import io.github.landwarderer.futon.bookmarks.data.BookmarkEntity
import io.github.landwarderer.futon.bookmarks.data.BookmarksDao
import io.github.landwarderer.futon.core.db.MangaDatabase
import io.github.landwarderer.futon.core.db.dao.MangaDao
import io.github.landwarderer.futon.core.db.dao.MangaSourcesDao
import io.github.landwarderer.futon.core.db.dao.TagsDao
import io.github.landwarderer.futon.core.db.entity.MangaEntity
import io.github.landwarderer.futon.core.db.entity.MangaWithTags
import io.github.landwarderer.futon.core.db.entity.TagEntity
import io.github.landwarderer.futon.core.prefs.AppSettings
import io.github.landwarderer.futon.explore.data.MangaSourcesRepository
import io.github.landwarderer.futon.favourites.data.FavouriteCategoriesDao
import io.github.landwarderer.futon.favourites.data.FavouriteCategoryEntity
import io.github.landwarderer.futon.favourites.data.FavouriteEntity
import io.github.landwarderer.futon.favourites.data.FavouriteManga
import io.github.landwarderer.futon.favourites.data.FavouritesDao
import io.github.landwarderer.futon.filter.data.SavedFiltersRepository
import io.github.landwarderer.futon.history.data.HistoryDao
import io.github.landwarderer.futon.history.data.HistoryEntity
import io.github.landwarderer.futon.history.data.HistoryWithManga
import io.github.landwarderer.futon.reader.data.TapGridSettings
import io.github.landwarderer.futon.scrobbling.common.data.ScrobblingDao
import io.github.landwarderer.futon.stats.data.StatsDao
import io.github.landwarderer.futon.sync.crypto.AndroidKeystoreCipher
import io.github.landwarderer.futon.sync.crypto.Argon2KeyDeriver
import io.github.landwarderer.futon.sync.crypto.VaultKeyStore
import io.github.landwarderer.futon.sync.crypto.ZeroKnowledgeCrypto
import io.github.landwarderer.futon.sync.crypto.ZstdCodec
import io.github.landwarderer.futon.sync.data.SyncServerApi
import io.github.landwarderer.futon.sync.data.model.GetItemsResponse
import io.github.landwarderer.futon.sync.data.model.GranularSyncItemPayload
import io.github.landwarderer.futon.sync.data.model.PostItemsRequest
import io.github.landwarderer.futon.sync.data.model.PostItemsResponse
import io.github.landwarderer.futon.sync.data.model.VaultItemDto
import io.github.landwarderer.futon.sync.data.model.VaultItemSyncResultDto
import io.github.landwarderer.futon.sync.data.model.VaultItemUpsertDto
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class ZeroKnowledgeSyncRepositoryTest {

	private val json = Json {
		ignoreUnknownKeys = true
		encodeDefaults = true
	}

	private val crypto = ZeroKnowledgeCrypto(
		object : Argon2KeyDeriver {
			override suspend fun deriveMasterKey(
				password: ByteArray,
				salt: ByteArray,
				memoryKb: Int,
				iterations: Int,
				parallelism: Int,
			): ByteArray = MessageDigest.getInstance("SHA-256").digest(password + salt)
		},
	)

	private val userId = "user-1"
	private val vaultKey = ByteArray(32) { (it + 1).toByte() }

	@Test
	fun pullThenPush_doesNotResurrectLocalDeletedHistoryCategoryOrFavourite() = runTest {
		val now = System.currentTimeMillis()
		val remoteTs = now - 5_000L
		val db = FakeDb()
		val manga = sampleManga(101L)
		db.manga[101L] = manga
		db.categories[1] = sampleCategory(1, "sync-cat-1", createdAt = now - 10_000L, updatedAt = now, deletedAt = now)
		db.history[101L] = sampleHistory(101L, updatedAt = now - 6_000L, deletedAt = now)
		db.favourites[101L to 1L] = sampleFavourite(101L, 1L, createdAt = now - 6_000L, deletedAt = now)

		val pushedItems = ArrayList<VaultItemUpsertDto>()
		val remoteItems = listOf(
			encryptedRemoteItem(
				id = "category:sync-cat-1",
				payload = GranularSyncItemPayload.CategoryItem(
					sampleCategory(99, "sync-cat-1", createdAt = now - 10_000L, updatedAt = remoteTs, deletedAt = 0L),
				),
				updatedAt = remoteTs,
			),
			encryptedRemoteItem(
				id = "history:101",
				payload = GranularSyncItemPayload.HistoryItem(
					HistoryWithManga(sampleHistory(101L, updatedAt = remoteTs, deletedAt = 0L), manga, emptyList()),
				),
				updatedAt = remoteTs,
			),
			encryptedRemoteItem(
				id = "favourite:101:sync-cat-1",
				payload = GranularSyncItemPayload.FavouriteItem(
					FavouriteManga(
						sampleFavourite(101L, 99L, createdAt = remoteTs, deletedAt = 0L),
						manga,
						listOf(sampleCategory(99, "sync-cat-1", createdAt = now - 10_000L, updatedAt = remoteTs, deletedAt = 0L)),
						emptyList(),
					),
				),
				updatedAt = remoteTs,
			),
		)

		val harness = createHarness(db) { req ->
			when {
				req.method == "GET" && req.url.encodedPath == "/api/items" ->
					jsonResp(req, 200, json.encodeToString(GetItemsResponse.serializer(), GetItemsResponse(remoteItems, remoteTs + 100L)))

				req.method == "POST" && req.url.encodedPath == "/api/items" -> {
					val body = readRequestBody(req)
					val posted = json.decodeFromString(PostItemsRequest.serializer(), body)
					pushedItems += posted.items
					jsonResp(
						req,
						200,
						json.encodeToString(
							PostItemsResponse.serializer(),
							PostItemsResponse(
								posted.items.map { VaultItemSyncResultDto(it.id, 1L, now + 100L) },
								now + 100L,
							),
						),
					)
				}

				else -> error("Unexpected ${req.method} ${req.url.encodedPath}")
			}
		}

		harness.repo.syncGranularItemsOnly()

		// Local tombstones must remain deleted and NOT be resurrected by older remote upserts
		assertEquals(now, db.history[101L]!!.deletedAt)
		assertEquals(now, db.categories[1]!!.deletedAt)
		assertEquals(now, db.favourites[101L to 1L]!!.deletedAt)

		// And tombstones must be pushed to the server
		val pushedById = pushedItems.associateBy { it.id }
		assertEquals(now, pushedById["history:101"]?.deletedAt)
		assertEquals(now, pushedById["category:sync-cat-1"]?.deletedAt)
		assertEquals(now, pushedById["favourite:101:sync-cat-1"]?.deletedAt)
	}

	@Test
	fun granularSync_cursorAdvancesOnlyToPullTimestampAndHoldsOnDecryptFailure() = runTest {
		val db = FakeDb()
		val manga = sampleManga(10L)
		db.manga[10L] = manga
		db.history[10L] = sampleHistory(10L, updatedAt = 500L, deletedAt = 0L)

		val concurrentItem = encryptedRemoteItem(
			id = "history:20",
			payload = GranularSyncItemPayload.HistoryItem(
				HistoryWithManga(sampleHistory(20L, updatedAt = 1500L, deletedAt = 0L), sampleManga(20L), emptyList()),
			),
			updatedAt = 1500L,
		)

		val getCall = AtomicInteger(0)
		var returnCorrupt = false
		val seenSince = ArrayList<String?>()

		val harness = createHarness(db) { req ->
			when {
				req.method == "GET" && req.url.encodedPath == "/api/items" -> {
					seenSince += req.url.queryParameter("since")
					val items = when {
						returnCorrupt -> listOf(
							VaultItemDto("history:999", userId, "v1.bad.bad", 1L, null, 1200L, 1200L),
						)
						getCall.getAndIncrement() == 0 -> emptyList()
						else -> listOf(concurrentItem)
					}
					val ts = if (getCall.get() <= 1) 1000L else 1600L
					jsonResp(req, 200, json.encodeToString(GetItemsResponse.serializer(), GetItemsResponse(items, ts)))
				}

				req.method == "POST" && req.url.encodedPath == "/api/items" -> {
					// Push finishes at server_timestamp=2000 (after concurrent write at 1500)
					jsonResp(req, 200, """{"synced":[],"server_timestamp":2000}""")
				}

				else -> error("Unexpected ${req.method} ${req.url.encodedPath}")
			}
		}

		// Sync 1: pull serverTimestamp=1000, push serverTimestamp=2000 -> cursor must stay 1000
		harness.repo.syncGranularItemsOnly()
		assertEquals(1000L, harness.keyStore.itemsSinceTimestamp)

		// Sync 2: sends since=1000 and receives concurrent item from t=1500
		harness.repo.syncGranularItemsOnly()
		assertEquals("1000", seenSince[1])
		assertNotNull(db.history[20L])
		assertEquals(1600L, harness.keyStore.itemsSinceTimestamp)

		// Sync 3 & 4: corrupt item fails decrypt -> holds cursor and surfaces clear error for attempts 1 & 2
		returnCorrupt = true
		try {
			harness.repo.syncGranularItemsOnly()
			fail("Expected decrypt failure on attempt 1")
		} catch (_: Exception) {
		}
		assertEquals(1600L, harness.keyStore.itemsSinceTimestamp)
		assertTrue(harness.keyStore.sessionState.value.lastError?.contains("attempt 1/3") == true)

		try {
			harness.repo.syncGranularItemsOnly()
			fail("Expected decrypt failure on attempt 2")
		} catch (_: Exception) {
		}
		assertEquals(1600L, harness.keyStore.itemsSinceTimestamp)
		assertTrue(harness.keyStore.sessionState.value.lastError?.contains("attempt 2/3") == true)

		// Attempt 3: skips the unreadable item, advances cursor, and records warning
		harness.repo.syncGranularItemsOnly()
		assertEquals(1600L, harness.keyStore.itemsSinceTimestamp)
		assertTrue(harness.keyStore.sessionState.value.lastError?.contains("Skipped 1 unreadable") == true)
	}

	@Test
	fun granularSync_skipsUnknownPayloadTypesWithoutWedgingCursor() = runTest {
		val db = FakeDb()
		val unknownEnvelope = crypto.encryptEnvelope(
			key = vaultKey,
			plaintext = """{"type":"future_item_v2","foo":"bar"}""".toByteArray(Charsets.UTF_8),
			aad = crypto.aadForItem(userId, "future:1"),
		)
		val unknownDto = VaultItemDto("future:1", userId, unknownEnvelope, 1L, null, 2500L, 2500L)

		val harness = createHarness(db) { req ->
			when {
				req.method == "GET" && req.url.encodedPath == "/api/items" ->
					jsonResp(req, 200, json.encodeToString(GetItemsResponse.serializer(), GetItemsResponse(listOf(unknownDto), 2600L)))

				req.method == "POST" && req.url.encodedPath == "/api/items" ->
					jsonResp(req, 200, """{"synced":[],"server_timestamp":2600}""")

				else -> error("Unexpected ${req.method} ${req.url.encodedPath}")
			}
		}

		harness.repo.syncGranularItemsOnly()
		assertEquals(2600L, harness.keyStore.itemsSinceTimestamp)
		assertNull(harness.keyStore.sessionState.value.lastError)
	}

	@Test
	fun firstSync_mergesWithoutOverwritingNewerLocalDataOrSettings_andUseServerClearsLocalRows() = runTest {
		val db = FakeDb()
		val localManga = sampleManga(1L)
		val localOnlyManga = sampleManga(2L)
		val serverManga = sampleManga(1L)
		db.manga[1L] = localManga
		db.manga[2L] = localOnlyManga
		db.history[1L] = sampleHistory(1L, page = 42, updatedAt = 5000L, deletedAt = 0L)
		db.history[2L] = sampleHistory(2L, page = 7, updatedAt = 4000L, deletedAt = 0L)

		// Build a server snapshot with older progress for manga 1 (updatedAt=1000, page=3) + settings
		val serverBackupDb = FakeDb().apply {
			manga[1L] = serverManga
			history[1L] = sampleHistory(1L, page = 3, updatedAt = 1000L, deletedAt = 0L)
		}
		val serverBackupHarness = createHarness(serverBackupDb) { error("unused") }
		serverBackupHarness.appSettingsMap["theme"] = "server_dark"
		val snapshotBlob = serverBackupHarness.repo.exportEncryptedSnapshotBytes()

		val harness = createHarness(db) { req ->
			when {
				req.method == "GET" && req.url.encodedPath == "/api/vault/sync/meta" ->
					jsonResp(req, 200, """{"exists":true,"version":2,"updated_at":1000,"size_bytes":${snapshotBlob.size}}""")

				req.method == "GET" && req.url.encodedPath == "/api/vault/sync" ->
					Response.Builder()
						.request(req)
						.protocol(Protocol.HTTP_1_1)
						.code(200)
						.message("OK")
						.header("ETag", "\"2\"")
						.body(snapshotBlob.toResponseBody("application/octet-stream".toMediaType()))
						.build()

				req.method == "GET" && req.url.encodedPath == "/api/items" ->
					jsonResp(req, 200, """{"items":[],"server_timestamp":1000}""")

				req.method == "POST" && req.url.encodedPath == "/api/items" ->
					jsonResp(req, 200, """{"synced":[],"server_timestamp":1000}""")

				else -> error("Unexpected ${req.method} ${req.url.encodedPath}")
			}
		}
		harness.appSettingsMap["theme"] = "local_light"

		// First sync merges snapshot: newer local page=42 must stay, and local settings must NOT be overwritten
		harness.repo.syncAll(includeVaultSnapshot = false)
		assertEquals(42, db.history[1L]!!.page)
		assertEquals("local_light", harness.appSettingsMap["theme"])
		assertNotNull(db.history[2L])

		// USE_SERVER must remove local-only manga 2 and restore server's page=3 and settings
		val outcome = harness.repo.resolveConflict(ConflictResolution.USE_SERVER)
		assertTrue(outcome is VaultSyncOutcome.Success)
		assertNull(db.history[2L])
		assertEquals(3, db.history[1L]!!.page)
		assertEquals("server_dark", harness.appSettingsMap["theme"])
	}

	@Test
	fun multiDevice_downloadsNewerSnapshotBeforeUploadAndBlocksBlindUploadWhenVersionZero() = runTest {
		val db = FakeDb()
		val serverBlob = createHarness(FakeDb()) { error("unused") }.repo.exportEncryptedSnapshotBytes()
		val seenIfMatch = ArrayList<String?>()

		val harness = createHarness(db) { req ->
			when {
				req.method == "GET" && req.url.encodedPath == "/api/vault/sync/meta" ->
					jsonResp(req, 200, """{"exists":true,"version":5,"updated_at":2000,"size_bytes":${serverBlob.size}}""")

				req.method == "GET" && req.url.encodedPath == "/api/vault/sync" ->
					Response.Builder()
						.request(req)
						.protocol(Protocol.HTTP_1_1)
						.code(200)
						.message("OK")
						.header("ETag", "\"5\"")
						.body(serverBlob.toResponseBody("application/octet-stream".toMediaType()))
						.build()

				req.method == "GET" && req.url.encodedPath == "/api/items" ->
					jsonResp(req, 200, """{"items":[],"server_timestamp":2000}""")

				req.method == "POST" && req.url.encodedPath == "/api/vault/sync" -> {
					seenIfMatch += req.header("If-Match")
					jsonResp(req, 200, """{"version":6,"updated_at":2100,"size_bytes":100}""")
				}

				else -> error("Unexpected ${req.method} ${req.url.encodedPath}")
			}
		}

		// Case A: uploadVaultSnapshot() directly with snapshotVersion==0 while remote exists must Conflict, not overwrite
		val conflict = harness.repo.uploadVaultSnapshot(forceOverwrite = false)
		assertTrue(conflict is VaultSyncOutcome.Conflict)
		assertEquals(5L, (conflict as VaultSyncOutcome.Conflict).expectedVersion)
		assertTrue(seenIfMatch.isEmpty())

		// Case B: syncAll(true) after itemsSinceTimestamp > 0 still downloads v5 first and uploads with If-Match: "5"
		harness.keyStore.itemsSinceTimestamp = 1000L
		val outcome = harness.repo.syncAll(includeVaultSnapshot = true)
		assertTrue(outcome is VaultSyncOutcome.Success)
		assertEquals(6L, (outcome as VaultSyncOutcome.Success).version)
		assertEquals(listOf("\"5\""), seenIfMatch)
	}

	@Test
	fun bookmarkTombstone_survivesPushFailureAndDeletesOnReceivingDevice() = runTest {
		val dbA = FakeDb()
		val dbB = FakeDb()
		val manga = sampleManga(55L)
		val bm = BookmarkEntity(55L, 777L, 1L, 3, 0, "https://img", 1000L, 0.25f)
		dbA.manga[55L] = manga
		dbB.manga[55L] = manga
		dbB.bookmarks[777L] = bm

		val serverItems = ArrayList<VaultItemDto>()
		var failPost = true

		val harnessA = createHarness(dbA) { req ->
			when {
				req.method == "GET" && req.url.encodedPath == "/api/items" ->
					jsonResp(req, 200, """{"items":[],"server_timestamp":1000}""")

				req.method == "POST" && req.url.encodedPath == "/api/items" -> {
					if (failPost) {
						jsonResp(req, 500, """{"error":"temporary outage"}""")
					} else {
						val posted = json.decodeFromString(PostItemsRequest.serializer(), readRequestBody(req))
						posted.items.forEach {
							serverItems += VaultItemDto(it.id, userId, it.encryptedPayload, 1L, it.deletedAt, 2000L, 2000L)
						}
						jsonResp(req, 200, """{"synced":[],"server_timestamp":2000}""")
					}
				}

				else -> error("Unexpected ${req.method} ${req.url.encodedPath}")
			}
		}

		// Simulate previously known bookmark that has now been deleted locally on Device A
		harnessA.keyStore.saveKnownBookmarkIds(setOf("bookmark:55:777"))
		harnessA.keyStore.itemsSinceTimestamp = 1000L
		harnessA.keyStore.lastLocalPushTimestamp = 1000L

		try {
			harnessA.repo.syncGranularItemsOnly()
			fail("Expected HTTP 500 failure")
		} catch (_: Exception) {
		}
		// Must NOT forget the removed bookmark when push fails
		assertEquals(setOf("bookmark:55:777"), harnessA.keyStore.getKnownBookmarkIds())

		// Retry succeeds and emits BookmarkTombstone
		failPost = false
		harnessA.repo.syncGranularItemsOnly()
		assertTrue(harnessA.keyStore.getKnownBookmarkIds().isEmpty())
		assertEquals(1, serverItems.size)
		assertNotNull(serverItems[0].deletedAt)

		// Device B pulls the BookmarkTombstone and deletes local bookmark 777L
		val harnessB = createHarness(dbB) { req ->
			when {
				req.method == "GET" && req.url.encodedPath == "/api/items" ->
					jsonResp(req, 200, json.encodeToString(GetItemsResponse.serializer(), GetItemsResponse(serverItems, 2000L)))

				req.method == "POST" && req.url.encodedPath == "/api/items" ->
					jsonResp(req, 200, """{"synced":[],"server_timestamp":2100}""")

				else -> error("Unexpected ${req.method} ${req.url.encodedPath}")
			}
		}
		harnessB.repo.syncGranularItemsOnly()
		assertNull(dbB.bookmarks[777L])
	}

	@Test
	fun categoryEditsAndCrossDeviceSyncIds_doNotCollideOnLocalCategoryId() = runTest {
		val dbA = FakeDb()
		val dbB = FakeDb()
		val manga = sampleManga(88L)
		dbA.manga[88L] = manga
		// Device A has categoryId=1 ("cat-uuid-A", renamed at updatedAt=3000)
		val catA = sampleCategory(1, "cat-uuid-A", title = "Action Renamed", createdAt = 100L, updatedAt = 3000L, deletedAt = 0L)
		dbA.categories[1] = catA
		dbA.favourites[88L to 1L] = sampleFavourite(88L, 1L, createdAt = 3000L, deletedAt = 0L)

		// Device B ALSO has local categoryId=1, but for a completely different category ("cat-uuid-B")
		val catB = sampleCategory(1, "cat-uuid-B", title = "Comedy", createdAt = 100L, updatedAt = 100L, deletedAt = 0L)
		dbB.categories[1] = catB

		val serverItems = ArrayList<VaultItemDto>()
		val harnessA = createHarness(dbA) { req ->
			when {
				req.method == "GET" && req.url.encodedPath == "/api/items" ->
					jsonResp(req, 200, """{"items":[],"server_timestamp":3000}""")

				req.method == "POST" && req.url.encodedPath == "/api/items" -> {
					val posted = json.decodeFromString(PostItemsRequest.serializer(), readRequestBody(req))
					posted.items.forEach {
						serverItems += VaultItemDto(it.id, userId, it.encryptedPayload, 1L, it.deletedAt, 3000L, 3000L)
					}
					jsonResp(req, 200, """{"synced":[],"server_timestamp":3000}""")
				}

				else -> error("Unexpected ${req.method} ${req.url.encodedPath}")
			}
		}
		harnessA.keyStore.lastLocalPushTimestamp = 2500L // After createdAt=100, before updatedAt=3000
		harnessA.repo.syncGranularItemsOnly()

		// Category edit (updatedAt=3000 >= 2500) must have been pushed!
		assertTrue(serverItems.any { it.id == "category:cat-uuid-A" })
		assertTrue(serverItems.any { it.id == "favourite:88:cat-uuid-A" })

		// Device B pulls Device A's category and favourite
		val harnessB = createHarness(dbB) { req ->
			when {
				req.method == "GET" && req.url.encodedPath == "/api/items" ->
					jsonResp(req, 200, json.encodeToString(GetItemsResponse.serializer(), GetItemsResponse(serverItems, 3000L)))

				req.method == "POST" && req.url.encodedPath == "/api/items" ->
					jsonResp(req, 200, """{"synced":[],"server_timestamp":3100}""")

				else -> error("Unexpected ${req.method} ${req.url.encodedPath}")
			}
		}
		harnessB.repo.syncGranularItemsOnly()

		// Device B's original category 1 ("Comedy") must remain intact, and "Action Renamed" gets a new local ID
		assertEquals("Comedy", dbB.categories[1]!!.title)
		val importedCatA = dbB.categories.values.firstOrNull { it.syncId == "cat-uuid-A" }
		assertNotNull(importedCatA)
		assertEquals("Action Renamed", importedCatA!!.title)
		assertTrue(importedCatA.categoryId != 1)
		// And favourite 88L is filed under importedCatA.categoryId, NOT category 1!
		assertNull(dbB.favourites[88L to 1L])
		assertNotNull(dbB.favourites[88L to importedCatA.categoryId.toLong()])
	}

	private fun encryptedRemoteItem(
		id: String,
		payload: GranularSyncItemPayload,
		updatedAt: Long,
		deletedAt: Long? = null,
	): VaultItemDto {
		val plaintext = json.encodeToString(GranularSyncItemPayload.serializer(), payload).toByteArray(Charsets.UTF_8)
		val envelope = crypto.encryptEnvelope(vaultKey, plaintext, crypto.aadForItem(userId, id))
		return VaultItemDto(id, userId, envelope, 1L, deletedAt, updatedAt, updatedAt)
	}

	private data class Harness(
		val repo: ZeroKnowledgeSyncRepository,
		val keyStore: VaultKeyStore,
		val appSettingsMap: MutableMap<String, Any?>,
	)

	private suspend fun createHarness(
		db: FakeDb,
		httpHandler: (okhttp3.Request) -> Response,
	): Harness {
		val keyStorePrefs = InMemoryPrefs()
		val resources = Mockito.mock(Resources::class.java)
		Mockito.`when`(resources.getStringArray(R.array.sync_url_list))
			.thenReturn(arrayOf("https://sync.example.com"))
		val context = Mockito.mock(Context::class.java)
		Mockito.`when`(context.getSharedPreferences(Mockito.anyString(), Mockito.anyInt())).thenReturn(keyStorePrefs)
		Mockito.`when`(context.resources).thenReturn(resources)

		val cipher = object : AndroidKeystoreCipher() {
			override fun encrypt(plaintext: ByteArray): String =
				Base64.getEncoder().encodeToString(plaintext)

			override fun decrypt(encoded: String): ByteArray =
				Base64.getDecoder().decode(encoded)

			override fun deleteKey() = Unit
		}

		val keyStore = VaultKeyStore(context, cipher)
		keyStore.saveSession("https://sync.example.com", userId, "alice@example.com", "tok", vaultKey)

		val mangaDb = db.createMockDatabase()
		val appSettingsMap = LinkedHashMap<String, Any?>()
		val appSettings = Mockito.mock(AppSettings::class.java)
		Mockito.`when`(appSettings.getAllValues()).thenAnswer { HashMap(appSettingsMap) }
		Mockito.doAnswer { inv ->
			val m = inv.getArgument<Map<String, Any?>>(0)
			val isMerge = inv.getArgument<Boolean>(1)
			if (!isMerge) appSettingsMap.clear()
			appSettingsMap.putAll(m)
			null
		}.`when`(appSettings).upsertAll(Mockito.anyMap<String, Any?>(), Mockito.anyBoolean())

		val tapGridSettings = Mockito.mock(TapGridSettings::class.java)
		Mockito.`when`(tapGridSettings.getAllValues()).thenReturn(emptyMap<String, Any?>())

		val sourcesRepo = Mockito.mock(MangaSourcesRepository::class.java)
		Mockito.`when`(sourcesRepo.getEnabledSources()).thenReturn(emptyList())
		Mockito.`when`(sourcesRepo.allMangaSources).thenReturn(emptySet())

		val savedFiltersRepo = Mockito.mock(SavedFiltersRepository::class.java)

		val backupRepo = BackupRepository(mangaDb, appSettings, tapGridSettings, sourcesRepo, savedFiltersRepo).apply {
			transactionRunner = { block -> block() }
		}
		val api = SyncServerApi(OkHttpClient.Builder().addInterceptor(Interceptor { httpHandler(it.request()) }).build())
		val repo = ZeroKnowledgeSyncRepository(api, crypto, keyStore, mangaDb, backupRepo).apply {
			transactionRunner = { block -> block() }
		}
		return Harness(repo, keyStore, appSettingsMap)
	}

	private fun jsonResp(req: okhttp3.Request, code: Int, body: String): Response = Response.Builder()
		.request(req)
		.protocol(Protocol.HTTP_1_1)
		.code(code)
		.message("HTTP $code")
		.body(body.toResponseBody("application/json".toMediaType()))
		.build()

	private fun readRequestBody(req: okhttp3.Request): String {
		val buffer = Buffer()
		req.body!!.writeTo(buffer)
		return buffer.readUtf8()
	}

	private fun sampleManga(id: Long) = MangaEntity(
		id = id,
		title = "Manga $id",
		altTitles = null,
		url = "/manga/$id",
		publicUrl = "https://example.com/manga/$id",
		rating = -1f,
		isNsfw = false,
		contentRating = null,
		coverUrl = "",
		largeCoverUrl = null,
		state = null,
		authors = null,
		source = "TEST",
	)

	private fun sampleHistory(mangaId: Long, page: Int = 1, updatedAt: Long, deletedAt: Long) = HistoryEntity(
		mangaId = mangaId,
		createdAt = 100L,
		updatedAt = updatedAt,
		chapterId = 1L,
		page = page,
		scroll = 0f,
		percent = 0.5f,
		deletedAt = deletedAt,
		chaptersCount = 10,
	)

	private fun sampleCategory(
		id: Int,
		syncId: String,
		title: String = "Category $id",
		createdAt: Long,
		updatedAt: Long,
		deletedAt: Long,
	) = FavouriteCategoryEntity(
		categoryId = id,
		createdAt = createdAt,
		sortKey = id,
		title = title,
		order = "NEWEST",
		track = true,
		isVisibleInLibrary = true,
		deletedAt = deletedAt,
		updatedAt = updatedAt,
		syncId = syncId,
	)

	private fun sampleFavourite(mangaId: Long, categoryId: Long, createdAt: Long, deletedAt: Long) = FavouriteEntity(
		mangaId = mangaId,
		categoryId = categoryId,
		sortKey = 0,
		isPinned = false,
		createdAt = createdAt,
		deletedAt = deletedAt,
	)

	private class FakeDb {
		val manga = LinkedHashMap<Long, MangaEntity>()
		val history = LinkedHashMap<Long, HistoryEntity>()
		val categories = LinkedHashMap<Int, FavouriteCategoryEntity>()
		val favourites = LinkedHashMap<Pair<Long, Long>, FavouriteEntity>()
		val bookmarks = LinkedHashMap<Long, BookmarkEntity>()
		var nextCategoryId = 1

		fun createMockDatabase(): MangaDatabase {
			val db = Mockito.mock(MangaDatabase::class.java)
			val historyDao = FakeHistoryDao(this)
			val categoriesDao = FakeCategoriesDao(this)
			val favouritesDao = FakeFavouritesDao(this)
			val bookmarksDao = FakeBookmarksDao(this)
			val mangaDao = FakeMangaDao(this)
			val tagsDao = FakeTagsDao()
			val scrobblingDao = Mockito.mock(ScrobblingDao::class.java)
			val statsDao = Mockito.mock(StatsDao::class.java)
			val sourcesDao = Mockito.mock(MangaSourcesDao::class.java)

			Mockito.`when`(scrobblingDao.dumpEnabled()).thenReturn(emptyFlow())
			Mockito.`when`(statsDao.dumpEnabled()).thenReturn(emptyFlow())
			Mockito.`when`(sourcesDao.dumpEnabled()).thenReturn(emptyFlow())

			Mockito.`when`(db.getHistoryDao()).thenReturn(historyDao)
			Mockito.`when`(db.getFavouriteCategoriesDao()).thenReturn(categoriesDao)
			Mockito.`when`(db.getFavouritesDao()).thenReturn(favouritesDao)
			Mockito.`when`(db.getBookmarksDao()).thenReturn(bookmarksDao)
			Mockito.`when`(db.getMangaDao()).thenReturn(mangaDao)
			Mockito.`when`(db.getTagsDao()).thenReturn(tagsDao)
			Mockito.`when`(db.getScrobblingDao()).thenReturn(scrobblingDao)
			Mockito.`when`(db.getStatsDao()).thenReturn(statsDao)
			Mockito.`when`(db.getSourcesDao()).thenReturn(sourcesDao)
			return db
		}
	}

	private class FakeHistoryDao(private val db: FakeDb) : HistoryDao() {
		override suspend fun findAll(offset: Int, limit: Int): List<HistoryWithManga> =
			if (offset > 0) emptyList() else db.history.values.filter { it.deletedAt == 0L }.map {
				HistoryWithManga(it, db.manga[it.mangaId]!!, emptyList())
			}

		override suspend fun findAllIncludingDeleted(): List<HistoryWithManga> =
			db.history.values.map { HistoryWithManga(it, db.manga[it.mangaId]!!, emptyList()) }

		override suspend fun find(id: Long): HistoryEntity? = db.history[id]?.takeIf { it.deletedAt == 0L }
		override suspend fun findIncludingDeleted(id: Long): HistoryEntity? = db.history[id]
		override suspend fun upsert(entity: HistoryEntity): Boolean {
			db.history[entity.mangaId] = entity.copy(deletedAt = 0L)
			return true
		}

		override suspend fun setDeletedAt(mangaId: Long, deletedAt: Long) {
			db.history[mangaId]?.let { db.history[mangaId] = it.copy(deletedAt = deletedAt) }
		}

		override suspend fun clearAll() = db.history.clear()
		override suspend fun gc(maxDeletionTime: Long) {
			db.history.entries.removeIf { it.value.deletedAt != 0L && it.value.deletedAt < maxDeletionTime }
		}

		override suspend fun searchByTitle(query: String, limit: Int) = emptyList<MangaWithTags>()
		override suspend fun filter(pattern: String, sourceNames: List<String>, limit: Int) = emptyList<MangaWithTags>()
		override suspend fun searchByAuthor(query: String, limit: Int) = emptyList<MangaWithTags>()
		override suspend fun searchByTag(query: String, limit: Int) = emptyList<MangaWithTags>()
		override fun observeAll(): Flow<List<HistoryWithManga>> = emptyFlow()
		override fun observeAll(limit: Int): Flow<List<HistoryWithManga>> = emptyFlow()
		override suspend fun findAllIds() = LongArray(0)
		override suspend fun findPopularTags(limit: Int) = emptyList<TagEntity>()
		override suspend fun findPopularSources(limit: Int) = emptyList<String>()
		override fun observe(id: Long): Flow<HistoryEntity?> = emptyFlow()
		override fun observeCount(): Flow<Int> = emptyFlow()
		override suspend fun getCount() = db.history.size
		override suspend fun findProgress(id: Long): Float? = null
		override suspend fun insert(entity: HistoryEntity) = 0L
		override suspend fun update(mangaId: Long, page: Int, chapterId: Long, scroll: Float, percent: Float, chapters: Int, updatedAt: Long) = 0
		override suspend fun setDeletedAtAfter(minDate: Long, deletedAt: Long) = Unit
		override suspend fun setDeletedAtNotFavorite(deletedAt: Long) = Unit
		override fun observeAllImpl(query: androidx.sqlite.db.SupportSQLiteQuery): Flow<List<HistoryWithManga>> = emptyFlow()
	}

	private class FakeCategoriesDao(private val db: FakeDb) : FavouriteCategoriesDao() {
		override suspend fun findAll(): List<FavouriteCategoryEntity> =
			db.categories.values.filter { it.deletedAt == 0L }.sortedBy { it.sortKey }

		override suspend fun findAllIncludingDeleted(): List<FavouriteCategoryEntity> =
			db.categories.values.sortedBy { it.sortKey }

		override suspend fun findIncludingDeleted(id: Int): FavouriteCategoryEntity? = db.categories[id]
		override suspend fun findBySyncIdIncludingDeleted(syncId: String): FavouriteCategoryEntity? =
			db.categories.values.firstOrNull { it.syncId == syncId }

		override suspend fun insert(category: FavouriteCategoryEntity): Long {
			val id = if (category.categoryId == 0) {
				while (db.categories.containsKey(db.nextCategoryId)) db.nextCategoryId++
				db.nextCategoryId++
			} else {
				category.categoryId
			}
			db.categories[id] = category.copy(categoryId = id)
			return id.toLong()
		}

		override suspend fun upsert(entity: FavouriteCategoryEntity) {
			val id = if (entity.categoryId == 0) insert(entity).toInt() else entity.categoryId
			db.categories[id] = entity.copy(categoryId = id)
		}

		override suspend fun setDeletedAt(id: Long, deletedAt: Long, updatedAt: Long) {
			db.categories[id.toInt()]?.let {
				db.categories[id.toInt()] = it.copy(deletedAt = deletedAt, updatedAt = updatedAt)
			}
		}

		override suspend fun clear() = db.categories.clear()
		override suspend fun gc(maxDeletionTime: Long) {
			db.categories.entries.removeIf { it.value.deletedAt != 0L && it.value.deletedAt < maxDeletionTime }
		}

		override suspend fun find(id: Int): FavouriteCategoryEntity = db.categories[id]!!
		override fun observeAll(): Flow<List<FavouriteCategoryEntity>> = emptyFlow()
		override fun observeAllVisible(): Flow<List<FavouriteCategoryEntity>> = emptyFlow()
		override fun observe(id: Long): Flow<FavouriteCategoryEntity?> = emptyFlow()
		override suspend fun updateImpl(id: Long, title: String, order: String, tracker: Boolean, onShelf: Boolean, updatedAt: Long) = Unit
		override suspend fun updateOrderImpl(id: Long, order: String, updatedAt: Long) = Unit
		override suspend fun updateTrackingImpl(id: Long, isEnabled: Boolean, updatedAt: Long) = Unit
		override suspend fun updateVisibilityImpl(id: Long, isEnabled: Boolean, updatedAt: Long) = Unit
		override suspend fun updateSortKeyImpl(id: Long, sortKey: Int, updatedAt: Long) = Unit
		override suspend fun getMaxSortKey(): Int? = db.categories.values.maxOfOrNull { it.sortKey }
		override suspend fun getMostUpdatedCategories(limit: Int): List<FavouriteCategoryEntity> = emptyList()
	}

	private class FakeFavouritesDao(private val db: FakeDb) : FavouritesDao() {
		private fun toModel(e: FavouriteEntity): FavouriteManga {
			val cat = db.categories[e.categoryId.toInt()]
			return FavouriteManga(e, db.manga[e.mangaId]!!, listOfNotNull(cat), emptyList())
		}

		override suspend fun findAllRaw(offset: Int, limit: Int): List<FavouriteManga> =
			if (offset > 0) emptyList() else db.favourites.values.filter { it.deletedAt == 0L }.map(::toModel)

		override suspend fun findAllIncludingDeleted(): List<FavouriteManga> =
			db.favourites.values.map(::toModel)

		override suspend fun findIncludingDeleted(mangaId: Long, categoryId: Long): FavouriteEntity? =
			db.favourites[mangaId to categoryId]

		override suspend fun upsert(entity: FavouriteEntity) {
			db.favourites[entity.mangaId to entity.categoryId] = entity.copy(deletedAt = 0L)
		}

		override suspend fun setDeletedAt(categoryId: Long, mangaId: Long, deletedAt: Long) {
			db.favourites[mangaId to categoryId]?.let {
				db.favourites[mangaId to categoryId] = it.copy(deletedAt = deletedAt)
			}
		}

		override suspend fun clear() = db.favourites.clear()
		override suspend fun gc(maxDeletionTime: Long) {
			db.favourites.entries.removeIf { it.value.deletedAt != 0L && it.value.deletedAt < maxDeletionTime }
		}

		override suspend fun findAll(): List<FavouriteManga> = emptyList()
		override suspend fun findLast(limit: Int): List<FavouriteManga> = emptyList()
		override suspend fun searchByTitle(query: String, limit: Int) = emptyList<MangaWithTags>()
		override suspend fun filter(pattern: String, sourceNames: List<String>, limit: Int) = emptyList<MangaWithTags>()
		override suspend fun searchByAuthor(query: String, limit: Int) = emptyList<MangaWithTags>()
		override suspend fun searchByTag(query: String, limit: Int) = emptyList<MangaWithTags>()
		override suspend fun findIdsWithTrack() = LongArray(0)
		override suspend fun findAll(categoryId: Long) = emptyList<FavouriteManga>()
		override fun observeMangaCount(): Flow<Int> = emptyFlow()
		override suspend fun findAllRaw(mangaId: Long) = emptyList<FavouriteEntity>()
		override fun observeIds(id: Long): Flow<List<Long>> = emptyFlow()
		override fun observeCategories(mangaId: Long): Flow<List<FavouriteCategoryEntity>> = emptyFlow()
		override suspend fun findCategoriesIds(mangaId: Long) = emptyList<Long>()
		override suspend fun findCategoriesCount(mangaId: Long) = 0
		override suspend fun findPopularSources(limit: Int) = emptyList<String>()
		override suspend fun findPopularSources(categoryId: Long, limit: Int) = emptyList<String>()
		override suspend fun findPopularTagTitles(limit: Int) = emptyList<String>()
		override suspend fun findPopularTagTitles(categoryId: Long, limit: Int) = emptyList<String>()
		override suspend fun insert(favourite: FavouriteEntity) = upsert(favourite)
		override fun observeAllImpl(query: androidx.sqlite.db.SupportSQLiteQuery): Flow<List<FavouriteManga>> = emptyFlow()
		override suspend fun findCoversImpl(query: androidx.sqlite.db.SupportSQLiteQuery) = emptyList<io.github.landwarderer.futon.favourites.domain.model.Cover>()
		override suspend fun setDeletedAt(mangaId: Long, deletedAt: Long) = Unit
		override suspend fun setDeletedAtAll(categoryId: Long, deletedAt: Long) = Unit
		override suspend fun setPinned(mangaId: Long, categoryId: Long, isPinned: Boolean) = Unit
		override suspend fun setPinned(mangaId: Long, isPinned: Boolean) = Unit
		override suspend fun findPinnedIds(categoryId: Long) = emptyList<Long>()
		override suspend fun findAllPinnedIds() = emptyList<Long>()
	}

	private class FakeBookmarksDao(private val db: FakeDb) : BookmarksDao() {
		override suspend fun findAll(offset: Int, limit: Int): Map<MangaWithTags, List<BookmarkEntity>> {
			if (offset > 0) return emptyMap()
			return db.bookmarks.values.groupBy { db.manga[it.mangaId]!! }
				.mapKeys { (manga, _) -> MangaWithTags(manga, emptyList()) }
		}

		override suspend fun upsert(bookmarks: Collection<BookmarkEntity>) {
			for (b in bookmarks) db.bookmarks[b.pageId] = b
		}

		override suspend fun delete(pageId: Long): Int = if (db.bookmarks.remove(pageId) != null) 1 else 0
		override suspend fun clear() = db.bookmarks.clear()

		override suspend fun find(pageId: Long): BookmarkEntity? = db.bookmarks[pageId]
		override fun observe(mangaId: Long, chapterId: Long, page: Int): Flow<BookmarkEntity?> = emptyFlow()
		override fun observe(mangaId: Long): Flow<List<BookmarkEntity>> = emptyFlow()
		override fun observe(): Flow<Map<MangaWithTags, List<BookmarkEntity>>> = emptyFlow()
		override suspend fun insert(entity: BookmarkEntity) { db.bookmarks[entity.pageId] = entity }
		override suspend fun delete(entity: BookmarkEntity) { db.bookmarks.remove(entity.pageId) }
		override suspend fun delete(mangaId: Long, chapterId: Long, page: Int): Int = 0
	}

	private class FakeMangaDao(private val db: FakeDb) : MangaDao() {
		override suspend fun upsert(manga: MangaEntity, tags: Iterable<TagEntity>?) {
			db.manga[manga.id] = manga
		}

		override suspend fun upsert(manga: MangaEntity) {
			db.manga[manga.id] = manga
		}

		override suspend fun find(id: Long): MangaWithTags? = db.manga[id]?.let { MangaWithTags(it, emptyList()) }
		override suspend fun contains(id: Long): Boolean = db.manga.containsKey(id)
		override suspend fun findByPublicUrl(publicUrl: String): MangaWithTags? = null
		override suspend fun findAllBySource(source: String): List<MangaWithTags> = emptyList()
		override suspend fun findLibraryBySource(source: String): List<MangaWithTags> = emptyList()
		override suspend fun findAuthors(query: String, limit: Int): List<String> = emptyList()
		override suspend fun findAuthorsBySource(source: String, limit: Int): List<String> = emptyList()
		override suspend fun searchByTitle(query: String, limit: Int): List<MangaWithTags> = emptyList()
		override suspend fun searchByTitle(query: String, source: String, limit: Int): List<MangaWithTags> = emptyList()
		override suspend fun update(manga: MangaEntity): Int = 0
		override suspend fun clearTagRelation(mangaId: Long) = Unit
		override suspend fun insertTagRelation(tag: io.github.landwarderer.futon.core.db.entity.MangaTagsEntity): Long = 0L
		override suspend fun delete(subjects: Collection<MangaEntity>) = Unit
		override suspend fun cleanup(idsToKeep: Set<Long>) = Unit
	}

	private class FakeTagsDao : TagsDao() {
		override suspend fun upsert(tags: Iterable<TagEntity>) = Unit
		override suspend fun findTags(source: String): List<TagEntity> = emptyList()
		override suspend fun findPopularTags(limit: Int): List<TagEntity> = emptyList()
		override suspend fun findPopularTags(source: String, limit: Int): List<TagEntity> = emptyList()
		override suspend fun findRareTags(source: String, limit: Int): List<TagEntity> = emptyList()
		override suspend fun findTags(source: String, query: String, limit: Int): List<TagEntity> = emptyList()
		override suspend fun findTags(query: String, limit: Int): List<TagEntity> = emptyList()
		override suspend fun searchAllTags(query: String, limit: Int): List<TagEntity> = emptyList()
		override suspend fun findRelatedTags(tagId: Long): List<TagEntity> = emptyList()
		override suspend fun findRelatedTags(ids: Set<Long>): List<TagEntity> = emptyList()
		override suspend fun countMangaPerTag(): List<io.github.landwarderer.futon.core.db.dao.TagFrequency> = emptyList()
		override suspend fun countTaggedManga(): Int = 0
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
