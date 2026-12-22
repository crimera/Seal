package com.junkfood.seal.util

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationChannelGroup
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE
import androidx.core.app.NotificationManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.junkfood.seal.App.Companion.context
import com.junkfood.seal.NotificationActionReceiver
import com.junkfood.seal.NotificationActionReceiver.Companion.ACTION_CANCEL_TASK
import com.junkfood.seal.NotificationActionReceiver.Companion.ACTION_ERROR_REPORT
import com.junkfood.seal.NotificationActionReceiver.Companion.ACTION_KEY
import com.junkfood.seal.NotificationActionReceiver.Companion.ACTION_LIVE_UPDATE_DISMISSED
import com.junkfood.seal.NotificationActionReceiver.Companion.ERROR_REPORT_KEY
import com.junkfood.seal.NotificationActionReceiver.Companion.NOTIFICATION_ID_KEY
import com.junkfood.seal.NotificationActionReceiver.Companion.TASK_ID_KEY
import com.junkfood.seal.R
import com.junkfood.seal.util.PreferenceUtil.getBoolean
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "NotificationUtil"

/** Android 16 (Baklava) is the first release with promoted live updates. */
private const val LIVE_UPDATE_MIN_API = 36

/** Keeps the dismiss intent from colliding with the cancel action, which reuses the notification id. */
private const val DISMISS_REQUEST_CODE_OFFSET = 100_000

@SuppressLint("StaticFieldLeak")
object NotificationUtil {
    private val notificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val notificationManagerCompat = NotificationManagerCompat.from(context)
    private const val PROGRESS_MAX = 100
    private const val PROGRESS_INITIAL = 0
    private const val CHANNEL_ID = "download_notification"
    private const val SERVICE_CHANNEL_ID = "download_service"
    private const val NOTIFICATION_GROUP_ID = "seal.download.notification"
    private const val DEFAULT_NOTIFICATION_ID = 100
    const val SERVICE_NOTIFICATION_ID = 123
    private const val PROMOTION_STATE_TTL_MS = 5_000L
    private lateinit var serviceNotification: Notification

    /**
     * Live updates the user dismissed. The system demotes a dismissed live update to a regular
     * notification, and it must not be promoted again for the same task.
     */
    private val dismissedLiveUpdates = ConcurrentHashMap<Int, Boolean>()

    /** Cached system-level promotion state; re-checked periodically since it is a binder call. */
    @Volatile private var promotionAllowedCache: Boolean? = null
    private var promotionStateCheckedAt = 0L

    //    private var builder =
    //        NotificationCompat.Builder(context, CHANNEL_ID).setSmallIcon(R.drawable.ic_stat_seal)
    private val commandNotificationBuilder =
        NotificationCompat.Builder(context, CHANNEL_ID).setSmallIcon(R.drawable.ic_stat_seal)

    @RequiresApi(Build.VERSION_CODES.O)
    fun createNotificationChannel() {
        val name = context.getString(R.string.channel_name)
        val descriptionText = context.getString(R.string.channel_description)
        // Promoted notifications require a channel that is not IMPORTANCE_MIN.
        val importance = NotificationManager.IMPORTANCE_LOW
        val channelGroup =
            NotificationChannelGroup(NOTIFICATION_GROUP_ID, context.getString(R.string.download))
        val channel =
            NotificationChannel(CHANNEL_ID, name, importance).apply {
                description = descriptionText
                group = NOTIFICATION_GROUP_ID
            }
        val serviceChannel =
            NotificationChannel(SERVICE_CHANNEL_ID, name, importance).apply {
                description = context.getString(R.string.service_title)
                group = NOTIFICATION_GROUP_ID
            }
        notificationManager.createNotificationChannelGroup(channelGroup)
        notificationManager.createNotificationChannel(channel)
        notificationManager.createNotificationChannel(serviceChannel)
    }

    /** Whether the platform can render promoted live updates at all. */
    fun areLiveUpdatesSupported(): Boolean = Build.VERSION.SDK_INT >= LIVE_UPDATE_MIN_API

    /** Whether the user allows Seal to post promoted notifications in system settings. */
    fun canPostPromotedNotifications(): Boolean {
        if (!areLiveUpdatesSupported()) return false
        val now = SystemClock.elapsedRealtime()
        promotionAllowedCache
            ?.takeIf { now - promotionStateCheckedAt < PROMOTION_STATE_TTL_MS }
            ?.let {
                return it
            }
        val allowed =
            runCatching { notificationManagerCompat.canPostPromotedNotifications() }
                .getOrDefault(false)
        promotionAllowedCache = allowed
        promotionStateCheckedAt = now
        return allowed
    }

    /**
     * Requesting promotion is only an extra flag; the system still decides eligibility. Do not
     * gate it on our own permission probe, or a stale/OEM-specific result silently disables the
     * feature.
     */
    private fun shouldRequestPromotion(notificationId: Int): Boolean {
        if (!areLiveUpdatesSupported()) return false
        if (!LIVE_UPDATES.getBoolean()) return false
        return !dismissedLiveUpdates.containsKey(notificationId)
    }

    @RequiresApi(LIVE_UPDATE_MIN_API)
    private fun liveUpdateProgressStyle(
        progress: Int,
        isIndeterminate: Boolean,
    ): NotificationCompat.ProgressStyle =
        NotificationCompat.ProgressStyle().also { style ->
            if (isIndeterminate) {
                style.setProgressIndeterminate(true)
                return style
            }
            style.setProgress(progress)
            style.setStyledByProgress(true)
            style.setProgressTrackerIcon(
                IconCompat.createWithResource(context, R.drawable.ic_stat_seal)
            )
        }

    @RequiresApi(LIVE_UPDATE_MIN_API)
    private fun NotificationCompat.Builder.configureProgressStyle(
        progress: Int,
        isIndeterminate: Boolean,
        isPromoted: Boolean,
        etaSeconds: Long?,
    ) {
        if (isPromoted) {
            setRequestPromotedOngoing(true)
            if (!isIndeterminate) setShortCriticalText("$progress%")
            etaSeconds
                ?.takeIf { it > 0 }
                ?.let {
                    // Drives the countdown shown in the live update status chip.
                    setWhen(System.currentTimeMillis() + it * 1_000)
                        .setUsesChronometer(true)
                        .setChronometerCountDown(true)
                }
        }
        setStyle(liveUpdateProgressStyle(progress, isIndeterminate))
    }

    fun notifyProgress(
        title: String,
        notificationId: Int = DEFAULT_NOTIFICATION_ID,
        progress: Int = PROGRESS_INITIAL,
        taskId: String? = null,
        text: String? = null,
        etaSeconds: Long? = null,
    ) {
        if (!NOTIFICATION.getBoolean()) return
        notificationManager.notify(
            notificationId,
            buildProgressNotification(
                notificationId = notificationId,
                title = title,
                progress = progress,
                text = text,
                cancelIntent = taskId?.let { makeCancelPendingIntent(it, notificationId) },
                etaSeconds = etaSeconds,
            ),
        )
    }

    /**
     * Builds an ongoing progress notification. On Android 16+ it also qualifies as a live
     * update when promotion is requested and allowed.
     */
    private fun buildProgressNotification(
        notificationId: Int,
        title: String,
        progress: Int,
        text: String?,
        cancelIntent: PendingIntent?,
        etaSeconds: Long? = null,
    ): Notification {
        val isIndeterminate = progress <= PROGRESS_INITIAL
        val isPromoted = shouldRequestPromotion(notificationId)

        val builder =
            NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_seal)
                .setContentTitle(title)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setDeleteIntent(makeDismissPendingIntent(notificationId))

        text?.let { builder.setContentText(it) }
        cancelIntent?.let {
            builder.addAction(R.drawable.outline_cancel_24, context.getString(R.string.cancel), it)
        }

        if (Build.VERSION.SDK_INT >= LIVE_UPDATE_MIN_API) {
            builder.configureProgressStyle(progress, isIndeterminate, isPromoted, etaSeconds)
        } else {
            builder.setProgress(PROGRESS_MAX, progress, isIndeterminate)
            text?.let { builder.setStyle(NotificationCompat.BigTextStyle().bigText(it)) }
        }
        return builder.build()
    }

    fun finishNotification(
        notificationId: Int = DEFAULT_NOTIFICATION_ID,
        title: String? = null,
        text: String? = null,
        intent: PendingIntent? = null,
    ) {
        Log.d(TAG, "finishNotification: ")
        notificationManager.cancel(notificationId)
        dismissedLiveUpdates.remove(notificationId)
        if (!NOTIFICATION.getBoolean()) return

        val builder =
            NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_seal)
                .setContentText(text)
                .setOngoing(false)
                .setAutoCancel(true)
        title?.let { builder.setContentTitle(it) }
        intent?.let { builder.setContentIntent(it) }
        notificationManager.notify(notificationId, builder.build())
    }

    fun finishNotificationForCustomCommands(
        notificationId: Int = DEFAULT_NOTIFICATION_ID,
        title: String? = null,
        text: String? = null,
    ) {
        //        notificationManager.cancel(notificationId)
        val builder =
            NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_seal)
                .setContentText(text)
                .setProgress(0, 0, false)
                .setAutoCancel(true)
                .setOngoing(false)
                .setStyle(null)
        title?.let { builder.setContentTitle(it) }

        notificationManager.notify(notificationId, builder.build())
    }

    fun makeServiceNotification(intent: PendingIntent, text: String? = null): Notification {
        serviceNotification =
            NotificationCompat.Builder(context, SERVICE_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_seal)
                .setContentTitle(context.getString(R.string.service_title))
                .setContentText(text)
                .setOngoing(true)
                .setContentIntent(intent)
                .setForegroundServiceBehavior(FOREGROUND_SERVICE_IMMEDIATE)
                .build()
        return serviceNotification
    }

    fun updateServiceNotificationForPlaylist(index: Int, itemCount: Int) {
        serviceNotification =
            NotificationCompat.Builder(context, serviceNotification)
                .setContentTitle(context.getString(R.string.service_title) + " ($index/$itemCount)")
                .build()
        notificationManager.notify(SERVICE_NOTIFICATION_ID, serviceNotification)
    }

    fun cancelNotification(notificationId: Int) {
        notificationManager.cancel(notificationId)
        dismissedLiveUpdates.remove(notificationId)
    }

    /** Called when the user dismisses a promoted live update, so it is not promoted again. */
    fun onLiveUpdateDismissed(notificationId: Int) {
        dismissedLiveUpdates[notificationId] = true
        Log.d(TAG, "live update dismissed, will not promote again: $notificationId")
    }

    private fun makeCancelPendingIntent(taskId: String, notificationId: Int): PendingIntent =
        Intent(context.applicationContext, NotificationActionReceiver::class.java)
            .putExtra(TASK_ID_KEY, taskId)
            .putExtra(NOTIFICATION_ID_KEY, notificationId)
            .putExtra(ACTION_KEY, ACTION_CANCEL_TASK)
            .run {
                PendingIntent.getBroadcast(
                    context.applicationContext,
                    notificationId,
                    this,
                    PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE,
                )
            }

    private fun makeDismissPendingIntent(notificationId: Int): PendingIntent =
        Intent(context.applicationContext, NotificationActionReceiver::class.java)
            .putExtra(NOTIFICATION_ID_KEY, notificationId)
            .putExtra(ACTION_KEY, ACTION_LIVE_UPDATE_DISMISSED)
            .run {
                PendingIntent.getBroadcast(
                    context.applicationContext,
                    notificationId + DISMISS_REQUEST_CODE_OFFSET,
                    this,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            }

    fun notifyError(
        title: String,
        textId: Int = R.string.download_error_msg,
        notificationId: Int,
        report: String,
    ) {
        if (!NOTIFICATION.getBoolean()) return

        val intent =
            Intent()
                .setClass(context, NotificationActionReceiver::class.java)
                .putExtra(NOTIFICATION_ID_KEY, notificationId)
                .putExtra(ERROR_REPORT_KEY, report)
                .putExtra(ACTION_KEY, ACTION_ERROR_REPORT)

        val pendingIntent =
            PendingIntent.getBroadcast(
                context,
                notificationId,
                intent,
                PendingIntent.FLAG_ONE_SHOT or
                    PendingIntent.FLAG_IMMUTABLE or
                    PendingIntent.FLAG_UPDATE_CURRENT,
            )
        NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_seal)
            .setContentTitle(title)
            .setContentText(context.getString(textId))
            .setOngoing(false)
            .addAction(
                R.drawable.outline_content_copy_24,
                context.getString(R.string.copy_error_report),
                pendingIntent,
            )
            .run {
                notificationManager.cancel(notificationId)
                dismissedLiveUpdates.remove(notificationId)
                notificationManager.notify(notificationId, build())
            }
    }

    fun makeNotificationForCustomCommand(
        notificationId: Int,
        taskId: String,
        progress: Int,
        text: String? = null,
        templateName: String,
        taskUrl: String,
        etaSeconds: Long? = null,
    ) {
        if (!NOTIFICATION.getBoolean()) return

        notificationManager.notify(
            notificationId,
            buildProgressNotification(
                notificationId = notificationId,
                title =
                    "[${templateName}_${taskUrl}] " +
                        context.getString(R.string.execute_command_notification),
                progress = progress,
                text = text,
                cancelIntent = makeCancelPendingIntent(taskId, notificationId),
                etaSeconds = etaSeconds,
            ),
        )
    }

    fun cancelAllNotifications() {
        notificationManager.cancelAll()
        dismissedLiveUpdates.clear()
    }

    fun areNotificationsEnabled(): Boolean {
        return if (Build.VERSION.SDK_INT <= 24) true
        else notificationManager.areNotificationsEnabled()
    }
}
