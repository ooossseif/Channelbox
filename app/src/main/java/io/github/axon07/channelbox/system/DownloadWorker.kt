package io.github.axon07.channelbox.system

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.github.axon07.channelbox.R
import io.github.axon07.channelbox.container
import io.github.axon07.channelbox.data.Downloads
import java.util.concurrent.TimeUnit

/**
 * Runs the download list in the background (also while the TV is off), as a foreground job so
 * Android doesn't stop it. Ends as soon as there's nothing to do or something starts playing;
 * the screen starts it again afterwards, and "night only" schedules it for 1:00.
 */
class DownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val downloads = applicationContext.container.downloads
        if (!downloads.hasWork()) return Result.success()
        if (!downloads.allowedNow()) {
            enqueue(applicationContext, downloads.untilNight())
            return Result.success()
        }
        try {
            setForeground(foregroundInfo())
        } catch (_: Exception) {
            // Some Android versions refuse this from the background; download anyway.
        }
        // Keep Wi-Fi at full speed while the screen is off.
        val wifi = (applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
            ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "channelbox-downloads")
            ?.apply { setReferenceCounted(false); acquire() }
        try {
            when (downloads.run()) {
                Downloads.Stop.NOT_NOW -> enqueue(applicationContext, downloads.untilNight())
                else -> Unit // finished, or waiting for playback to end (the screen restarts it)
            }
        } finally {
            runCatching { wifi?.release() }
        }
        return Result.success()
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo()

    private fun foregroundInfo(): ForegroundInfo {
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW))
        }
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(R.drawable.ic_record)
            .setContentTitle("Channelbox is downloading")
            .setOngoing(true)
            .setSilent(true)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val NAME = "downloads"
        private const val CHANNEL = "downloads"
        private const val NOTIFICATION_ID = 4190

        /** Starts the list (after [delayMs]); does nothing if it's already running. */
        fun enqueue(context: Context, delayMs: Long = 0, replace: Boolean = delayMs > 0) {
            val request = OneTimeWorkRequestBuilder<DownloadWorker>()
                .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                NAME, if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP, request,
            )
        }
    }
}
