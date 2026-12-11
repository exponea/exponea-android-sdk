package com.exponea.sdk.manager

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.text.format.DateUtils
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import com.exponea.sdk.Exponea
import com.exponea.sdk.ExponeaExtras
import com.exponea.sdk.models.Constants
import com.exponea.sdk.models.DeviceProperties
import com.exponea.sdk.models.EventType
import com.exponea.sdk.models.ExponeaConfiguration
import com.exponea.sdk.models.ExponeaNotificationActionType
import com.exponea.sdk.models.NotificationAction
import com.exponea.sdk.models.NotificationChannelImportance
import com.exponea.sdk.models.NotificationPayload
import com.exponea.sdk.models.PropertiesList
import com.exponea.sdk.receiver.NotificationsPermissionReceiver
import com.exponea.sdk.repository.PushTokenRepository
import com.exponea.sdk.services.ExponeaPushTrackingActivity
import com.exponea.sdk.services.MessagingUtils
import com.exponea.sdk.telemetry.model.TelemetryEvent
import com.exponea.sdk.util.Logger
import com.exponea.sdk.util.TokenType
import com.exponea.sdk.util.adjustUrl
import com.exponea.sdk.util.getAppVersion
import java.io.File
import java.util.Random
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.max
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Handles data in scope of Push notifications integration (currently FCM and HMS services).
 *
 * !!! Keep behavior in sync with TimeLimitedFcmManagerImpl
 */
internal open class FcmManagerImpl(
    context: Context,
    private val configuration: ExponeaConfiguration,
    private val eventManager: EventManager,
    private val pushTokenRepository: PushTokenRepository,
    internal val trackingConsentManager: TrackingConsentManager
) : FcmManager {

    companion object {
        // Refresh the notification_state event at least once every 30 days, even when the push
        // token has not changed (applies to ON_TOKEN_CHANGE frequency only).
        internal const val NOTIFICATION_STATE_REFRESH_THRESHOLD: Long = 30L * 24 * 60 * 60 * 1000

        // Largest big picture the framework shows (R.dimen.notification_big_picture_max_width/height).
        private const val BIG_PICTURE_MAX_WIDTH_DP = 416f
        private const val BIG_PICTURE_MAX_HEIGHT_DP = 284f

        // No time limits, same as the previous URL.openStream() download (OkHttp defaults to 10 s).
        // Before the SDK is initialized TimeLimitedFcmManagerImpl limits the whole download to 5 s.
        private val pushImageHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(0, TimeUnit.MILLISECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .build()
        }
    }

    private val application = context.applicationContext
    private val requestCodeGenerator: Random = Random()
    private var lastPushNotificationId: Int? = null

    // Ensures that with EVERY_LAUNCH, the SDK emits a single notification_state event per process session.
    private val hasTrackedThisSession = AtomicBoolean(false)

    override fun trackToken(
        token: String?,
        tokenTrackFrequency: ExponeaConfiguration.TokenFrequency?,
        tokenType: TokenType?,
        isTokenCanceled: Boolean,
        forceTrack: Boolean
    ) {
        if (Exponea.isStopped) {
            Logger.e(this, "trackToken - Push token track failed, SDK is stopping")
            return
        }
        val permissionGranted = NotificationsPermissionReceiver.isPermissionGranted(application)
        val currentAppVersion = application.getAppVersion(application)
        val previousToken = pushTokenRepository.get()
        var trackReason = "no change"
        val effectiveFrequency = tokenTrackFrequency ?: configuration.tokenTrackFrequency
        val shouldUpdateToken = run {
            val lastTrackDateInMilliseconds = pushTokenRepository.getLastTrackDateInMilliseconds()

            if (isTokenCanceled) {
                trackReason = "token canceled"
                true
            } else if (forceTrack) {
                trackReason = "force tracked"
                true
            } else if (lastTrackDateInMilliseconds == null) {
                trackReason = "token never tracked"
                true
            } else if (permissionGranted != pushTokenRepository.getLastPermissionFlag()) {
                trackReason = "permission state changed to $permissionGranted"
                true
            } else if (currentAppVersion.isNotEmpty() &&
                currentAppVersion != pushTokenRepository.getLastTrackedAppVersion()
            ) {
                trackReason = "app version changed to $currentAppVersion"
                true
            } else if (configuration.applicationId != pushTokenRepository.getLastTrackedApplicationId()) {
                trackReason = "applicationId changed to ${configuration.applicationId}"
                true
            } else {
                when (effectiveFrequency) {
                    ExponeaConfiguration.TokenFrequency.ON_TOKEN_CHANGE -> {
                        val timeSinceLastTrack = System.currentTimeMillis() - lastTrackDateInMilliseconds
                        val isTokenChanged = token != previousToken

                        when {
                            isTokenChanged -> {
                                trackReason = "token changed"
                                true
                            }
                            timeSinceLastTrack > NOTIFICATION_STATE_REFRESH_THRESHOLD -> {
                                trackReason = "30 days refresh threshold reached"
                                true
                            }
                            else -> false
                        }
                    }
                    ExponeaConfiguration.TokenFrequency.EVERY_LAUNCH -> {
                        if (hasTrackedThisSession.compareAndSet(false, true)) {
                            trackReason = "tracked by frequency $effectiveFrequency"
                            true
                        } else {
                            false
                        }
                    }
                    ExponeaConfiguration.TokenFrequency.DAILY -> {
                        val notTrackedToday = !DateUtils.isToday(lastTrackDateInMilliseconds)
                        if (notTrackedToday) {
                            trackReason = "tracked by frequency $effectiveFrequency"
                        }
                        notTrackedToday
                    }
                }
            }
        }

        if (tokenType != null && shouldUpdateToken) {
            // Always write markers to suppress appId/version re-triggers even when token is null
            if (currentAppVersion.isNotEmpty()) {
                pushTokenRepository.setLastTrackedAppVersion(currentAppVersion)
            }
            pushTokenRepository.setLastTrackedApplicationId(configuration.applicationId)

            if (token != null) {
                pushTokenRepository.setTrackedToken(
                    token,
                    System.currentTimeMillis(),
                    tokenType,
                    permissionGranted
                )

                val validityResult = when {
                    isTokenCanceled -> false
                    permissionGranted -> true
                    else -> false
                }
                val validityMessage = when {
                    isTokenCanceled -> Constants.PushPermissionStatus.INVALIDATED_TOKEN
                    permissionGranted -> Constants.PushPermissionStatus.PERMISSION_GRANTED
                    else -> Constants.PushPermissionStatus.PERMISSION_DENIED
                }

                val properties = PropertiesList(DeviceProperties(application).toHashMap().apply {
                    put("push_notification_token", token)
                    put("platform", tokenType.selfCheckProperty)
                    put("valid", validityResult)
                    put("description", validityMessage)
                })

                eventManager.track(
                    eventType = Constants.EventTypes.pushTokenTrack,
                    properties = properties.properties,
                    type = EventType.PUSH_TOKEN
                )
                // forceTrack bypasses the EVERY_LAUNCH compareAndSet() gate, so we set the flag
                // manually here to prevent a duplicate track on the next non-forced call.
                // Skipped for token cancellation so the following valid token can still be tracked.
                if (!isTokenCanceled) {
                    hasTrackedThisSession.set(true)
                }
                Logger.i(
                    this, "trackToken - notification_state tracked, " +
                            "reason: $trackReason, " +
                            "type: $tokenType, " +
                            "frequency: $effectiveFrequency, " +
                            "token: ${token.take(8)}, " +
                            "previousToken: ${previousToken?.take(8) ?: "null"}, " +
                            "valid: $validityResult, " +
                            "description: $validityMessage"
                )
                return
            }
        }

        Logger.i(
            this, "trackToken - token not tracked, " +
                    "reason: $trackReason, " +
                    "type: $tokenType, " +
                    "frequency: $effectiveFrequency, " +
                    "token: ${token?.take(8) ?: "null"}, " +
                    "previousToken: ${previousToken?.take(8) ?: "null"}"
        )
    }

    override fun handleRemoteMessage(
        messageData: Map<String, String>?,
        manager: NotificationManager,
        showNotification: Boolean,
        timestamp: Double
    ) {
        Logger.d(this, "handleRemoteMessage")
        if (!configuration.automaticPushNotification) {
            Logger.w(this, "Notification delivery not handled," +
                " initialized SDK configuration has 'automaticPushNotification' == false")
            return
        }
        ensureNotificationChannelExistence(manager)
        if (messageData == null) {
            Logger.w(this, "Push notification not handled because of no data")
            return
        }
        val payload = parseNotificationPayload(messageData, timestamp)
        if (payload.deliveredTimestamp == null) {
            // this really should not happen, parsing must find a proper delivery time
            Logger.e(this, "Push notification needs info about time delivery")
            payload.deliveredTimestamp = timestamp
        }
        if (payload.notificationAction.action == ExponeaNotificationActionType.SELFCHECK) {
            Logger.d(this, "Self-check notification received")
            onSelfCheckReceived()
            return
        }
        val notificationChannelImportance = findNotificationChannelImportance(manager)
        if (MessagingUtils.areNotificationsBlockedForTheApp(application, manager, configuration.pushChannelId)) {
            Logger.w(
                this,
                "Notification delivery not handled, notifications for the app are turned off in the settings"
            )
            trackDeliveredPush(
                payload,
                payload.deliveredTimestamp!!,
                Constants.PushNotifShownStatus.NOT_SHOWN,
                notificationChannelImportance
            )
            return
        }
        if (payload.notificationId == lastPushNotificationId) {
            Logger.i(this, "Ignoring push notification with id ${payload.notificationId} that was already received.")
            return
        }
        lastPushNotificationId = payload.notificationId
        if (showNotification && !payload.silent && (payload.title.isNotBlank() || payload.message.isNotBlank())) {
            trackDeliveredPush(
                payload,
                payload.deliveredTimestamp!!,
                Constants.PushNotifShownStatus.SHOWN,
                notificationChannelImportance
            )
            showNotification(manager, payload)
            Exponea.telemetry?.reportEvent(TelemetryEvent.PUSH_NOTIFICATION_SHOWN, hashMapOf(
                "notificationId" to payload.notificationId.toString(),
                "actionId" to (payload.notificationData.getTrackingData()["action_id"]?.toString() ?: ""),
                "campaignId" to (payload.notificationData.getTrackingData()["campaign_id"]?.toString() ?: "")
            ))
        } else {
            trackDeliveredPush(
                payload,
                payload.deliveredTimestamp!!,
                Constants.PushNotifShownStatus.NOT_SHOWN,
                notificationChannelImportance
            )
        }
    }

    override fun findNotificationChannelImportance(): NotificationChannelImportance {
        return findNotificationChannelImportance(
            application.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        )
    }

    private fun findNotificationChannelImportance(manager: NotificationManager): NotificationChannelImportance {
        val notificationChannelImportance = MessagingUtils.getNotificationChannelImportance(
            manager,
            configuration.pushChannelId
        )
        return notificationChannelImportance
    }

    private fun parseNotificationPayload(
        source: Map<String, String>,
        deviceReceivedTimestamp: Double
    ): NotificationPayload {
        val payload = NotificationPayload(HashMap(source))
        val sentTimestamp = payload.notificationData.sentTimestamp
        val deliveredTimestamp = if (sentTimestamp != null && deviceReceivedTimestamp <= sentTimestamp) {
            sentTimestamp + 1
        } else {
            deviceReceivedTimestamp
        }
        payload.deliveredTimestamp = deliveredTimestamp
        return payload
    }

    protected open fun onSelfCheckReceived() {
        Exponea.selfCheckPushReceived()
    }

    protected open fun trackDeliveredPush(
        payload: NotificationPayload,
        deliveredTimestamp: Double,
        shownStatus: Constants.PushNotifShownStatus,
        notificationChannelImportance: NotificationChannelImportance
    ) {
        if (payload.notificationData.hasTrackingConsent) {
            trackingConsentManager.trackDeliveredPush(
                data = payload.notificationData,
                timestamp = deliveredTimestamp,
                mode = TrackingConsentManager.MODE.CONSIDER_CONSENT,
                shownStatus = shownStatus,
                notificationChannelImportance = notificationChannelImportance
            )
        } else {
            Logger.i(this, "Event for delivered notification is not tracked because consent is not given")
        }
        Exponea.notifyCallbacksForNotificationDelivery(payload)
        Exponea.telemetry?.reportEvent(TelemetryEvent.PUSH_NOTIFICATION_DELIVERED, hashMapOf(
            "notificationId" to payload.notificationId.toString(),
            "actionId" to (payload.notificationData.getTrackingData()["action_id"]?.toString() ?: ""),
            "campaignId" to (payload.notificationData.getTrackingData()["campaign_id"]?.toString() ?: "")
        ))
    }

    override fun showNotification(manager: NotificationManager, payload: NotificationPayload) {
        Logger.d(this, "showNotification")
        ensureNotificationChannelExistence(manager)
        val notification = NotificationCompat.Builder(application, configuration.pushChannelId)
            .setContentText(payload.message)
            .setContentTitle(payload.title)
            .setChannelId(configuration.pushChannelId)
            .setSmallIcon(getPushIconRes())
            .setStyle(NotificationCompat.BigTextStyle().bigText(payload.message))
        configuration.pushAccentColor?.let { notification.color = it }

        handlePayloadImage(notification, payload)
        handlePayloadSound(manager, notification, payload)
        handlePayloadButtons(notification, payload)
        handlePayloadNotificationAction(notification, payload)

        manager.notify(payload.notificationId, notification.build())
    }

    internal fun ensureNotificationChannelExistence(manager: NotificationManager) {
        // Configure the notification channel for push notifications on API 26+
        // This configuration runs only once.
        if (!MessagingUtils.doesChannelExists(manager, configuration.pushChannelId)) {
            createNotificationChannel(manager)
        }
    }

    private fun createNotificationChannel(manager: NotificationManager) {
        // Create the NotificationChannel, but only on API 26+ because
        // the NotificationChannel class is new and not in the support library
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val name = configuration.pushChannelName
            val description = configuration.pushChannelDescription
            val importance = configuration.pushNotificationImportance
            val channel = NotificationChannel(configuration.pushChannelId, name, importance)

            channel.description = description
            channel.setShowBadge(true)
            // Remove the default notification sound as it can be customized via payload and we
            // can't change it after setting it
            channel.setSound(null, null)
            // Register the channel with the system; you can't change the importance
            // or other notification behaviors after this
            manager.createNotificationChannel(channel)
        }
    }

    private fun handlePayloadImage(
        notification: NotificationCompat.Builder,
        messageData: NotificationPayload
    ) {
        // Load the image in the payload and add as a big picture in the notification
        if (messageData.image != null) {
            val bigImageBitmap = getBitmapFromUrl(messageData.image)
            // verify if the image was successfully loaded
            if (bigImageBitmap != null) {
                notification.setStyle(NotificationCompat.BigPictureStyle().bigPicture(bigImageBitmap))
            }
        }
    }

    private fun getPushIconRes(): Int {
        // If push icon was not provided in the configuration, default one will be used
        var smallIconRes = configuration.pushIcon ?: android.R.drawable.ic_dialog_info

        try {
            application.resources.getResourceName(smallIconRes)
        } catch (_: Resources.NotFoundException) {
            Logger.e(this, "Invalid icon resource: $smallIconRes")
            smallIconRes = android.R.drawable.ic_dialog_info
        }
        return smallIconRes
    }

    private fun handlePayloadSound(
        manager: NotificationManager,
        notification: NotificationCompat.Builder,
        messageData: NotificationPayload
    ) {
        // set the uri for the default sound
        var soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        if (messageData.sound != null) {
            val soundFileName: String = if (File(messageData.sound).extension.isEmpty()) {
                messageData.sound
            } else {
                File(messageData.sound).nameWithoutExtension
            }
            // if the raw file exists, use it as custom sound
            if (application.resources.getIdentifier(soundFileName, "raw", application.packageName) != 0) {
                soundUri = """android.resource://${application.packageName}/raw/$soundFileName""".toUri()
            }
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            // on older versions of Android, we can set sound directly on the notification
            Logger.d(this, "Setting notification sound directly on notification since device is pre-Oreo")
            notification.setSound(soundUri)
        } else {
            // Since sounds should be set on a channel on newer OS and we want to
            // change them per notification, we have to play sound manually
            // We only play sound if the notification should be displayed
            var shouldPlaySound = true

            // if DnD is on
            if (manager.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL) {
                Logger.d(this, "Won't play notification sound, DnD mode is on")
                shouldPlaySound = false
            }
            // if application is not allowed to show notifications
            if (!manager.areNotificationsEnabled()) {
                Logger.d(this, "Won't play notification sound, notifications are not allowed")
                shouldPlaySound = false
            }
            // if the notification channel is blocked/deleted
            val channel = MessagingUtils.getNotificationChannel(manager, configuration.pushChannelId)
            if (channel == null) {
                Logger.d(this, "Won't play notification sound, channel not found.")
                shouldPlaySound = false
            } else if (channel.importance <= NotificationManager.IMPORTANCE_LOW) {
                Logger.d(this, "Won't play notification sound, channel has low importance.")
                shouldPlaySound = false
            }

            if (shouldPlaySound) {
                try {
                    playNotificationSound(soundUri)
                } catch (e: Throwable) {
                    Logger.e(this, "Failed to play notification sound", e)
                    // playing fallback - default one
                    playNotificationSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION))
                }
            }
        }
    }

    private fun playNotificationSound(soundUri: Uri?) {
        RingtoneManager.getRingtone(application, soundUri)?.play()
    }

    private fun handlePayloadButtons(
        notification: NotificationCompat.Builder,
        payload: NotificationPayload
    ) {
        if (payload.buttons != null) {
            // if we have a button payload, verify each button action
            for (button in payload.buttons) {
                val info = NotificationAction(
                    NotificationAction.ACTION_TYPE_BUTTON,
                    button.title,
                    button.url.adjustUrl()
                )
                val pi = generateActionPendingIntent(payload, button.action, info, requestCodeGenerator.nextInt())
                notification.addAction(0, button.title, pi)
            }
        }
    }

    private fun handlePayloadNotificationAction(
        notification: NotificationCompat.Builder,
        payload: NotificationPayload
    ) {
        // handle the notification body click action
        payload.notificationAction.let {
            val info = NotificationAction(NotificationAction.ACTION_TYPE_NOTIFICATION, it.title, it.url.adjustUrl())
            val pi = generateActionPendingIntent(payload, it.action, info, requestCodeGenerator.nextInt())
            notification.setContentIntent(pi)
        }
    }

    private fun getPushReceiverIntent(payload: NotificationPayload): Intent {
        return ExponeaPushTrackingActivity.getClickIntent(
            application,
            payload.notificationId,
            payload.notificationData,
            payload.rawData,
            payload.deliveredTimestamp
        )
    }

    private fun generateActionPendingIntent(
        payload: NotificationPayload,
        action: ExponeaNotificationActionType?,
        actionInfo: NotificationAction,
        requestCode: Int
    ): PendingIntent? {
        val trackingIntent = getPushReceiverIntent(payload)
        trackingIntent.putExtra(ExponeaExtras.EXTRA_ACTION_INFO, actionInfo)

        return when (action) {
            ExponeaNotificationActionType.BROWSER -> {
                trackingIntent.action = ExponeaExtras.ACTION_URL_CLICKED
                getUrlIntent(requestCode, trackingIntent, actionInfo.url)
            }
            ExponeaNotificationActionType.DEEPLINK -> {
                trackingIntent.action = ExponeaExtras.ACTION_DEEPLINK_CLICKED
                getUrlIntent(requestCode, trackingIntent, actionInfo.url)
            }
            // NotificationPayload.Actions.APP
            else -> {
                trackingIntent.action = ExponeaExtras.ACTION_CLICKED
                getAppIntent(requestCode, trackingIntent)
            }
        }
    }

    private fun getAppIntent(
        requestCode: Int,
        trackingIntent: Intent
    ): PendingIntent? {
        if (MessagingUtils.multiPendingIntentsAllowed()) {
            val launchIntent = MessagingUtils.getIntentAppOpen(application)
            return PendingIntent.getActivities(
                application,
                requestCode,
                arrayOf(launchIntent, trackingIntent),
                MessagingUtils.getPendingIntentFlags()
            )
        }
        // for older SDKs, launch intent will be started directly from the tracking activity
        return PendingIntent.getActivity(
            application,
            requestCode,
            trackingIntent,
            MessagingUtils.getPendingIntentFlags()
        )
    }

    private fun getUrlIntent(
        requestCode: Int,
        trackingIntent: Intent,
        url: String?
    ): PendingIntent {
        if (MessagingUtils.multiPendingIntentsAllowed()) {
            val urlIntent = Intent(Intent.ACTION_VIEW)
            urlIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            if (!url.isNullOrEmpty()) urlIntent.data = url.toUri()
            return PendingIntent.getActivities(
                application,
                requestCode,
                arrayOf(urlIntent, trackingIntent),
                MessagingUtils.getPendingIntentFlags()
            )
        }
        // for older SDKs, web and deeplink intent will be started directly from the tracking activity
        return PendingIntent.getActivity(
            application,
            requestCode,
            trackingIntent,
            MessagingUtils.getPendingIntentFlags()
        )
    }

    protected open fun getBitmapFromUrl(url: String): Bitmap? {
        var bmp: Bitmap? = null
        // Worker thread keeps the network call off the caller thread, which may be the main thread.
        thread {
            bmp = try {
                downloadImage(url)?.let { decodeForBigPicture(it) }
            } catch (e: Throwable) {
                // Includes OutOfMemoryError: a push image must never crash the host app,
                // the notification is shown without it.
                Logger.e(this, "Push notification image could not be loaded", e)
                null
            }
        }.join()
        return bmp
    }

    private fun downloadImage(url: String): ByteArray? {
        pushImageHttpClient.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (!response.isSuccessful) {
                Logger.w(this, "Push notification image download failed with HTTP ${response.code}")
                return null
            }
            return response.body?.bytes()
        }
    }

    /**
     * Decodes the image with the largest power-of-two sampling that still keeps it at least as large as
     * the notification big picture, so a large image is never decoded in full resolution.
     * The framework scales the bitmap to the exact big picture size afterwards.
     */
    private fun decodeForBigPicture(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            Logger.w(this, "Push notification image has unsupported format")
            return null
        }
        val density = application.resources.displayMetrics.density
        val overFit = max(
            bounds.outWidth / (BIG_PICTURE_MAX_WIDTH_DP * density),
            bounds.outHeight / (BIG_PICTURE_MAX_HEIGHT_DP * density)
        )
        var sampleSize = 1
        while (sampleSize * 2 <= overFit) {
            sampleSize *= 2
        }
        val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }
}
