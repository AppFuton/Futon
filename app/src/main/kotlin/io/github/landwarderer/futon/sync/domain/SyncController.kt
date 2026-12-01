package io.github.landwarderer.futon.sync.domain

import androidx.room.InvalidationTracker
import androidx.room.withTransaction
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import io.github.landwarderer.futon.core.db.MangaDatabase
import io.github.landwarderer.futon.core.db.TABLE_FAVOURITES
import io.github.landwarderer.futon.core.db.TABLE_FAVOURITE_CATEGORIES
import io.github.landwarderer.futon.core.db.TABLE_HISTORY
import io.github.landwarderer.futon.core.util.ext.processLifecycleScope
import io.github.landwarderer.futon.sync.crypto.VaultKeyStore
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Observes local database mutations and schedules background zero-knowledge sync via WorkManager.
 */
@Singleton
class SyncController @Inject constructor(
	private val dbProvider: Provider<MangaDatabase>,
	private val vaultKeyStore: VaultKeyStore,
	private val workManager: WorkManager,
	private val syncRepository: ZeroKnowledgeSyncRepository,
) : InvalidationTracker.Observer(arrayOf(TABLE_HISTORY, TABLE_FAVOURITES, TABLE_FAVOURITE_CATEGORIES, TABLE_BOOKMARKS)) {

	private val mutex = Mutex()
	private val defaultGcPeriod = TimeUnit.DAYS.toMillis(2)

	override fun onInvalidated(tables: Set<String>) {
		if (syncRepository.isApplyingRemoteChanges) {
			return
		}
		processLifecycleScope.launch(Dispatchers.IO) {
			onTablesInvalidated(tables)
		}
	}

	fun isEnabled(): Boolean = vaultKeyStore.isSignedIn() && vaultKeyStore.autoSyncEnabled

	fun observeSyncStatus(): Flow<Boolean> =
		workManager.getWorkInfosForUniqueWorkFlow(SyncWorker.UNIQUE_SYNC_WORK)
			.map { infos ->
				infos.any { it.state == WorkInfo.State.RUNNING }
			}

	suspend fun requestFullSync() = withContext(Dispatchers.IO) {
		mutex.withLock {
			if (vaultKeyStore.isSignedIn()) {
				SyncWorker.enqueueFullSync(workManager)
				SyncWorker.schedulePeriodicVaultSync(workManager)
			}
		}
	}

	suspend fun requestDeltaSync() = withContext(Dispatchers.IO) {
		mutex.withLock {
			if (vaultKeyStore.isSignedIn()) {
				SyncWorker.enqueueDeltaSync(workManager, delaySeconds = 0L)
			}
		}
	}

	fun onSignedIn() {
		SyncWorker.enqueueFullSync(workManager)
		SyncWorker.schedulePeriodicVaultSync(workManager)
	}

	fun onSignedOut() {
		SyncWorker.cancelAll(workManager)
	}

	private suspend fun onTablesInvalidated(tables: Set<String>) = mutex.withLock {
		if (!vaultKeyStore.isSignedIn() || !vaultKeyStore.autoSyncEnabled) {
			val favourites = TABLE_FAVOURITES in tables || TABLE_FAVOURITE_CATEGORIES in tables
			val history = TABLE_HISTORY in tables
			if (favourites || history) {
				dbProvider.get().gc(favourites, history)
			}
			return
		}
		SyncWorker.enqueueDeltaSync(workManager)
	}

	private suspend fun MangaDatabase.gc(favourites: Boolean, history: Boolean) = withTransaction {
		val deletedAt = System.currentTimeMillis() - defaultGcPeriod
		if (history) {
			getHistoryDao().gc(deletedAt)
		}
		if (favourites) {
			getFavouritesDao().gc(deletedAt)
			getFavouriteCategoriesDao().gc(deletedAt)
		}
	}

	private companion object {
		const val TABLE_BOOKMARKS = "bookmarks"
	}
}
