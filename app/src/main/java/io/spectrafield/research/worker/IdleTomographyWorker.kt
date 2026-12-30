package io.spectrafield.research.worker

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import io.spectrafield.research.SpectraFieldApp

/**
 * Autonomous Background Worker triggered by Android WorkManager when the
 * Samsung Galaxy S25 is charging and idle (e.g., overnight on a nightstand).
 * Runs Deep-Pass (1100-iteration FISTA) RF Tomography on unsolved survey sessions
 * under hardware thermal governance, checkpointing each completed session to SQLite.
 */
class IdleTomographyWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? SpectraFieldApp ?: return Result.failure()
        val unsolvedIds = app.database.getUnsolvedSessionIds()
        if (unsolvedIds.isEmpty()) {
            return Result.success()
        }

        var solvedCount = 0
        var totalMflops = 0.0
        for (sessionId in unsolvedIds) {
            if (isStopped) break
            val res = app.computeCoordinator.solveSession(
                sessionId = sessionId,
                deepOvernightMode = true
            )
            if (res != null) {
                solvedCount++
                totalMflops = res.estimatedMflops
            }
        }

        if (solvedCount > 0) {
            postCompletionNotification(solvedCount, totalMflops)
        }
        return Result.success()
    }

    private fun postCompletionNotification(solvedCount: Int, mflops: Double) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                applicationContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }

        val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channelId = "spectrafield_idle_results"
        if (nm.getNotificationChannel(channelId) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    channelId,
                    "Overnight Idle Tomography Results",
                    NotificationManager.IMPORTANCE_DEFAULT
                )
            )
        }

        val notif = NotificationCompat.Builder(applicationContext, channelId)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Overnight RF Tomography Complete")
            .setContentText("Solved $solvedCount research session(s) during idle charging (${"%.0f".format(mflops)} MFLOPS).")
            .setAutoCancel(true)
            .build()

        nm.notify(4202, notif)
    }
}
