package io.github.landwarderer.futon.sync.domain

import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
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
import java.util.concurrent.CancellationException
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
	private val api: SyncServerApi,
	private val crypto: ZeroKnowledgeCrypto,
	private val vaultKeyStore: VaultKeyStore,
	private val database: MangaDatabase,
	private val backupRepository: BackupRepository,
) {

	private val syncMutex = Mutex()
	private val remoteApplyDepth = AtomicInteger(0)
	internal var transactionRunner: (suspend (suspend () -> Unit) -> Unit)? = null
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
					val localVersion = vaultKeyStore.snapshotVersion
					if (meta.exists && (localVersion == 0L || (meta.version ?: 0L) > localVersion)) {
						downloadAndRestoreSnapshotInternal(
							syncUrl = syncUrl,
							token = token,
							userId = userId,
							vaultKey = vaultKey,
							isMerge = true,
							forceDownload = localVersion == 0L,
						)
					}
				}
				val hasDecryptWarning = syncGranularItemsInternal(syncUrl, token, userId, vaultKey)
				val outcome = if (includeVaultSnapshot) {
					uploadVaultSnapshotInternal(syncUrl, token, userId, vaultKey, forceOverwrite = false)
				} else {
					VaultSyncOutcome.UpToDate
				}
				if (outcome !is VaultSyncOutcome.Conflict && !hasDecryptWarning) {
					vaultKeyStore.setLastError(null)
				}
				outcome
			} catch (e: CancellationException) {
				throw e
			} catch (e: SyncApiException) {
				if (e.code == HttpURLConnection.HTTP_UNAUTHORIZED) {
					vaultKeyStore.setLastError("Session expired. Sign in again to continue syncing.")
				} else {
					vaultKeyStore.setLastError(e.message)
				}
				throw e
			} catch (e: Throwable) {
				vaultKeyStore.setLastError(e.message ?: "Sync failed")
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
				val hasDecryptWarning = syncGranularItemsInternal(vaultKeyStore.syncUrl, token, userId, vaultKey)
				if (!hasDecryptWarning) {
					vaultKeyStore.setLastError(null)
				}
			} catch (e: CancellationException) {
				throw e
			} catch (e: Throwable) {
				vaultKeyStore.setLastError(e.message ?: "Sync failed")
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

					ConflictResolution.USE_SERVER -> {
						val restored = downloadAndRestoreSnapshotInternal(
							syncUrl = syncUrl,
							token = token,
							userId = userId,
							vaultKey = vaultKey,
							isMerge = false,
							forceDownload = true,
						)
						if (restored is VaultSyncOutcome.Success) {
							refreshBookmarkTrackingFromDb()
							vaultKeyStore.lastLocalPushTimestamp = System.currentTimeMillis()
						}
						restored
					}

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
				if (outcome !is VaultSyncOutcome.Conflict) {
					vaultKeyStore.setLastError(null)
				}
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
			backupRepository.restoreVaultSnapshotBytes(
				jsonBytes = jsonBytes,
				isMerge = isMerge,
				applySettings = !isMerge,
			)
		}
	}

	/**
	 * Exports all 11 sections into a Zstd-compressed, AES-256-GCM encrypted `.futon-vault` blob.
	 */
	suspend fun exportEncryptedSnapshotBytes(): ByteArray = withContext(Dispatchers.IO) {
		val userId = checkNotNull(vaultKeyStore.getUserId()) { "Missing user id" }
		val vaultKey = checkNotNull(vaultKeyStore.getVaultKey()) { "Vault is locked" }
		try {
			val jsonBytes = backupRepository.exportVaultSnapshotBytes()
			val compressed = ZstdCodec.compress(jsonBytes, ZSTD_LEVEL)
			crypto.encryptSnapshotBlob(vaultKey, compressed, userId)
		} finally {
			vaultKey.fill(0)
		}
	}

	private suspend fun uploadVaultSnapshotInternal(
		syncUrl: String,
		token: String,
		userId: String,
		vaultKey: ByteArray,
		forceOverwrite: Boolean,
	): VaultSyncOutcome {
		if (!forceOverwrite && vaultKeyStore.snapshotVersion == 0L) {
			val meta = api.getVaultSyncMeta(syncUrl, token)
			if (meta.exists) {
				val info = SyncConflictInfo(
					expectedVersion = meta.version ?: 0L,
					detectedAt = System.currentTimeMillis(),
					message = "Remote vault snapshot already exists (v${meta.version ?: 0L})",
				)
				vaultKeyStore.setConflict(info)
				return VaultSyncOutcome.Conflict(info.expectedVersion, info.message)
			}
		}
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
					backupRepository.restoreVaultSnapshotBytes(
						jsonBytes = jsonBytes,
						isMerge = isMerge,
						applySettings = !isMerge,
					)
				}
				if (!isMerge) {
					refreshBookmarkTrackingFromDb()
				} else {
					val merged = vaultKeyStore.getKnownBookmarkIds().toMutableSet()
					collectCurrentBookmarkIds().forEach { merged.add(it) }
					vaultKeyStore.saveKnownBookmarkIds(merged)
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
	): Boolean {
		val since = vaultKeyStore.itemsSinceTimestamp.takeIf { it > 0L }
		val pulledItems = ArrayList<VaultItemDto>()
		var pullServerTimestamp = vaultKeyStore.itemsSinceTimestamp
		var nextCursor: String? = null
		var pageCount = 0
		while (true) {
			val page = api.getItems(
				baseUrl = syncUrl,
				token = token,
				sinceTimestampMs = since,
				cursor = nextCursor,
			)
			pulledItems += page.items
			if (page.serverTimestamp > pullServerTimestamp) {
				pullServerTimestamp = page.serverTimestamp
			}
			pageCount++
			if (!page.hasMore || page.nextCursor.isNullOrBlank()) {
				break
			}
			check(pageCount < MAX_PULL_PAGES) {
				"Exceeded maximum granular sync pages ($MAX_PULL_PAGES)"
			}
			nextCursor = page.nextCursor
		}

		var skippedCorruptCount = 0
		if (pulledItems.isNotEmpty()) {
			skippedCorruptCount = applyRemoteItems(pulledItems, userId, vaultKey)
		}
		if (pullServerTimestamp > vaultKeyStore.itemsSinceTimestamp) {
			vaultKeyStore.itemsSinceTimestamp = pullServerTimestamp
		}

		val lastLocalPush = vaultKeyStore.lastLocalPushTimestamp
		val pushStartTime = System.currentTimeMillis()
		val (outgoing, currentBookmarkIds) = collectOutgoingItems(userId, vaultKey, lastLocalPush)

		if (outgoing.isNotEmpty()) {
			val batches = chunkItemsForUpload(outgoing)
			for (batch in batches) {
				api.postItems(syncUrl, token, PostItemsRequest(batch))
			}
		}

		vaultKeyStore.saveKnownBookmarkIds(currentBookmarkIds)
		vaultKeyStore.lastLocalPushTimestamp = pushStartTime
		vaultKeyStore.lastSyncTimestamp = System.currentTimeMillis()
		runGcAfterPush()
		if (skippedCorruptCount > 0) {
			vaultKeyStore.setLastError(
				"Skipped $skippedCorruptCount unreadable sync item(s) after $MAX_DECRYPT_ATTEMPTS failed decryption attempts.",
			)
			return true
		}
		return false
	}

	private suspend fun applyRemoteItems(
		remoteItems: List<VaultItemDto>,
		userId: String,
		vaultKey: ByteArray,
	): Int {
		val decryptedPayloads = ArrayList<Pair<VaultItemDto, GranularSyncItemPayload>>(remoteItems.size)
		var skippedCorruptCount = 0
		for (dto in remoteItems) {
			val plaintext = runCatchingCancellable {
				crypto.decryptEnvelope(
					key = vaultKey,
					envelope = dto.encryptedPayload,
					aad = crypto.aadForItem(userId, dto.id),
				)
			}.getOrElse { error ->
				error.printStackTraceDebug()
				val attempts = vaultKeyStore.incrementDecryptFailure(dto.id)
				if (attempts < MAX_DECRYPT_ATTEMPTS) {
					val msg = "Sync paused: failed to decrypt item ${dto.id} (attempt $attempts/$MAX_DECRYPT_ATTEMPTS)"
					vaultKeyStore.setLastError(msg)
					throw IllegalStateException(msg, error)
				}
				vaultKeyStore.clearDecryptFailure(dto.id)
				skippedCorruptCount++
				continue
			}
			vaultKeyStore.clearDecryptFailure(dto.id)

			val payload = try {
				json.decodeFromString(
					GranularSyncItemPayload.serializer(),
					plaintext.toString(Charsets.UTF_8),
				)
			} catch (e: SerializationException) {
				// Forward-compatible: skip unknown payload types added in newer app versions
				e.printStackTraceDebug()
				continue
			}
			decryptedPayloads += dto to payload
		}
		if (decryptedPayloads.isEmpty()) return skippedCorruptCount

		// Apply categories before favourites so cross-device sync_id lookups resolve
		val ordered = decryptedPayloads.sortedBy { (_, payload) ->
			when (payload) {
				is GranularSyncItemPayload.CategoryItem -> 0
				is GranularSyncItemPayload.HistoryItem -> 1
				is GranularSyncItemPayload.FavouriteItem -> 2
				is GranularSyncItemPayload.BookmarkItem,
				is GranularSyncItemPayload.BookmarkTombstone,
				-> 3
			}
		}

		val knownBookmarks = vaultKeyStore.getKnownBookmarkIds().toMutableSet()
		withRemoteApply {
			runInDbTransaction {
				for ((dto, payload) in ordered) {
					val remoteDeletedAt = dto.deletedAt
					when (payload) {
						is GranularSyncItemPayload.CategoryItem -> {
							val cat = payload.category
							val syncId = cat.syncId ?: dto.id.removePrefix("category:")
							val remoteUpdatedAt = maxOf(cat.updatedAt, payload.updatedAt)
							val deletedAt = remoteDeletedAt ?: payload.deletedAt
							val dao = database.getFavouriteCategoriesDao()
							val existing = dao.findBySyncIdIncludingDeleted(syncId)
							val existingTs = existing?.let { maxOf(it.updatedAt, it.deletedAt) } ?: -1L
							if (deletedAt > 0L) {
								if (existing != null && existingTs <= deletedAt) {
									dao.markDeleted(existing.categoryId.toLong(), deletedAt)
								}
							} else if (existing == null) {
								dao.insert(
									cat.toEntity(
										localCategoryId = 0,
										resolvedSyncId = syncId,
									),
								)
							} else if (existingTs <= remoteUpdatedAt) {
								dao.upsert(
									cat.toEntity(
										localCategoryId = existing.categoryId,
										resolvedSyncId = syncId,
									),
								)
							}
						}

						is GranularSyncItemPayload.HistoryItem -> {
							val h = payload.history
							val deletedAt = remoteDeletedAt ?: payload.deletedAt
							val dao = database.getHistoryDao()
							val existing = dao.findIncludingDeleted(h.mangaId)
							val existingTs = existing?.let { maxOf(it.updatedAt, it.deletedAt) } ?: -1L
							if (deletedAt > 0L) {
								if (existing != null && existingTs <= deletedAt) {
									dao.markDeleted(h.mangaId, deletedAt)
								}
							} else if (existing == null || existingTs <= h.updatedAt) {
								upsertMangaBackup(h.manga)
								dao.upsert(h.toEntity())
							}
						}

						is GranularSyncItemPayload.FavouriteItem -> {
							val f = payload.favourite
							val deletedAt = remoteDeletedAt ?: payload.deletedAt
							val categorySyncId = payload.categorySyncId ?: f.categorySyncId
							val catDao = database.getFavouriteCategoriesDao()
							val localCategory = if (!categorySyncId.isNullOrBlank()) {
								catDao.findBySyncIdIncludingDeleted(categorySyncId)
							} else {
								catDao.findIncludingDeleted(f.categoryId.toInt())
							} ?: continue
							val localCategoryId = localCategory.categoryId.toLong()
							val favDao = database.getFavouritesDao()
							val existing = favDao.findIncludingDeleted(f.mangaId, localCategoryId)
							val existingTs = existing?.let { maxOf(it.createdAt, it.deletedAt) } ?: -1L
							if (deletedAt > 0L) {
								if (existing != null && existingTs <= deletedAt) {
									favDao.markDeleted(f.mangaId, localCategoryId, deletedAt)
								}
							} else if ((existing == null || existingTs <= f.createdAt) &&
								(localCategory.deletedAt == 0L || localCategory.deletedAt < f.createdAt)
							) {
								upsertMangaBackup(f.manga)
								favDao.upsert(f.toEntity(localCategoryId = localCategoryId))
							}
						}

						is GranularSyncItemPayload.BookmarkTombstone -> {
							database.getBookmarksDao().delete(payload.pageId)
							knownBookmarks.remove(
								GranularSyncItemPayload.bookmarkId(payload.mangaId, payload.pageId),
							)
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
		vaultKeyStore.saveKnownBookmarkIds(knownBookmarks)
		return skippedCorruptCount
	}

	private suspend fun collectOutgoingItems(
		userId: String,
		vaultKey: ByteArray,
		lastLocalPush: Long,
	): Pair<List<VaultItemUpsertDto>, Set<String>> {
		val outgoing = ArrayList<VaultItemUpsertDto>()
		val pushAll = lastLocalPush <= 0L

		val categories = database.getFavouriteCategoriesDao().findAllIncludingDeleted()
		val categorySyncIdByLocalId = HashMap<Long, String>(categories.size)
		for (cat in categories) {
			categorySyncIdByLocalId[cat.categoryId.toLong()] = cat.syncId
			if (pushAll || cat.createdAt >= lastLocalPush || cat.updatedAt >= lastLocalPush || cat.deletedAt >= lastLocalPush) {
				val id = GranularSyncItemPayload.categoryId(cat.syncId)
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
			val catSyncId = categorySyncIdByLocalId[f.categoryId] ?: continue
			if (pushAll || f.createdAt >= lastLocalPush || f.deletedAt >= lastLocalPush) {
				val id = GranularSyncItemPayload.favouriteId(f.mangaId, catSyncId)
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

		val previousBookmarkIds = vaultKeyStore.getKnownBookmarkIds()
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
			val (mangaId, pageId) = GranularSyncItemPayload.parseBookmarkId(removedId) ?: continue
			val tombstone = GranularSyncItemPayload.BookmarkTombstone(
				mangaId = mangaId,
				pageId = pageId,
				deletedAt = now,
			)
			outgoing += encryptItemUpsert(
				userId = userId,
				vaultKey = vaultKey,
				itemId = removedId,
				payload = tombstone,
				deletedAt = now,
			)
		}
		return outgoing to currentBookmarkIds
	}

	private suspend fun refreshBookmarkTrackingFromDb() {
		vaultKeyStore.saveKnownBookmarkIds(collectCurrentBookmarkIds())
	}

	private suspend fun collectCurrentBookmarkIds(): Set<String> {
		val ids = HashSet<String>()
		for ((_, entities) in collectAllBookmarks()) {
			for (entity in entities) {
				ids += GranularSyncItemPayload.bookmarkId(entity.mangaId, entity.pageId)
			}
		}
		return ids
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
		runInDbTransaction {
			database.getHistoryDao().gc(maxDeletionTime)
			database.getFavouritesDao().gc(maxDeletionTime)
			database.getFavouriteCategoriesDao().gc(maxDeletionTime)
		}
	}

	private suspend fun runInDbTransaction(block: suspend () -> Unit) {
		val customRunner = transactionRunner
		if (customRunner != null) {
			customRunner(block)
		} else {
			database.withTransaction { block() }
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

	private companion object {
		const val ZSTD_LEVEL = 3
		const val MAX_ITEMS_BATCH_BYTES = 1_500_000 // safely under 2 MB server limit
		const val MAX_PULL_PAGES = 100
		const val MAX_DECRYPT_ATTEMPTS = 3
	}
}
