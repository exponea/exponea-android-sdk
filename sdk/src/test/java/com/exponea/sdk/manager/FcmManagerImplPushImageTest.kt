package com.exponea.sdk.manager

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.test.core.app.ApplicationProvider
import com.exponea.sdk.models.ExponeaConfiguration
import com.exponea.sdk.receiver.NotificationsPermissionReceiver
import com.exponea.sdk.repository.PushTokenRepository
import com.exponea.sdk.repository.PushTokenRepositoryProvider
import com.exponea.sdk.testutil.ExponeaMockServer
import com.exponea.sdk.testutil.data.NotificationTestPayloads
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockkClass
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.spyk
import io.mockk.unmockkStatic
import java.io.ByteArrayOutputStream
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.hamcrest.MatcherAssert.assertThat
import org.hamcrest.Matchers.closeTo
import org.hamcrest.Matchers.empty
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.greaterThanOrEqualTo
import org.hamcrest.Matchers.lessThan
import org.hamcrest.Matchers.notNullValue
import org.hamcrest.Matchers.nullValue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode

/**
 * Push big-picture image loading: the image must be downsampled to the notification size, and a failed
 * download or decoding (e.g. OutOfMemoryError) must never crash the host app or drop the notification.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class FcmManagerImplPushImageTest {
    private lateinit var context: Context
    private lateinit var manager: FcmManager
    private lateinit var notificationManager: NotificationManager
    private lateinit var pushTokenRepository: PushTokenRepository
    private lateinit var server: MockWebServer
    private val notificationSlot = slot<Notification>()
    private var decodedBitmap: Bitmap? = null

    @Before
    fun setUp() {
        server = ExponeaMockServer.createServer()
        mockkObject(NotificationsPermissionReceiver)
        every { NotificationsPermissionReceiver.isPermissionGranted(any()) } returns true
        context = ApplicationProvider.getApplicationContext()
        val eventManager = mockkClass(EventManagerImpl::class)
        every { eventManager.track(any(), any(), any(), any(), any()) } just Runs
        val trackingConsentManager = mockkClass(TrackingConsentManagerImpl::class)
        every {
            trackingConsentManager.trackDeliveredPush(any(), any(), any(), any(), any())
        } just Runs
        pushTokenRepository = spyk(PushTokenRepositoryProvider.get(context))
        notificationManager = spyk(context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
        every { notificationManager.notify(any(), capture(notificationSlot)) } just Runs
        // Spy only to see the bitmap the SDK decoded. The notification itself can't tell: the framework
        // scales the big picture down again while building it, after the full-size bitmap was allocated.
        val spy = spyk(
            FcmManagerImpl(context, ExponeaConfiguration(), eventManager, pushTokenRepository, trackingConsentManager),
            recordPrivateCalls = true
        )
        every { spy["getBitmapFromUrl"](any<String>()) } answers {
            (callOriginal() as Bitmap?).also { decodedBitmap = it }
        }
        manager = spy
    }

    @After
    fun tearDown() {
        server.shutdown()
        pushTokenRepository.clear()
    }

    private fun pngBytes(width: Int, height: Int): ByteArray {
        val out = ByteArrayOutputStream()
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, out)
        return out.toByteArray()
    }

    private fun showPushWithImage() {
        val payload = HashMap(NotificationTestPayloads.PRODUCTION_NOTIFICATION)
        payload["image"] = server.url("/images/notification.png").toString()
        manager.handleRemoteMessage(payload, notificationManager, true)
    }

    private fun shownBigPicture(): Bitmap? {
        assertThat("Notification has to be shown", notificationSlot.isCaptured, equalTo(true))
        return shadowOf(notificationSlot.captured).bigPicture
    }

    // Notification big picture limits of the framework (R.dimen.notification_big_picture_max_width/height)
    private fun dp(value: Int): Float = value * context.resources.displayMetrics.density

    @Test
    fun `should decode large push image downsampled to notification size`() {
        val png = pngBytes(4000, 3000)
        val source = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(png, 0, png.size, source)
        assertThat(source.outWidth, equalTo(4000))
        assertThat(source.outHeight, equalTo(3000))
        server.enqueue(MockResponse().setBody(Buffer().write(png)))

        showPushWithImage()

        assertThat(shownBigPicture(), notNullValue())
        assertThat(decodedBitmap, notNullValue())
        val bitmap = decodedBitmap!!
        // the framework scales the picture to fit 416x284 dp; the decoded bitmap must not be more than
        // 2x larger than that (power-of-two sampling) and never smaller (no visible quality loss)
        val overFit = maxOf(bitmap.width / dp(416), bitmap.height / dp(284))
        assertThat("Decoded ${bitmap.width}x${bitmap.height} from 4000x3000", overFit, greaterThanOrEqualTo(1f))
        assertThat("Decoded ${bitmap.width}x${bitmap.height} from 4000x3000", overFit, lessThan(2f))
        assertThat("Aspect ratio is kept", bitmap.width.toDouble() / bitmap.height, closeTo(4000.0 / 3000, 0.02))
    }

    @Test
    fun `should keep small push image in original size`() {
        server.enqueue(MockResponse().setBody(Buffer().write(pngBytes(200, 100))))

        showPushWithImage()

        assertThat(shownBigPicture(), notNullValue())
        assertThat(decodedBitmap, notNullValue())
        val bitmap = decodedBitmap!!
        assertThat(bitmap.width, equalTo(200))
        assertThat(bitmap.height, equalTo(100))
    }

    @Test
    fun `should show notification without image when image download fails`() {
        // A valid image body, so only the HTTP status check keeps it out of the notification
        server.enqueue(MockResponse().setResponseCode(404).setBody(Buffer().write(pngBytes(200, 100))))

        showPushWithImage()

        assertThat(shownBigPicture(), nullValue())
    }

    @Test
    fun `should show notification without image when response is not an image`() {
        server.enqueue(MockResponse().setBody("<html><body>Not found</body></html>"))

        showPushWithImage()

        assertThat(shownBigPicture(), nullValue())
    }

    @Test
    fun `should not crash host app when decoding push image runs out of memory`() {
        server.enqueue(MockResponse().setBody(Buffer().write(pngBytes(200, 100))))
        val uncaught = mutableListOf<Throwable>()
        val originalHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught.add(e) }
        mockkStatic(BitmapFactory::class)
        every { BitmapFactory.decodeStream(any()) } throws OutOfMemoryError("test")
        every { BitmapFactory.decodeStream(any(), any(), any()) } throws OutOfMemoryError("test")
        every { BitmapFactory.decodeByteArray(any(), any(), any()) } throws OutOfMemoryError("test")
        every { BitmapFactory.decodeByteArray(any(), any(), any(), any()) } throws OutOfMemoryError("test")
        try {
            showPushWithImage()
        } finally {
            unmockkStatic(BitmapFactory::class)
            Thread.setDefaultUncaughtExceptionHandler(originalHandler)
        }

        assertThat(shownBigPicture(), nullValue())
        assertThat("Decoding failure escaped to the host app", uncaught, empty())
    }
}
