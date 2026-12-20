package pl.familylocator.child

import android.content.Context
import android.content.Intent
import android.os.Build
import android.app.Application
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.Constraints
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.google.firebase.Timestamp
import pl.familylocator.shared.FirebaseRepository
import pl.familylocator.shared.LocationPoint

class LocationSyncWorker(
    appContext: Context,
    workerParameters: WorkerParameters
) : CoroutineWorker(appContext, workerParameters) {

    override suspend fun doWork(): Result {
        val repository = FirebaseRepository()
        val familyId = repository.currentFamilyId() ?: return Result.retry()
        val store = OfflineLocationStore(applicationContext)

        return try {
            while (true) {
                val batch = store.oldest(limit = UPLOAD_BATCH_SIZE)
                if (batch.isEmpty()) break
                repository.writeLocationsBatch(
                    familyId,
                    batch.map { location ->
                        LocationPoint.map(
                            latitude = location.latitude,
                            longitude = location.longitude,
                            accuracy = location.accuracyMeters,
                            speed = location.speedMetersPerSecond,
                            battery = location.batteryPercent,
                            moving = location.moving,
                            tripId = location.tripId,
                            recordedAt = Timestamp(location.recordedAtMillis / 1000, 0)
                        )
                    }
                )
                batch.forEach { store.delete(it.id) }
            }
            Result.success()
        } catch (error: Exception) {
            Result.retry()
        } finally {
            store.close()
        }
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "location-upload"
        private const val UPLOAD_BATCH_SIZE = 100

        fun enqueue(context: Context) {
            if (isGeoProcess(context)) {
                // WorkManager is process-local and stores state in a shared
                // SQLite database. Never create a second instance in :geo;
                // wake the default process instead.
                context.sendBroadcast(
                    Intent(context, LocationSyncRequestReceiver::class.java)
                )
                return
            }

            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val request = OneTimeWorkRequestBuilder<LocationSyncWorker>()
                .setConstraints(constraints)
                .build()

            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_WORK_NAME,
                // One worker drains the queue in batches. Appending a new
                // worker for every location created a long chain and kept
                // the child device busy even after the network recovered.
                ExistingWorkPolicy.KEEP,
                request
            )
        }

        private fun isGeoProcess(context: Context): Boolean {
            val processName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                Application.getProcessName()
            } else {
                null
            }
            return processName == "${context.packageName}:geo"
        }
    }
}
