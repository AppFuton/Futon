package io.github.landwarderer.futon.sync.domain

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import io.github.landwarderer.futon.core.exceptions.SyncApiException
import io.github.landwarderer.futon.core.util.ext.printStackTraceDebug
import io.github.landwarderer.futon.sync.crypto.VaultKeyStore
import java.net.HttpURLConnection
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@HiltWorker
class SyncWorker @AssistedInject constructor(
	@Assisted context: Context,
	@Assisted params: WorkerParameters,
	private val syncRepository: ZeroKnowledgeSyncRepository,
	private val vaultKeyStore: VaultKeyStore,
) : CoroutineWorker(context, params) {

	override suspend fun doWork(): Result {
		if (!vaultKeyStore.isSignedIn()) {
			pendingDeltaAfterRun.set(false)
			return Result.success()
		}
		val includeSnapshot = inputData.getBoolean(KEY_INCLUDE_SNAPSHOT, false)
		isRunning.set(true)
		return try {
			pendingDeltaAfterRun.set(false)
			val outcome = syncRepository.syncAll(includeVaultSnapshot = includeSnapshot)
			if (outcome is VaultSyncOutcome.Conflict) {
				return Result.failure()
			}
			var followUpPasses = 0
			while (pendingDeltaAfterRun.getAndSet(false) && followUpPasses < MAX_FOLLOWUP_PASSES) {
				followUpPasses++
				syncRepository.syncGranularItemsOnly()
			}
			if (pendingDeltaAfterRun.getAndSet(false)) {
				val request = OneTimeWorkRequestBuilder<SyncWorker>()
					.setConstraints(networkConstraints)
					.setInitialDelay(2L, TimeUnit.SECONDS)
					.setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
					.setInputData(workDataOf(KEY_INCLUDE_SNAPSHOT to false))
					.build()
				WorkManager.getInstance(applicationContext)
					.enqueueUniqueWork(UNIQUE_SYNC_WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
			}
			Result.success()
		} catch (e: CancellationException) {
			throw e
		} catch (e: SyncApiException) {
			e.printStackTraceDebug()
			if (e.code == HttpURLConnection.HTTP_UNAUTHORIZED || e.code == HttpURLConnection.HTTP_PRECON_FAILED) {
				Result.failure()
			} else {
				Result.retry()
			}
		} catch (e: Throwable) {
			e.printStackTraceDebug()
			Result.retry()
		} finally {
			isRunning.set(false)
		}
	}

	companion object {
		const val UNIQUE_SYNC_WORK = "futon_zero_knowledge_sync"
		private const val UNIQUE_PERIODIC_VAULT_WORK = "futon_zero_knowledge_periodic_vault"
		private const val KEY_INCLUDE_SNAPSHOT = "include_snapshot"
		private const val MAX_FOLLOWUP_PASSES = 3

		private val isRunning = AtomicBoolean(false)
		private val pendingDeltaAfterRun = AtomicBoolean(false)

		private val networkConstraints = Constraints.Builder()
			.setRequiredNetworkType(NetworkType.CONNECTED)
			.build()

		fun enqueueDeltaSync(workManager: WorkManager, delaySeconds: Long = 5L) {
			if (isRunning.get()) {
				pendingDeltaAfterRun.set(true)
			}
			val request = OneTimeWorkRequestBuilder<SyncWorker>()
				.setConstraints(networkConstraints)
				.setInitialDelay(delaySeconds, TimeUnit.SECONDS)
				.setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
				.setInputData(workDataOf(KEY_INCLUDE_SNAPSHOT to false))
				.build()
			workManager.enqueueUniqueWork(UNIQUE_SYNC_WORK, ExistingWorkPolicy.KEEP, request)
		}

		fun enqueueFullSync(workManager: WorkManager) {
			val request = OneTimeWorkRequestBuilder<SyncWorker>()
				.setConstraints(networkConstraints)
				.setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
				.setInputData(workDataOf(KEY_INCLUDE_SNAPSHOT to true))
				.build()
			workManager.enqueueUniqueWork(UNIQUE_SYNC_WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
		}

		fun schedulePeriodicVaultSync(workManager: WorkManager) {
			val request = PeriodicWorkRequestBuilder<SyncWorker>(12, TimeUnit.HOURS)
				.setConstraints(networkConstraints)
				.setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES)
				.setInputData(workDataOf(KEY_INCLUDE_SNAPSHOT to true))
				.build()
			workManager.enqueueUniquePeriodicWork(
				UNIQUE_PERIODIC_VAULT_WORK,
				ExistingPeriodicWorkPolicy.KEEP,
				request,
			)
		}

		fun cancelAll(workManager: WorkManager) {
			workManager.cancelUniqueWork(UNIQUE_SYNC_WORK)
			workManager.cancelUniqueWork(UNIQUE_PERIODIC_VAULT_WORK)
		}
	}
}
