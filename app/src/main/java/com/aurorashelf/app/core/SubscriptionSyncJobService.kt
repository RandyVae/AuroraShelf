package com.aurorashelf.app.core

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.aurorashelf.app.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray

class SubscriptionSyncJobService : JobService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onStartJob(params: JobParameters?): Boolean {
        serviceScope.launch {
            runCatching {
                AuroraCoreManager.initialize(applicationContext)
                AuroraCoreManager.runDueSubscriptions(forceAll = false, intervalMinutes = 60, workerId = "android-job")
                    .onSuccess {
                        postUndeliveredNotifications(applicationContext)
                    }
            }.onFailure { err ->
                Log.w(TAG, "subscription sync job failed", err)
            }
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean = true

    companion object {
        private const val TAG = "SubscriptionSyncJob"
        const val JOB_ID = 42081
        const val CHANNEL_ID = "aurora_subscriptions"

        fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(NotificationManager::class.java) ?: return
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "订阅与追更通知",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    description = "订阅源与连载作品有更新时提醒（锁屏隐私保护）"
                    lockscreenVisibility = NotificationCompat.VISIBILITY_PRIVATE
                }
                nm.createNotificationChannel(ch)
            }
        }

        fun schedule(context: Context) {
            ensureChannel(context)
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            if (scheduler.getPendingJob(JOB_ID) != null) return
            val info = JobInfo.Builder(JOB_ID, ComponentName(context, SubscriptionSyncJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(60L * 60L * 1000L)
                .setPersisted(false)
                .build()
            runCatching { scheduler.schedule(info) }
        }

        fun postUndeliveredNotifications(context: Context) {
            ensureChannel(context)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) return
            }
            val raw = AuroraCoreManager.popUndeliveredNotificationsJson(limit = 10)
            val arr = runCatching { JSONArray(raw) }.getOrDefault(JSONArray())
            val nm = NotificationManagerCompat.from(context)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val title = obj.optString("title", "订阅更新").ifBlank { "订阅更新" }
                val source = obj.optString("source_key", "").removePrefix("plugin:")
                val notif = NotificationCompat.Builder(context, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_launcher_foreground)
                    .setContentTitle(if (source.isNotBlank()) "$source 有新内容" else "订阅更新")
                    .setContentText(title)
                    .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                    .setAutoCancel(true)
                    .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                    .build()
                runCatching { nm.notify((obj.optString("event_key").hashCode() and 0x7fffffff), notif) }
            }
        }
    }
}
