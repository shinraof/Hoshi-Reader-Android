package moe.antimony.hoshi.features.gsm

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.Lazy
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import moe.antimony.hoshi.R
import moe.antimony.hoshi.ui.ErrorDiagnosticEvents
import moe.antimony.hoshi.ui.UiText

internal interface GsmSyncScheduler {
    fun enqueueRetry()
}

internal object NoOpGsmSyncScheduler : GsmSyncScheduler {
    override fun enqueueRetry() = Unit
}

@Singleton
internal class WorkManagerGsmSyncScheduler @Inject constructor(
    private val workManager: Lazy<WorkManager>,
) : GsmSyncScheduler {
    override fun enqueueRetry() {
        val request = OneTimeWorkRequestBuilder<GsmSyncWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build(),
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        workManager.get().enqueueUniqueWork(UNIQUE_WORK_NAME, ExistingWorkPolicy.KEEP, request)
    }

    private companion object {
        const val UNIQUE_WORK_NAME = "hoshi-gsm-sync"
    }
}

@HiltWorker
internal class GsmSyncWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val gsmRepository: GsmRepository,
    private val settingsRepository: GsmSettingsRepository,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val settings = settingsRepository.settings.first()
        if (!settings.enabled || GsmUrlValidator.validate(settings.baseUrl) !is GsmUrlValidationResult.Valid) {
            return Result.success()
        }
        return try {
            gsmRepository.syncPending(settings.baseUrl)
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: IOException) {
            if (error is GsmHttpException && error.statusCode in 400..499) {
                ErrorDiagnosticEvents.buffer.record(UiText.Resource(R.string.gsm_sync_failed), error)
                Result.failure()
            } else if (runAttemptCount < MAX_RETRY_ATTEMPTS) {
                Result.retry()
            } else {
                ErrorDiagnosticEvents.buffer.record(UiText.Resource(R.string.gsm_sync_failed), error)
                Result.failure()
            }
        } catch (error: Exception) {
            ErrorDiagnosticEvents.buffer.record(UiText.Resource(R.string.gsm_sync_failed), error)
            Result.failure()
        }
    }

    private companion object {
        const val MAX_RETRY_ATTEMPTS = 4
    }
}
