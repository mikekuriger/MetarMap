package com.airportweather.map

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat

/**
 * Keeps the app in the foreground state while a track is being recorded.
 *
 * The recorder and the location callback still live in [MainActivity]; this
 * service does no work of its own. Its job is to hold a "location" foreground
 * service so Android keeps delivering GPS fixes at full rate when the screen
 * turns off or another app is on top. Without it, background location is
 * throttled to a few fixes an hour and the recorded track has long gaps.
 *
 * Started when recording begins and stopped when it ends -- see
 * MainActivity.syncRecordingService.
 */
class TrackRecordingService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            val notification = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            // Location permission revoked, or the OS refused the foreground
            // start. Recording carries on in the activity, just unprotected.
            Log.w(TAG, "Could not enter foreground: ${e.message}")
            stopSelf()
        }
        // The recorder lives in the activity, so there is nothing to resume if
        // the process is killed -- don't ask to be restarted.
        return START_NOT_STICKY
    }

    private fun buildNotification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Track recording",
                NotificationManager.IMPORTANCE_LOW,
            ).apply { description = "Shown while a flight track is being recorded" }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }

        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_plane)
            .setContentTitle("Recording flight track")
            .setContentText("MetarMap is using GPS to record your track")
            .setOngoing(true)
            .setContentIntent(openApp)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    companion object {
        private const val TAG = "TrackRecordingService"
        private const val CHANNEL_ID = "track_recording"
        private const val NOTIFICATION_ID = 4201

        /** Call only while the app is visible; background starts are refused by the OS. */
        fun start(context: Context) {
            try {
                context.startService(Intent(context, TrackRecordingService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "Could not start: ${e.message}")
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, TrackRecordingService::class.java))
        }
    }
}
