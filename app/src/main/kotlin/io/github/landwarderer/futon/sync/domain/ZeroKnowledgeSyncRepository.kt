package io.github.landwarderer.futon.sync.domain

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import androidx.room.withTransaction
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.koitharu.kotatsu.parsers.util.runCatchingCancellable
import io.github.landwarderer.futon.backups.data.BackupRepository
import io.github.landwarderer.futon.core.db.MangaDatabase
import io.github.landwarderer.futon.core.exceptions.SyncApiException
import io.github.landwarderer.futon.core.util.ext.printStackTraceDebug
import io.github.landwarderer.futon.sync.crypto.SyncConflictInfo
import io.github.landwarderer.futon.sync.crypto.VaultKeyStore
import io.github.landwarderer.futon.sync.crypto.ZeroKnowledgeCrypto
import io.github.landwarderer.futon.sync.crypto.ZstdCodec
import io.github.landwarderer.futon.sync.data.SyncServerApi
import io.github.landwarderer.futon.sync.data.model.GranularSyncItemPayload
import io.github.landwarderer.futon.sync.data.model.PostItemsRequest
import io.github.landwarderer.futon.sync.data.model.VaultDownloadResult
import io.github.landwarderer.futon.sync.data.model.VaultItemDto
import io.github.landwarderer.futon.sync.data.model.VaultItemUpsertDto
import java.net.HttpURLConnection
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

sealed interface VaultSyncOutcome {
	data class Success(val version: Long, val updatedAt: Long, val sizeBytes: Long) : VaultSyncOutcome
	data object UpToDate : VaultSyncOutcome
	data class Conflict(val expectedVersion: Long, val message: String) : VaultSyncOutcome
	data object NoRemoteSnapshot : VaultSyncOutcome
}

enum class ConflictResolution {
	KEEP_LOCAL,
	USE_SERVER,
	MERGE,
}

/**
 * Coordinates both zero-knowledge sync flows:
 * 1. Consolidated Vault Snapshot (`/api/vault/sync`): 11 JSON tables -> Zstd(3) -> AES-256-GCM.
 * 2. Granular Items Delta Sync (`/api/items`): per-record AES-256-GCM + tombstones + monotonic `since`.
 */
@Singleton
class ZeroKnowledgeSyncRepository @Inject constructor(
	@ApplicationContext context: Context,
	private val api: SyncServerApi,
	private val crypto: ZeroKnowledgeCrypto,
	private val vaultKeyStore: VaultKeyStore,
	private val database: MangaDatabase,
	private val backupRepository: BackupRepository,
) {

	private val syncMutex = Mutex()
	private val remoteApplyDepth = AtomicInteger(0)
	private val trackingPrefs: SharedPreferences =
		context.getSharedPreferences(TRACKING_PREFS, Context.MODE_PRIVATE)
	private val json = Json {
		ignoreUnknownKeys = true
		encodeDefaults = true
	}

	val isApplyingRemoteChanges: Boolean
		get() = remoteApplyDepth.get() > 0

	suspend fun syncAll(includeVaultSnapshot: Boolean): VaultSyncOutcome = syncMutex.withLock {
		withContext(Dispatchers.IO) {
			val token = vaultKeyStore.getToken()
			val userId = vaultKeyStore.getUserId()
			val vaultKey = vaultKeyStore.getVaultKey()
			if (token == null || userId == null || vaultKey == null) {
				throw IllegalStateException("Sync account is not signed in or vault is locked")
			}
			try {
				val syncUrl = vaultKeyStore.syncUrl
				val isInitialSync = vaultKeyStore.itemsSinceTimestamp == 0L
				if (isInitialSync || includeVaultSnapshot) {
					val meta = api.getVaultSyncMeta(syncUrl, token)
					if (isInitialSync && meta.exists && vaultKeyStore.snapshotVersion == 0L) {
						downloadAndRestoreSnapshotInternal(
							syncUrl = syncUrl,
							token = token,
							userId = userId,
							vaultKey = vaultKey,
							isMerge = true,
							forceDownload = true,
						)
					}
				}
				syncGranularItemsInternal(syncUrl, token, userId, vaultKey)
				val outcome = if (includeVaultSnapshot) {
					uploadVaultSnapshotInternal(syncUrl, token, userId, vaultKey, forceOverwrite = false)
				} else {
					VaultSyncOutcome.UpToDate
				}
				vaultKeyStore.setLastError(null)
				outcome
			} catch (e: SyncApiException) {
				if (e.code == HttpURLConnection.HTTP_UNAUTHORIZED) {
					vaultKeyStore.setLastError("Session expired. Sign in again to continue syncing.")
				} else {
					vaultKeyStore.setLastError(e.message)
				}
				throw e
			} finally {
				vaultKey.fill(0)
			}
		}
	}

	suspend fun syncGranularItemsOnly() = syncMutex.withLock {
		withContext(Dispatchers.IO) {
			val token = checkNotNull(vaultKeyStore.getToken()) { "Not signed in" }
			val userId = checkNotNull(vaultKeyStore.getUserId()) { "Missing user id" }
			val vaultKey = checkNotNull(vaultKeyStore.getVaultKey()) { "Vault is locked" }
			try {
				syncGranularItemsInternal(vaultKeyStore.syncUrl, token, userId, vaultKey)
				vaultKeyStore.setLastError(null)
			} catch (e: SyncApiException) {
				vaultKeyStore.setLastError(e.message)
				throw e
			} finally {
				vaultKey.fill(0)
			}
		}
	}

	suspend fun uploadVaultSnapshot(forceOverwrite: Boolean = false): VaultSyncOutcome = syncMutex.withLock {
		withContext(Dispatchers.IO) {
			val token = checkNotNull(vaultKeyStore.getToken()) { "Not signed in" }
			val userId = checkNotNull(vaultKeyStore.getUserId()) { "Missing user id" }
			val vaultKey = checkNotNull(vaultKeyStore.getVaultKey()) { "Vault is locked" }
			try {
				val result = uploadVaultSnapshotInternal(
					syncUrl = vaultKeyStore.syncUrl,
					token = token,
					userId = userId,
					vaultKey = vaultKey,
					forceOverwrite = forceOverwrite,
				)
				if (result !is VaultSyncOutcome.Conflict) {
					vaultKeyStore.setLastError(null)
				}
				result
			} finally {
				vaultKey.fill(0)
			}
		}
	}

	suspend fun downloadAndRestoreVaultSnapshot(
		isMerge: Boolean = true,
		forceDownload: Boolean = false,
	): VaultSyncOutcome = syncMutex.withLock {
		withContext(Dispatchers.IO) {
			val token = checkNotNull(vaultKeyStore.getToken()) { "Not signed in" }
			val userId = checkNotNull(vaultKeyStore.getUserId()) { "Missing user id" }
			val vaultKey = checkNotNull(vaultKeyStore.getVaultKey()) { "Vault is locked" }
			try {
				val result = downloadAndRestoreSnapshotInternal(
					syncUrl = vaultKeyStore.syncUrl,
					token = token,
					userId = userId,
					vaultKey = vaultKey,
					isMerge = isMerge,
					forceDownload = forceDownload,
				)
				vaultKeyStore.setLastError(null)
				result
			} finally {
				vaultKey.fill(0)
			}
		}
	}

	suspend fun resolveConflict(resolution: ConflictResolution): VaultSyncOutcome = syncMutex.withLock {
		withContext(Dispatchers.IO) {
			val token = checkNotNull(vaultKeyStore.getToken()) { "Not signed in" }
			val userId = checkNotNull(vaultKeyStore.getUserId()) { "Missing user id" }
			val vaultKey = checkNotNull(vaultKeyStore.getVaultKey()) { "Vault is locked" }
			val syncUrl = vaultKeyStore.syncUrl
			try {
				val outcome = when (resolution) {
					ConflictResolution.KEEP_LOCAL -> uploadVaultSnapshotInternal(
						syncUrl = syncUrl,
						token = token,
						userId = userId,
						vaultKey = vaultKey,
						forceOverwrite = true,
					)

					ConflictResolution.USE_SERVER -> downloadAndRestoreSnapshotInternal(
						syncUrl = syncUrl,
						token = token,
						userId = userId,
						vaultKey = vaultKey,
						isMerge = false,
						forceDownload = true,
					)

					ConflictResolution.MERGE -> {
						downloadAndRestoreSnapshotInternal(
							syncUrl = syncUrl,
							token = token,
							userId = userId,
							vaultKey = vaultKey,
							isMerge = true,
							forceDownload = true,
						)
						syncGranularItemsInternal(syncUrl, token, userId, vaultKey)
						uploadVaultSnapshotInternal(
							syncUrl = syncUrl,
							token = token,
							userId = userId,
							vaultKey = vaultKey,
							forceOverwrite = true,
						)
					}
				}
				vaultKeyStore.setLastError(null)
				outcome
			} finally {
				vaultKey.fill(0)
			}
		}
	}

	/**
	 * Decrypts an exported or downloaded `.futon-vault` snapshot using an explicit Vault Key
	 * (e.g., recovered via a Recovery Key Kit) and restores all 11 sections into the local DB.
	 */
	suspend fun decryptAndRestoreSnapshotBytes(
		encryptedBlob: ByteArray,
		vaultKey: ByteArray,
		userId: String,
		isMerge: Boolean = true,
	) = withContext(Dispatchers.IO) {
		val compressed = crypto.decryptSnapshotBlob(vaultKey, encryptedBlob, userId)
		val jsonBytes = ZstdCodec.decompress(compressed)
		withRemoteApply {
			backupRepository.restoreVaultSnapshotBytes(jsonBytes, isMerge)
		}
	}

	private suspend fun uploadVaultSnapshotInternal(
		syncUrl: String,
		token: String,
		userId: String,
		vaultKey: ByteArray,
		forceOverwrite: Boolean,
	): VaultSyncOutcome {
		val jsonBytes = backupRepository.exportVaultSnapshotBytes()
		val compressed = ZstdCodec.compress(jsonBytes, ZSTD_LEVEL)
		val encryptedBlob = crypto.encryptSnapshotBlob(vaultKey, compressed, userId)
		val expectedVersion = if (!forceOverwrite && vaultKeyStore.snapshotVersion > 0L) {
			vaultKeyStore.snapshotVersion
		} else {
			null
		}
		return try {
			val response = api.uploadVaultSnapshot(
				baseUrl = syncUrl,
				token = token,
				encryptedBlob = encryptedBlob,
				ifMatchVersion = expectedVersion,
			)
			vaultKeyStore.snapshotVersion = response.version
			vaultKeyStore.lastSyncTimestamp = System.currentTimeMillis()
			vaultKeyStore.setConflict(null)
			VaultSyncOutcome.Success(
				version = response.version,
				updatedAt = response.updatedAt,
				sizeBytes = response.sizeBytes,
			)
		} catch (e: SyncApiException) {
			if (e.code == HttpURLConnection.HTTP_PRECON_FAILED) {
				val info = SyncConflictInfo(
					expectedVersion = expectedVersion ?: 0L,
					detectedAt = System.currentTimeMillis(),
					message = e.message ?: "Remote vault snapshot is newer than local version",
				)
				vaultKeyStore.setConflict(info)
				VaultSyncOutcome.Conflict(info.expectedVersion, info.message)
			} else {
				throw e
			}
		}
	}

	private suspend fun downloadAndRestoreSnapshotInternal(
		syncUrl: String,
		token: String,
		userId: String,
		vaultKey: ByteArray,
		isMerge: Boolean,
		forceDownload: Boolean,
	): VaultSyncOutcome {
		val ifNoneMatch = if (!forceDownload && vaultKeyStore.snapshotVersion > 0L) {
			vaultKeyStore.snapshotVersion
		} else {
			null
		}
		return when (val download = api.downloadVaultSnapshot(syncUrl, token, ifNoneMatch)) {
			VaultDownloadResult.NotModified -> VaultSyncOutcome.UpToDate
			VaultDownloadResult.NotFound -> VaultSyncOutcome.NoRemoteSnapshot
			is VaultDownloadResult.Snapshot -> {
				val compressed = crypto.decryptSnapshotBlob(vaultKey, download.encryptedBlob, userId)
				val jsonBytes = ZstdCodec.decompress(compressed)
				withRemoteApply {
					backupRepository.restoreVaultSnapshotBytes(jsonBytes, isMerge)
				}
				vaultKeyStore.snapshotVersion = download.version
				vaultKeyStore.lastSyncTimestamp = System.currentTimeMillis()
				vaultKeyStore.setConflict(null)
				VaultSyncOutcome.Success(
					version = download.version,
					updatedAt = vaultKeyStore.lastSyncTimestamp,
					sizeBytes = download.encryptedBlob.size.toLong(),
				)
			}
		}
	}

	private suspend fun syncGranularItemsInternal(
		syncUrl: String,
		token: String,
		userId: String,
		vaultKey: ByteArray,
	) {
		val since = vaultKeyStore.itemsSinceTimestamp.takeIf { it > 0L }
		val pullResponse = api.getItems(syncUrl, token, since)
		if (pullResponse.items.isNotEmpty()) {
			applyRemoteItems(pullResponse.items, userId, vaultKey)
		}

		val lastLocalPush = vaultKeyStore.lastLocalPushTimestamp
		val pushStartTime = System.currentTimeMillis()
		val outgoing = collectOutgoingItems(userId, vaultKey, lastLocalPush)

		var latestTimestamp = pullResponse.serverTimestamp
		if (outgoing.isNotEmpty()) {
			val batches = chunkItemsForUpload(outgoing)
			for (batch in batches) {
				val pushResponse = api.postItems(syncUrl, token, PostItemsRequest(batch))
				if (pushResponse.serverTimestamp > latestTimestamp) {
					latestTimestamp = pushResponse.serverTimestamp
				}
			}
		}

		vaultKeyStore.itemsSinceTimestamp = latestTimestamp
		vaultKeyStore.lastLocalPushTimestamp = pushStartTime
		vaultKeyStore.lastSyncTimestamp = System.currentTimeMillis()
		runGcAfterPush()
	}

	private suspend fun applyRemoteItems(
		remoteItems: List<VaultItemDto>,
		userId: String,
		vaultKey: ByteArray,
	) {
		val decryptedPayloads = ArrayList<Pair<VaultItemDto, GranularSyncItemPayload>>(remoteItems.size)
		for (dto in remoteItems) {
			val payload = runCatchingCancellable {
				val plaintext = crypto.decryptEnvelope(
					key = vaultKey,
					envelope = dto.encryptedPayload,
					aad = crypto.aadForItem(userId, dto.id),
				)
				json.decodeFromString(GranularSyncItemPayload.serializer(), plaintext.toString(Charsets.UTF_8))
			}.onFailure {
				it.printStackTraceDebug()
			}.getOrNull() ?: continue
			decryptedPayloads += dto to payload
		}
		if (decryptedPayloads.isEmpty()) return

		val knownBookmarks = getKnownBookmarkIds().toMutableSet()
		withRemoteApply {
			database.withTransaction {
				for ((dto, payload) in decryptedPayloads) {
					val remoteDeletedAt = dto.deletedAt
					when (payload) {
						is GranularSyncItemPayload.CategoryItem -> {
							val cat = payload.category
							val existing = database.getFavouriteCategoriesDao().findIncludingDeleted(cat.categoryId)
							val deletedAt = remoteDeletedAt ?: payload.deletedAt
							if (deletedAt > 0L) {
								if (existing != null) {
									database.getFavouriteCategoriesDao().markDeleted(cat.categoryId.toLong(), deletedAt)
								}
							} else if (existing == null || existing.createdAt <= cat.createdAt || existing.deletedAt > 0L) {
								database.getFavouriteCategoriesDao().upsert(cat.toEntity())
							}
						}

						is GranularSyncItemPayload.HistoryItem -> {
							val h = payload.history
							val deletedAt = remoteDeletedAt ?: payload.deletedAt
							val existing = database.getHistoryDao().find(h.mangaId)
							if (deletedAt > 0L) {
								if (existing == null || existing.updatedAt <= deletedAt) {
									database.getHistoryDao().markDeleted(h.mangaId, deletedAt)
								}
							} else if (existing == null || existing.updatedAt <= h.updatedAt) {
								upsertMangaBackup(h.manga)
								database.getHistoryDao().upsert(h.toEntity())
							}
						}

						is GranularSyncItemPayload.FavouriteItem -> {
							val f = payload.favourite
							val deletedAt = remoteDeletedAt ?: payload.deletedAt
							if (deletedAt > 0L) {
								database.getFavouritesDao().markDeleted(f.mangaId, f.categoryId, deletedAt)
							} else {
								upsertMangaBackup(f.manga)
								database.getFavouritesDao().upsert(f.toEntity())
							}
						}

						is GranularSyncItemPayload.BookmarkItem -> {
							val b = payload.bookmark
							val deletedAt = remoteDeletedAt ?: payload.deletedAt
							val bookmarkId = GranularSyncItemPayload.bookmarkId(b.mangaId, b.pageId)
							if (deletedAt > 0L) {
								database.getBookmarksDao().delete(b.pageId)
								knownBookmarks.remove(bookmarkId)
							} else {
								val mangaTags = payload.tags.map { it.toEntity() }
								database.getTagsDao().upsert(mangaTags)
								database.getMangaDao().upsert(payload.manga.toEntity(), mangaTags)
								database.getBookmarksDao().upsert(listOf(b.toEntity()))
								knownBookmarks.add(bookmarkId)
							}
						}
					}
				}
			}
		}
		saveKnownBookmarkIds(knownBookmarks)
	}

	private suspend fun collectOutgoingItems(
		userId: String,
		vaultKey: ByteArray,
		lastLocalPush: Long,
	): List<VaultItemUpsertDto> {
		val outgoing = ArrayList<VaultItemUpsertDto>()
		val pushAll = lastLocalPush <= 0L

		val categories = database.getFavouriteCategoriesDao().findAllIncludingDeleted()
		for (cat in categories) {
			if (pushAll || cat.createdAt >= lastLocalPush || cat.deletedAt >= lastLocalPush) {
				val id = GranularSyncItemPayload.categoryId(cat.categoryId)
				val payload = GranularSyncItemPayload.CategoryItem(cat)
				outgoing += encryptItemUpsert(
					userId = userId,
					vaultKey = vaultKey,
					itemId = id,
					payload = payload,
					deletedAt = cat.deletedAt.takeIf { it > 0L },
				)
			}
		}

		val historyList = database.getHistoryDao().findAllIncludingDeleted()
		for (entry in historyList) {
			val h = entry.history
			if (pushAll || h.updatedAt >= lastLocalPush || h.deletedAt >= lastLocalPush) {
				val id = GranularSyncItemPayload.historyId(h.mangaId)
				val payload = GranularSyncItemPayload.HistoryItem(entry)
				outgoing += encryptItemUpsert(
					userId = userId,
					vaultKey = vaultKey,
					itemId = id,
					payload = payload,
					deletedAt = h.deletedAt.takeIf { it > 0L },
				)
			}
		}

		val favourites = database.getFavouritesDao().findAllIncludingDeleted()
		for (fav in favourites) {
			val f = fav.favourite
			if (pushAll || f.createdAt >= lastLocalPush || f.deletedAt >= lastLocalPush) {
				val id = GranularSyncItemPayload.favouriteId(f.mangaId, f.categoryId)
				val payload = GranularSyncItemPayload.FavouriteItem(fav)
				outgoing += encryptItemUpsert(
					userId = userId,
					vaultKey = vaultKey,
					itemId = id,
					payload = payload,
					deletedAt = f.deletedAt.takeIf { it > 0L },
				)
			}
		}

		val previousBookmarkIds = getKnownBookmarkIds()
		val currentBookmarkIds = HashSet<String>()
		val allBookmarks = collectAllBookmarks()
		for ((mangaWithTags, entities) in allBookmarks) {
			for (entity in entities) {
				val id = GranularSyncItemPayload.bookmarkId(entity.mangaId, entity.pageId)
				currentBookmarkIds += id
				if (pushAll || entity.createdAt >= lastLocalPush || id !in previousBookmarkIds) {
					val payload = GranularSyncItemPayload.BookmarkItem(mangaWithTags, entity)
					outgoing += encryptItemUpsert(
						userId = userId,
						vaultKey = vaultKey,
						itemId = id,
						payload = payload,
						deletedAt = null,
					)
				}
			}
		}
		val now = System.currentTimeMillis()
		for (removedId in previousBookmarkIds - currentBookmarkIds) {
			val tombstone = encryptEnvelopeString(
				userId = userId,
				vaultKey = vaultKey,
				itemId = removedId,
				plaintext = "{}".toByteArray(Charsets.UTF_8),
			)
			outgoing += VaultItemUpsertDto(
				id = removedId,
				encryptedPayload = tombstone,
				deletedAt = now,
			)
		}
		saveKnownBookmarkIds(currentBookmarkIds)
		return outgoing
	}

	private suspend fun collectAllBookmarks(): List<Pair<io.github.landwarderer.futon.core.db.entity.MangaWithTags, List<io.github.landwarderer.futon.bookmarks.data.BookmarkEntity>>> {
		val result = ArrayList<Pair<io.github.landwarderer.futon.core.db.entity.MangaWithTags, List<io.github.landwarderer.futon.bookmarks.data.BookmarkEntity>>>()
		database.getBookmarksDao().dump().collect { result += it }
		return result
	}

	private fun encryptItemUpsert(
		userId: String,
		vaultKey: ByteArray,
		itemId: String,
		payload: GranularSyncItemPayload,
		deletedAt: Long?,
	): VaultItemUpsertDto {
		val plaintext = json.encodeToString(GranularSyncItemPayload.serializer(), payload).toByteArray(Charsets.UTF_8)
		val encrypted = encryptEnvelopeString(userId, vaultKey, itemId, plaintext)
		return VaultItemUpsertDto(
			id = itemId,
			encryptedPayload = encrypted,
			deletedAt = deletedAt,
		)
	}

	private fun encryptEnvelopeString(
		userId: String,
		vaultKey: ByteArray,
		itemId: String,
		plaintext: ByteArray,
	): String {
		return crypto.encryptEnvelope(
			key = vaultKey,
			plaintext = plaintext,
			aad = crypto.aadForItem(userId, itemId),
		)
	}

	private fun chunkItemsForUpload(items: List<VaultItemUpsertDto>): List<List<VaultItemUpsertDto>> {
		val batches = ArrayList<List<VaultItemUpsertDto>>()
		var currentBatch = ArrayList<VaultItemUpsertDto>()
		var currentBytes = 64
		for (item in items) {
			val estBytes = item.id.length + item.encryptedPayload.length + 80
			if (currentBatch.isNotEmpty() && currentBytes + estBytes > MAX_ITEMS_BATCH_BYTES) {
				batches += currentBatch
				currentBatch = ArrayList()
				currentBytes = 64
			}
			currentBatch += item
			currentBytes += estBytes
		}
		if (currentBatch.isNotEmpty()) {
			batches += currentBatch
		}
		return batches
	}

	private suspend fun upsertMangaBackup(manga: io.github.landwarderer.futon.backups.data.model.MangaBackup) {
		val tags = manga.tags.map { it.toEntity() }
		database.getTagsDao().upsert(tags)
		database.getMangaDao().upsert(manga.toEntity(), tags)
	}

	private suspend fun runGcAfterPush() {
		val maxDeletionTime = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(7)
		database.withTransaction {
			database.getHistoryDao().gc(maxDeletionTime)
			database.getFavouritesDao().gc(maxDeletionTime)
			database.getFavouriteCategoriesDao().gc(maxDeletionTime)
		}
	}

	private suspend inline fun <T> withRemoteApply(block: () -> T): T {
		remoteApplyDepth.incrementAndGet()
		return try {
			block()
		} finally {
			remoteApplyDepth.decrementAndGet()
		}
	}

	private fun getKnownBookmarkIds(): Set<String> =
		trackingPrefs.getStringSet(KEY_KNOWN_BOOKMARKS, emptySet()).orEmpty()

	private fun saveKnownBookmarkIds(ids: Set<String>) {
		trackingPrefs.edit { putStringSet(KEY_KNOWN_BOOKMARKS, ids) }
	}

	private companion object {
		const val ZSTD_LEVEL = 3
		const val MAX_ITEMS_BATCH_BYTES = 1_500_000 // safely under 2 MB server limit
		const val TRACKING_PREFS = "futon_sync_item_tracking"
		const val KEY_KNOWN_BOOKMARKS = "known_bookmark_ids"
	}
}
