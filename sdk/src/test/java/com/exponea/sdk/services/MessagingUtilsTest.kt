package com.exponea.sdk.services

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import com.exponea.sdk.models.NotificationChannelImportance
import org.hamcrest.CoreMatchers.equalTo
import org.hamcrest.CoreMatchers.nullValue
import org.hamcrest.MatcherAssert.assertThat
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
internal class MessagingUtilsTest {

    private val channelId = "test_channel"
    private lateinit var notificationManager: NotificationManager

    @Before
    fun before() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.N_MR1])
    fun `should return unknown importance below API 26`() {
        assertThat(
            MessagingUtils.getNotificationChannelImportance(notificationManager, channelId),
            equalTo(NotificationChannelImportance.UNKNOWN)
        )
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.O])
    fun `should return unknown importance for missing channel`() {
        assertThat(
            MessagingUtils.getNotificationChannelImportance(notificationManager, channelId),
            equalTo(NotificationChannelImportance.UNKNOWN)
        )
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.O])
    fun `should return channel importance for existing channel`() {
        notificationManager.createNotificationChannel(
            NotificationChannel(channelId, "Test", NotificationManager.IMPORTANCE_HIGH)
        )
        assertThat(
            MessagingUtils.getNotificationChannelImportance(notificationManager, channelId),
            equalTo(NotificationChannelImportance.HIGH)
        )
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.N_MR1])
    fun `should not find channel below API 26`() {
        assertThat(MessagingUtils.getNotificationChannel(notificationManager, channelId), nullValue())
        assertThat(MessagingUtils.doesChannelExists(notificationManager, channelId), equalTo(false))
    }
}
