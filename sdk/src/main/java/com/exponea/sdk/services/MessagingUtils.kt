package com.exponea.sdk.services

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.annotation.RequiresApi
import com.exponea.sdk.models.DeviceProperties
import com.exponea.sdk.models.NotificationChannelImportance
import com.exponea.sdk.util.Logger

internal class MessagingUtils {

    companion object {
        internal fun areNotificationsBlockedForTheApp(
            context: Context,
            notificationManager: NotificationManager,
            pushChannelId: String
        ): Boolean {
            val notificationsEnabledForAppGlobally = notificationManager.areNotificationsEnabled()
            if (!notificationsEnabledForAppGlobally) return true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val exponeaNotificationChannel = getNotificationChannel(notificationManager, pushChannelId)
                if (exponeaNotificationChannel == null) {
                    Logger.e(
                        this,
                        "Notification channel needs to be created. Push notifications are blocked until then"
                    )
                    return true
                }
                return exponeaNotificationChannel.isChannelBlocked(notificationManager)
            }
            return false
        }

        @RequiresApi(Build.VERSION_CODES.O)
        private fun NotificationChannel.isChannelBlocked(notificationManager: NotificationManager): Boolean {
            if (importance == NotificationManager.IMPORTANCE_NONE) return true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                return group?.let {
                    notificationManager.getNotificationChannelGroup(it)?.isBlocked
                } == true
            }
            return false
        }

        internal fun getPendingIntentFlags(): Int {
            return PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        }

        fun doesChannelExists(notificationManager: NotificationManager, channelId: String): Boolean {
            return getNotificationChannel(notificationManager, channelId) != null
        }

        fun getNotificationChannel(notificationManager: NotificationManager, channelId: String): NotificationChannel? {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                notificationManager.getNotificationChannel(channelId)
            } else {
                null
            }
        }

        fun isSilentPush(data: Map<String, Any>): Boolean = data["silent"] == "true"

        fun getNotificationChannelImportance(
            notificationManager: NotificationManager,
            channelId: String
        ): NotificationChannelImportance {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                return NotificationChannelImportance.UNKNOWN
            }
            val notificationChannel = getNotificationChannel(notificationManager, channelId)
                ?: return NotificationChannelImportance.UNKNOWN
            return when (notificationChannel.importance) {
                NotificationManager.IMPORTANCE_UNSPECIFIED -> NotificationChannelImportance.UNSPECIFIED
                NotificationManager.IMPORTANCE_NONE -> NotificationChannelImportance.NONE
                NotificationManager.IMPORTANCE_MIN -> NotificationChannelImportance.MIN
                NotificationManager.IMPORTANCE_LOW -> NotificationChannelImportance.LOW
                NotificationManager.IMPORTANCE_DEFAULT -> NotificationChannelImportance.DEFAULT
                NotificationManager.IMPORTANCE_HIGH -> NotificationChannelImportance.HIGH
                NotificationManager.IMPORTANCE_MAX -> NotificationChannelImportance.MAX
                else -> NotificationChannelImportance.UNKNOWN
            }
        }

        fun getIntentAppOpen(context: Context): Intent? {
            val launchIntent = context.packageManager.getLaunchIntentForPackage(
                context.packageName
            )
            if (launchIntent == null) {
                Logger.e(this, "Unable to get launch intent of app, please check your manifest")
                return null
            }
            // Removing "package" from the intent treats the app as if it was started externally
            // and prevents another instance of the Activity from being created.
            launchIntent.setPackage(null)
            launchIntent.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
            return launchIntent
        }

        fun multiPendingIntentsAllowed(): Boolean =
            determinePushTrackingActivityClass() == ExponeaPushTrackingActivity::class.java

        // The variant for Xiaomi family devices up to API 29 is still required, it is not an old-API leftover.
        fun determinePushTrackingActivityClass() = when {
            DeviceProperties.isXiaomi() && Build.VERSION.SDK_INT <= Build.VERSION_CODES.Q ->
                ExponeaPushTrackingActivityOlderApi::class.java
            else ->
                ExponeaPushTrackingActivity::class.java
        }
    }
}
