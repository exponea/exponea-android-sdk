package com.exponea.sdk

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.widget.ImageView
import androidx.test.core.app.ApplicationProvider
import com.exponea.sdk.models.HtmlActionType
import com.exponea.sdk.repository.DrawableCache
import com.exponea.sdk.repository.DrawableCacheImpl
import com.exponea.sdk.repository.FontCache
import com.exponea.sdk.repository.FontCacheImpl
import com.exponea.sdk.repository.HtmlNormalizedCacheImpl
import com.exponea.sdk.testutil.TEST_FONT_URL
import com.exponea.sdk.testutil.TEST_IMAGE_URL
import com.exponea.sdk.testutil.waitForIt
import com.exponea.sdk.util.HtmlNormalizer
import com.exponea.sdk.util.HtmlNormalizer.HtmlNormalizerConfig
import com.exponea.sdk.util.LocalResourceUrlMapper
import com.exponea.sdk.util.runOnBackgroundThread
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.hamcrest.CoreMatchers.equalTo
import org.hamcrest.MatcherAssert.assertThat
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
internal class HtmlNormalizerTests {

    private lateinit var context: Context
    private lateinit var server: MockWebServer

    private val pathToImage = "/path/to/test_image.png"
    private val pathToFont = "/path/to/test_font.ttf"

    @Before
    fun before() {
        context = ApplicationProvider.getApplicationContext()
        server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    return when (request.requestUrl?.encodedPath) {
                        pathToImage -> {
                            MockResponse()
                                .setResponseCode(200)
                                .setHeader("Content-Type", "image/png")
                                .setBody("mock-image-response")
                        }
                        pathToFont -> {
                            MockResponse()
                                .setResponseCode(200)
                                .setHeader("Content-Type", "font/ttf")
                                .setBody("mock-font-response")
                        }
                        else -> {
                            MockResponse()
                                .setResponseCode(404)
                        }
                    }
                }
            }
        }
        server.start()
        File(context.filesDir, DrawableCacheImpl.DIRECTORY).deleteRecursively()
        File(context.filesDir, HtmlNormalizedCacheImpl.DIRECTORY).deleteRecursively()
    }

    @After
    fun tearDown() {
        server.shutdown()
        File(context.filesDir, DrawableCacheImpl.DIRECTORY).deleteRecursively()
        File(context.filesDir, HtmlNormalizedCacheImpl.DIRECTORY).deleteRecursively()
    }

    private fun getHtmlNormalizer(
        originalHtml: String,
        imageCache: DrawableCache = mock(),
        fontCache: FontCache = mock()
    ) = HtmlNormalizer(imageCache, fontCache, originalHtml)

    private fun assertContainsLocalImage(html: String, originalUrl: String) {
        assertTrue(html.contains(LocalResourceUrlMapper.imageUrl(originalUrl)))
        assertFalse(html.contains("data:image/png;base64"))
    }

    private fun assertContainsLocalFont(html: String, originalUrl: String) {
        assertTrue(html.contains(LocalResourceUrlMapper.fontUrl(originalUrl)))
        assertFalse(html.contains("data:application/font"))
    }

    @Test
    fun `collectResourceUrls finds every resource form supported by normalization`() {
        val imageUrl = server.url(pathToImage).toString()
        val srcsetUrl = "$imageUrl?variant=2"
        val fontUrl = server.url(pathToFont).toString()
        val localImageUrl = LocalResourceUrlMapper.imageUrl("https://example.com/already-local.png")
        val rawHtml = """
            <html><head><style>
                @font-face { src: url('$fontUrl'); }
                .hero { background-image: url('$imageUrl'); }
            </style></head><body>
                <img src="$imageUrl" srcset="$srcsetUrl 2x, $localImageUrl 3x">
                <picture><source srcset="$srcsetUrl 1x"></picture>
                <div style="background: url('$imageUrl'); src: url('$fontUrl')"></div>
            </body></html>
        """.trimIndent()

        val resources = getHtmlNormalizer(rawHtml).collectResourceUrls()

        assertEquals(setOf(imageUrl, srcsetUrl), resources.images)
        assertEquals(setOf(fontUrl), resources.fonts)
    }

    @Test
    fun `collectResourceUrls skips elements removed by normalization`() {
        val imageUrl = server.url(pathToImage).toString()
        val rawHtml = """
            <html><head>
                <title><img src="https://example.com/title.png"></title>
                <link rel="icon" style="background: url('https://example.com/link.png')">
                <meta name="description" style="background: url('https://example.com/meta.png')">
                <meta name="viewport" content="width=device-width">
            </head><body>
                <script><img src="https://example.com/script.png"></script>
                <iframe style="background: url('https://example.com/iframe.png')"></iframe>
                <img src="$imageUrl">
            </body></html>
        """.trimIndent()

        val resources = getHtmlNormalizer(rawHtml).collectResourceUrls()

        assertThat(resources.images, equalTo(setOf(imageUrl)))
    }

    @Test
    fun `collectImages does not report srcset urls`() {
        val imageUrl = server.url(pathToImage).toString()
        val srcsetUrl = "$imageUrl?variant=2"
        val rawHtml = """
            <html><body>
                <img src="$imageUrl" srcset="$srcsetUrl 2x">
                <picture><source srcset="$srcsetUrl 1x"></picture>
            </body></html>
        """.trimIndent()

        assertThat(getHtmlNormalizer(rawHtml).collectImages().toSet(), equalTo(setOf(imageUrl)))
    }

    @Test
    fun test_closeButtonSingleAction() {
        val rawHtml = "<html><body>" +
                "<div data-actiontype='close'>Close</div>" +
                "<div data-link='https://example.com/1'>Action 1</div>" +
                "</body></html>"
        val result = getHtmlNormalizer(rawHtml).normalize()
        assertNotNull(result.actions.find { it.actionType == HtmlActionType.CLOSE })
        assertEquals(2, result.actions.size)
    }

    @Test
    fun test_closeButtonMultipleAction() {
        val rawHtml = "<html><body>" +
                "<div data-actiontype='close'>Close</div>" +
                "<div data-link='https://example.com/1'>Action 1</div>" +
                "<div data-link='https://example.com/2'>Action 2</div>" +
                "</body></html>"
        val result = getHtmlNormalizer(rawHtml).normalize()
        assertNotNull(result.actions.find { it.actionType == HtmlActionType.CLOSE })
        assertEquals(3, result.actions.size)
    }

    @Test
    fun test_datalinkAnchorAction_SameAction() {
        val rawHtml = "<html><body>" +
            "<div data-link='https://example.com/1'>Action 1</div>" +
            "<a href='https://example.com/1'>Action 2</a>" +
            "</body></html>"
        val result = getHtmlNormalizer(rawHtml).normalize(config = HtmlNormalizerConfig(
            makeResourcesOffline = false, ensureCloseButton = false
        ))
        assertNull(result.actions.find { it.actionType == HtmlActionType.CLOSE })
        assertEquals(1, result.actions.size)
    }

    @Test
    fun test_datalinkAnchorAction_MultipleActions() {
        val rawHtml = "<html><body>" +
            "<div data-link='https://example.com/1'>Action 1</div>" +
            "<a href='https://example.com/2'>Action 2</a>" +
            "</body></html>"
        val result = getHtmlNormalizer(rawHtml).normalize(config = HtmlNormalizerConfig(
            makeResourcesOffline = false, ensureCloseButton = false
        ))
        assertNull(result.actions.find { it.actionType == HtmlActionType.CLOSE })
        assertEquals(2, result.actions.size)
    }

    @Test
    fun test_anchorActionWithTargetRemoved() {
        val rawHtml = "<html><body>" +
            "<a href='https://example.com/1' target='_self'>Action 2</a>" +
            "</body></html>"
        val result = getHtmlNormalizer(rawHtml).normalize(config = HtmlNormalizerConfig(
            makeResourcesOffline = false, ensureCloseButton = false
        ))
        assertNull(result.actions.find { it.actionType == HtmlActionType.CLOSE })
        assertEquals(1, result.actions.size)
        assertFalse { result.html!!.contains("target") }
    }

    @Test
    fun test_closeButtonNoAction() {
        val rawHtml = "<html><body>" +
            "<div data-actiontype='close'>Close</div>" +
            "</body></html>"
        val result = getHtmlNormalizer(rawHtml).normalize()
        assertNotNull(result.actions.find { it.actionType == HtmlActionType.CLOSE })
        assertEquals(1, result.actions.size)
    }

    @Test
    fun test_NoCloseButtonSingleAction() {
        val rawHtml = "<html><body>" +
                "<div data-link='https://example.com/1'>Action 1</div>" +
                "</body></html>"
        val result = getHtmlNormalizer(rawHtml).normalize()
        assertNotNull(result.actions.find { it.actionType == HtmlActionType.CLOSE }) // default close
        assertEquals(2, result.actions.size)
    }

    @Test
    fun test_NoCloseButtonMultipleAction() {
        val rawHtml = "<html><body>" +
                "<div data-link='https://example.com/1'>Action 1</div>" +
                "<div data-link='https://example.com/2'>Action 2</div>" +
                "</body></html>"
        val result = getHtmlNormalizer(rawHtml).normalize()
        assertNotNull(result.actions.find { it.actionType == HtmlActionType.CLOSE }) // default close
        assertEquals(3, result.actions.size)
    }

    @Test
    fun test_NoCloseButtonNoAction() {
        val rawHtml = "<html><body>" +
                "<div>Hello world</div>" +
                "</body></html>"
        val result = getHtmlNormalizer(rawHtml).normalize()
        assertNotNull(result.actions.find { it.actionType == HtmlActionType.CLOSE }) // default close
        assertEquals(1, result.actions.size)
    }

    @Test
    fun test_RemoveJavascript() {
        val rawHtml = "<html><body>" +
                "<div data-actiontype='close'>Close</div>" +
                "<div data-link='https://example.com/1'>Action 1</div>" +
                "<div data-link='https://example.com/2'>Action 2</div>" +
                "<script>alert('hello')</script>" +
                "</body></html>"
        val result = getHtmlNormalizer(rawHtml).normalize()
        assertFalse(result.html!!.contains("script"))
    }

    @Test
    fun test_RemoveLink() {
        val rawHtml = "<html>" +
                "<head>" +
                "<link rel='stylesheet' href='styles.css'>" +
                "</head>" +
                "<body>" +
                "<div data-actiontype='close' onclick='alert('hello')'>Close</div>" +
                "<div data-link='https://example.com/1'>Action 1</div>" +
                "<div data-link='https://example.com/2'>Action 2</div>" +
                "</body></html>"
        val result = getHtmlNormalizer(rawHtml).normalize()
        assertFalse(result.html!!.contains("<link"))
        assertFalse(result.html!!.contains("styles.css"))
    }

    /**
     * Represents test, that any of HTML JS events are remove
     * https://www.w3schools.com/tags/ref_eventattributes.asp
     */
    @Test
    fun test_RemoveInlineJavascript() {
        val rawHtml = "<html><body>" +
                "<div data-actiontype='close' onclick='alert('hello')'>Close</div>" +
                "<div data-link='https://example.com/1'>Action 1</div>" +
                "<div data-link='https://example.com/2'>Action 2</div>" +
                "</body></html>"
        val result = getHtmlNormalizer(rawHtml).normalize()
        assertFalse(result.html!!.contains("onclick"))
    }

    @Test
    fun test_RemoveTitle() {
        val rawHtml = "<html>" +
                "<head><title>Should be removed</title></head>" +
                "<body>" +
                "<div data-actiontype='close' onclick='alert('hello')'>Close</div>" +
                "<div data-link='https://example.com/1'>Action 1</div>" +
                "<div data-link='https://example.com/2'>Action 2</div>" +
                "</body></html>"
        val result = getHtmlNormalizer(rawHtml).normalize()
        assertFalse(result.html!!.contains("title"))
        assertFalse(result.html!!.contains("Should be removed"))
    }

    @Test
    fun test_RemoveMeta() {
        val rawHtml = "<html>" +
                "<head>" +
                "<meta name='keywords' content='HTML, CSS, JavaScript'>" +
                "<meta name='author' content='John Doe'>" +
                "</head>" +
                "<body>" +
                "<div data-actiontype='close' onclick='alert('hello')'>Close</div>" +
                "<div data-link='https://example.com/1'>Action 1</div>" +
                "<div data-link='https://example.com/2'>Action 2</div>" +
                "</body></html>"
        val result = getHtmlNormalizer(rawHtml).normalize()
        assertFalse(result.html!!.contains("meta"))
        assertFalse(result.html!!.contains("HTML, CSS, JavaScript"))
        assertFalse(result.html!!.contains("John Doe"))
    }

    @Test
    fun test_RemoveMeta_exceptViewport() {
        val rawHtml = "<html>" +
                "<head>" +
                "<meta name='keywords' content='HTML, CSS, JavaScript'>" +
                "<meta name='author' content='John Doe'>" +
                "<meta name='viewport' content='width=device-width, initial-scale=1' />" +
                "</head>" +
                "<body>" +
                "<div data-actiontype='close' onclick='alert('hello')'>Close</div>" +
                "<div data-link='https://example.com/1'>Action 1</div>" +
                "<div data-link='https://example.com/2'>Action 2</div>" +
                "</body></html>"
        val result = getHtmlNormalizer(rawHtml).normalize()
        assertTrue(result.html!!.contains("meta"))
        assertTrue(result.html!!.contains("viewport"))
        assertFalse(result.html!!.contains("keywords"))
        assertFalse(result.html!!.contains("author"))
        assertFalse(result.html!!.contains("HTML, CSS, JavaScript"))
        assertFalse(result.html!!.contains("John Doe"))
    }

    @Test
    fun test_KeepNormalHref() {
        val rawHtml = "<html>" +
            "<head>" +
            "<base href=\"https://example/hreftoremove\" target=\"_blank\">" +
            "<meta name='keywords' content='HTML, CSS, JavaScript'>" +
            "<meta name='author' content='John Doe'>" +
            "<link rel='stylesheet' href='https://example/hreftoremove'>" +
            "</head>" +
            "<body>" +
            "<div href='https://example/hreftoremove'>Unexpected href location</div>" +
            "<map name=\"workmap\">\n" +
            "<area shape=\"rect\" coords=\"34,44,270,350\" alt=\"Computer\" href=\"https://example/hreftoremove\">\n" +
            "</map>" +
            "<a href='https://example.com/anchor'>Valid anchor link</a>" +
            "<div data-actiontype='close' onclick='alert('hello')'>Close</div>" +
            "<div data-link='https://example.com/1'>Action 1</div>" +
            "<div data-link='https://example.com/2'>Action 2</div>" +
            "</body></html>"
        val result = getHtmlNormalizer(rawHtml).normalize()
        assertNotNull(result.actions.find { it.actionType == HtmlActionType.CLOSE })
        assertEquals(4, result.actions.size)
    }

    @Test
    fun test_KeepDataLinkHref() {
        val rawHtml = "<html>" +
            "<head>" +
            "<base href=\"https://example/hreftoremove\" target=\"_blank\">" +
            "<meta name='keywords' content='HTML, CSS, JavaScript'>" +
            "<meta name='author' content='John Doe'>" +
            "<link rel='stylesheet' href='https://example/hreftoremove'>" +
            "</head>" +
            "<body>" +
            "<div href='https://example/hreftoremove'>Unexpected href location</div>" +
            "<map name=\"workmap\">\n" +
            "<area shape=\"rect\" coords=\"34,44,270,350\" alt=\"Computer\" href=\"https://example/hreftoremove\">\n" +
            "</map>" +
            "<a href='https://example.com/anchor' data-link='https://example.com/anchor'>Valid anchor link</a>" +
            "<div data-actiontype='close' onclick='alert('hello')'>Close</div>" +
            "<div data-link='https://example.com/1'>Action 1</div>" +
            "<div data-link='https://example.com/2'>Action 2</div>" +
            "</body></html>"
        val result = getHtmlNormalizer(rawHtml).normalize()
        assertNotNull(result.actions.find { it.actionType == HtmlActionType.CLOSE })
        assertEquals(4, result.actions.size)
    }

    @Test
    fun test_KeepDataLinkHref_DataLinkIsPrior() {
        val rawHtml = "<html>" +
            "<head>" +
            "<base href=\"https://example/hreftoremove\" target=\"_blank\">" +
            "<meta name='keywords' content='HTML, CSS, JavaScript'>" +
            "<meta name='author' content='John Doe'>" +
            "<link rel='stylesheet' href='https://example/hreftoremove'>" +
            "</head>" +
            "<body>" +
            "<div href='https://example/hreftoremove'>Unexpected href location</div>" +
            "<map name=\"workmap\">\n" +
            "<area shape=\"rect\" coords=\"34,44,270,350\" alt=\"Computer\" href=\"https://example/hreftoremove\">\n" +
            "</map>" +
            "<a href='https://example.com/anchor' data-link='https://example.com/anchor2'>Valid anchor link</a>" +
            "<div data-actiontype='close' onclick='alert('hello')'>Close</div>" +
            "<div data-link='https://example.com/1'>Action 1</div>" +
            "<div data-link='https://example.com/2'>Action 2</div>" +
            "</body></html>"
        val result = getHtmlNormalizer(rawHtml).normalize()
        assertNotNull(result.actions.find { it.actionType == HtmlActionType.CLOSE })
        assertEquals(4, result.actions.size)
        assertTrue { result.actions.any { it.actionUrl == "https://example.com/anchor2" } }
        assertTrue { result.actions.none { it.actionUrl == "https://example.com/anchor" } }
    }

    @Test
    fun test_OfflineImage() {
        val imageUrl = server.url(pathToImage).toString()
        val rawHtml = "<html>" +
                "<body>" +
                "<img src='$imageUrl'>" +
                "<div data-actiontype='close' onclick='alert('hello')'>Close</div>" +
                "<div data-link='https://example.com/1'>Action 1</div>" +
                "<div data-link='https://example.com/2'>Action 2</div>" +
                "</body></html>"
        val bitmapCache = DrawableCacheImpl(context)
        waitForIt { bitmapCache.preload(listOf(imageUrl)) { it() } }
        val result = getHtmlNormalizer(rawHtml, bitmapCache).normalize()
        assertTrue { result.valid }
        assertFalse(result.html!!.contains("test_image"))
        assertContainsLocalImage(result.html!!, imageUrl)
    }

    @Test
    fun test_InvalidImage() {
        val missingImageUrl = server.url("/image_that_not_exists.jpg").toString()
        val rawHtml = "<html>" +
                "<body>" +
                "<img src='$missingImageUrl'>" +
                "<div data-actiontype='close' onclick='alert('hello')'>Close</div>" +
                "<div data-link='https://example.com/1'>Action 1</div>" +
                "<div data-link='https://example.com/2'>Action 2</div>" +
                "</body></html>"
        val bitmapCache = DrawableCacheImpl(context)
        val result = getHtmlNormalizer(rawHtml, bitmapCache).normalize()
        assertFalse(result.valid)
    }

    @Test
    fun test_InvalidFont() {
        val fontUrl = server.url("/missing_font.ttf").toString()
        val rawHtml =
            """
            <html>
                <head>
                    <style>
                        @font-face {
                          font-family: 'Open Sans';
                          src: url($fontUrl) format('woff');
                        }
                    </style>
                </head>
                <body></body>
            </html>
            """.trimIndent()
        val bitmapCache = DrawableCacheImpl(context)
        val fontCache = FontCacheImpl(context)
        val result = getHtmlNormalizer(rawHtml, bitmapCache, fontCache).normalize()
        assertFalse(result.valid)
    }

    @Test
    fun `should start image and font resource preload batches before waiting for either to finish`() {
        val imageUrl = TEST_IMAGE_URL
        val fontUrl = TEST_FONT_URL
        val rawHtml =
            """
            <html>
                <head>
                    <style>
                        @font-face {
                          font-family: 'Open Sans';
                          src: url($fontUrl) format('woff');
                        }
                    </style>
                </head>
                <body><img src="$imageUrl"/></body>
            </html>
            """.trimIndent()
        val imagePreloadStarted = CountDownLatch(1)
        val imagePreloadCanFinish = CountDownLatch(1)
        val fontPreloadStarted = CountDownLatch(1)
        val normalizationResult = AtomicReference<HtmlNormalizer.NormalizedResult?>()
        val normalizationError = AtomicReference<Throwable?>()
        val imageCache = object : DrawableCache {
            override fun preload(urls: List<String>, callback: ((Boolean) -> Unit)?) {
                imagePreloadStarted.countDown()
                Thread {
                    imagePreloadCanFinish.await(2, TimeUnit.SECONDS)
                    callback?.invoke(true)
                }.start()
            }
            override fun has(url: String): Boolean = true
            override fun clear() {}
            override fun getFile(url: String): File? = File("cached-image")
            override fun showImage(url: String?, target: ImageView, onImageNotLoaded: ((ImageView) -> Unit)?) {}
            override fun getDrawable(url: String?): Drawable? = null
            override fun getDrawable(resourceId: Int): Drawable? = null
        }
        val fontCache = object : FontCache {
            override fun getTypeface(url: String): Typeface? = null
            override fun getFontFile(url: String): File? = File("cached-font")
            override fun preload(urls: List<String>, callback: ((Boolean) -> Unit)?) {
                fontPreloadStarted.countDown()
                callback?.invoke(true)
            }
            override fun has(url: String): Boolean = true
            override fun clear() {}
        }
        val normalizationThread = Thread {
            runCatching {
                getHtmlNormalizer(rawHtml, imageCache, fontCache).normalize()
            }.onSuccess {
                normalizationResult.set(it)
            }.onFailure {
                normalizationError.set(it)
            }
        }

        normalizationThread.start()
        assertTrue(imagePreloadStarted.await(2, TimeUnit.SECONDS), "Image preload did not start")
        assertTrue(
            fontPreloadStarted.await(2, TimeUnit.SECONDS),
            "Font preload should start before image preload finishes"
        )
        imagePreloadCanFinish.countDown()
        normalizationThread.join(TimeUnit.SECONDS.toMillis(2))

        normalizationError.get()?.let { throw it }
        assertFalse(normalizationThread.isAlive, "Normalization did not finish")
        assertThat(normalizationResult.get()?.valid, equalTo(true))
    }

    @Test
    fun test_ActionNameIsUserReadable() {
        val rawHtml = "<html><body>" +
            "<div data-actiontype='close'><span>Close</span></div>" +
            "<div data-link='https://example.com/1'><span>Action 1</span></div>" +
            "<div data-link='https://example.com/2'><span><h1>Action</h1></span><span> 2</span></div>" +
            "</body></html>"
        val bitmapCache = DrawableCacheImpl(context)
        val result = getHtmlNormalizer(rawHtml, bitmapCache).normalize()
        assertNotNull(result.actions.find { it.actionType == HtmlActionType.CLOSE })
        assertEquals(3, result.actions.size)
        val action1 = result.actions.firstOrNull { it.actionUrl == "https://example.com/1" }
        assertNotNull(action1)
        val action2 = result.actions.firstOrNull { it.actionUrl == "https://example.com/2" }
        assertNotNull(action2)
        assertEquals("Action 1", action1.buttonText)
        assertEquals("Action 2", action2.buttonText)
    }

    @Test
    fun test_OfflineImageInCss() {
        val imageUrl = server.url(pathToImage).toString()
        val rawHtml =
            """
            <html>
                <head>
                    <style>
                        .bg-image {
                            background-image: url('$imageUrl')
                        }
                    </style>
                </head>
                <body>
                    <div class="bg-image"></div>
                </body>
            </html>
            """.trimIndent()
        val bitmapCache = DrawableCacheImpl(context)
        waitForIt { bitmapCache.preload(listOf(imageUrl)) { it() } }
        val result = getHtmlNormalizer(rawHtml, bitmapCache).normalize()
        assertTrue { result.valid }
        assertFalse(result.html!!.contains("test_image"))
        assertContainsLocalImage(result.html!!, imageUrl)
    }

    @Test
    fun test_OfflineImageInStyleAttr_apostrophes() {
        val testImageUrl = server.url(pathToImage).toString()
        val rawHtml =
            """
            <html>
                <body>
                    <div style="background-image: url('$testImageUrl')"></div>
                </body>
            </html>
            """.trimIndent()
        val bitmapCache = DrawableCacheImpl(context)
        waitForIt { bitmapCache.preload(listOf(testImageUrl)) { it() } }
        val result = getHtmlNormalizer(rawHtml, bitmapCache).normalize()
        assertTrue { result.valid }
        assertFalse(result.html!!.contains("test_image"))
        assertContainsLocalImage(result.html!!, testImageUrl)
    }

    @Test
    fun test_OfflineImageInStyleAttr_quotes() {
        val testImageUrl = server.url(pathToImage).toString()
        val rawHtml =
            """
            <html>
                <body>
                    <div style='background-image: url("$testImageUrl")'></div>
                </body>
            </html>
            """.trimIndent()
        val bitmapCache = DrawableCacheImpl(context)
        waitForIt { bitmapCache.preload(listOf(testImageUrl)) { it() } }
        val result = getHtmlNormalizer(rawHtml, bitmapCache).normalize()
        assertTrue { result.valid }
        assertFalse(result.html!!.contains("test_image"))
        assertContainsLocalImage(result.html!!, testImageUrl)
    }

    @Test
    fun test_OfflineImageInStyleAttr_non_quotes() {
        val testImageUrl = server.url(pathToImage).toString()
        val rawHtml =
            """
            <html>
                <body>
                    <div style="background-image: url($testImageUrl)"></div>
                </body>
            </html>
            """.trimIndent()
        val bitmapCache = DrawableCacheImpl(context)
        waitForIt { bitmapCache.preload(listOf(testImageUrl)) { it() } }
        val result = getHtmlNormalizer(rawHtml, bitmapCache).normalize()
        assertTrue { result.valid }
        assertFalse(result.html!!.contains("test_image"))
        assertContainsLocalImage(result.html!!, testImageUrl)
    }

    @Test
    fun test_OfflineImageInStyleAttr_regexpStressTest() {
        val testImageUrl = server.url(pathToImage).toString()
        val variations = listOf(
            "url($testImageUrl)",
            "url($testImageUrl)  ",
            "   url($testImageUrl)  ",
            "url('$testImageUrl')",
            "url('$testImageUrl')  ",
            "   url('$testImageUrl')  ",
            "url(\"$testImageUrl\")",
            "url(\"$testImageUrl\")  ",
            "   url(\"$testImageUrl\")  "
        )
        val bitmapCache = DrawableCacheImpl(context)
        waitForIt { bitmapCache.preload(listOf(testImageUrl)) { it() } }
        for (each in variations) {
            val quote = if (each.contains("'")) {
                "\""
            } else {
                "'"
            }
            val rawHtml =
                """
            <html>
                <body>
                    <div style=${quote}background-image:$each$quote></div>
                </body>
            </html>
            """.trimIndent()
            val result = getHtmlNormalizer(rawHtml, bitmapCache).normalize()
            assertTrue(result.valid, "Invalid for usage '$each'")
            assertFalse(result.html!!.contains("test_image"), "Invalid for usage '$each'")
            assertTrue(
                result.html!!.contains(LocalResourceUrlMapper.imageUrl(testImageUrl)),
                "Invalid for usage '$each'"
            )
        }
    }

    @Test
    fun test_OfflineImageInStyleAttr_Relative() {
        val rawHtml =
            """
            <html>
                <body>
                    <div style="background-image: url('$pathToImage')"></div>
                </body>
            </html>
            """.trimIndent()
        val bitmapCache = DrawableCacheImpl(context)
        val result = getHtmlNormalizer(rawHtml, bitmapCache).normalize()
        assertFalse { result.valid }
    }

    @Test
    fun test_OfflineImageInStyleAttr_Invalid() {
        val testImageUrl = server.url(pathToImage).toString()
        val rawHtml =
            """
            <html>
                <body>
                    <div style="background-image: '$testImageUrl'"></div>
                </body>
            </html>
            """.trimIndent()
        val bitmapCache = DrawableCacheImpl(context)
        val result = getHtmlNormalizer(rawHtml, bitmapCache).normalize()
        assertTrue { result.valid }
        // invalid links should stay intact
        assertTrue(result.html!!.contains("test_image"))
    }

    @Test
    fun test_OfflineImageInStyleAttr_InvalidName() {
        val testImageUrl = server.url(pathToImage).toString()
        val rawHtml =
            """
            <html>
                <body>
                    <div style="background-img: url('$testImageUrl')"></div>
                </body>
            </html>
            """.trimIndent()
        val bitmapCache = DrawableCacheImpl(context)
        val result = getHtmlNormalizer(rawHtml, bitmapCache).normalize()
        assertTrue { result.valid }
        // invalid links should stay intact
        assertTrue(result.html!!.contains("test_image"))
    }

    @Test
    fun test_CssAttributesSelfTest() {
        // tests if HtmlNormalizer impl is correct
        HtmlNormalizer.INLINE_SCRIPT_ATTRIBUTES.forEach {
            assertEquals(it.lowercase(), it)
        }
        HtmlNormalizer.SUPPORTED_CSS_URL_PROPERTIES.forEach {
            assertEquals(it.lowercase(), it)
        }
    }

    @Test
    fun test_OfflineImageInStyleAttr_allPossibilities() {
        val testImageUrl = server.url(pathToImage).toString()
        val usageOptions = listOf(
            Pair("background", "url('$testImageUrl') bottom right repeat-x blue"),
            Pair("background-image", "url('$testImageUrl')"),
            Pair("background-image", "cross-fade(20% url('$testImageUrl'), url('$testImageUrl'))"),
            Pair("border-image", "url('$testImageUrl') 30 fill / 30px / 30px space"),
            Pair("border-image-source", "url('$testImageUrl')"),
            Pair("content", "url('$testImageUrl')"),
            Pair("content", "url('$testImageUrl') url('$testImageUrl') url('$testImageUrl')"),
            Pair("cursor", "url('$testImageUrl')"),
            Pair("cursor", "url('$testImageUrl'), pointer"),
            Pair("filter", "url('$testImageUrl')"),
            Pair("list-style", "url('$testImageUrl')"),
            Pair("list-style", "lower-roman url('$testImageUrl') outside"),
            Pair("list-style-image", "url('$testImageUrl')"),
            Pair("mask", "url('$testImageUrl')"),
            Pair("mask", "url('$testImageUrl') 40px 20px"),
            Pair("mask-image", "url('$testImageUrl')"),
            Pair("mask-image",
                "image(url('$testImageUrl'), skyblue, linear-gradient(rgba(0, 0, 0, 1.0), transparent))"),
            Pair("offset-path", "url('$testImageUrl')"),
            Pair("src", "url('$testImageUrl')"),
            Pair("src", "url('$testImageUrl') format('woff'), url('$testImageUrl') format('opentype')")
        )
        // self-test
        for ((first) in usageOptions) {
            assertTrue(
                HtmlNormalizer.SUPPORTED_CSS_URL_PROPERTIES.contains(first),
                "Css property $first is not listed in HtmlNormalizer css props"
            )
        }
        val bitmapCache = DrawableCacheImpl(context)
        val fontCache = FontCacheImpl(context)
        waitForIt { bitmapCache.preload(listOf(testImageUrl)) { it() } }
        for ((first, second) in usageOptions) {
            val rawHtml =
                """
            <html>
                <body>
                    <div style="$first: $second"></div>
                </body>
            </html>
            """.trimIndent()
            val result = getHtmlNormalizer(rawHtml, bitmapCache, fontCache).normalize()
            assertTrue(result.valid, "Invalid for usage '$first: $second'")
            assertFalse(
                result.html!!.contains("test_image"),
                "Invalid for usage '$first: $second'"
            )
            if (first == "src") {
                assertTrue(
                    result.html!!.contains(LocalResourceUrlMapper.fontUrl(testImageUrl)),
                    "Invalid for usage '$first: $second'"
                )
                assertFalse(result.html!!.contains("data:application/font"))
            } else {
                assertTrue(
                    result.html!!.contains(LocalResourceUrlMapper.imageUrl(testImageUrl)),
                    "Invalid for usage '$first: $second'"
                )
                assertFalse(result.html!!.contains("data:image/png;base64"))
            }
        }
    }

    @Test
    fun test_OfflineImageInStyleAttr_allPossibilities_in_single_line() {
        val testImageUrl = server.url(pathToImage).toString()
        val fontUrl = server.url(pathToFont).toString()
        // list from https://developer.mozilla.org/en-US/docs/Web/CSS/url
        val usageOptions = listOf(
            Pair("background", "url('$testImageUrl') bottom right repeat-x blue"),
            Pair("background-image", "url('$testImageUrl')"),
            Pair("background-image", "cross-fade(20% url('$testImageUrl'), url('$testImageUrl'))"),
            Pair("border-image", "url('$testImageUrl') 30 fill / 30px / 30px space"),
            Pair("border-image-source", "url('$testImageUrl')"),
            Pair("content", "url('$testImageUrl')"),
            Pair("content", "url('$testImageUrl') url('$testImageUrl') url('$testImageUrl')"),
            Pair("cursor", "url('$testImageUrl')"),
            Pair("cursor", "url('$testImageUrl'), pointer"),
            Pair("filter", "url('$testImageUrl')"),
            Pair("list-style", "url('$testImageUrl')"),
            Pair("list-style", "lower-roman url('$testImageUrl') outside"),
            Pair("list-style-image", "url('$testImageUrl')"),
            Pair("mask", "url('$testImageUrl')"),
            Pair("mask", "url('$testImageUrl') 40px 20px"),
            Pair("mask-image", "url('$testImageUrl')"),
            Pair("mask-image",
                "image(url('$testImageUrl'), skyblue, linear-gradient(rgba(0, 0, 0, 1.0), transparent))"),
            Pair("offset-path", "url('$testImageUrl')"),
            Pair("src", "url('$fontUrl')"),
            Pair("src", "url('$fontUrl') format('woff'), url('$fontUrl') format('opentype')")
        )
        val bitmapCache = DrawableCacheImpl(context)
        val fontCache = FontCacheImpl(context)
        waitForIt { bitmapCache.preload(listOf(testImageUrl)) { it() } }
        val singleLined = usageOptions
            .joinToString("; ") {
                each -> "${each.first}: ${each.second}"
            }
        val rawHtml =
            """
            <html>
                <body>
                    <div style="$singleLined"></div>
                </body>
            </html>
            """.trimIndent()
        val result = getHtmlNormalizer(rawHtml, bitmapCache, fontCache).normalize()
        assertTrue(result.valid)
        assertFalse(result.html!!.contains("test_image"))
        assertContainsLocalFont(result.html!!, fontUrl)
        assertContainsLocalImage(result.html!!, testImageUrl)
    }

    @Test
    fun test_OfflineFontInCss() {
        val fontUrl = server.url(pathToFont).toString()
        val rawHtml =
            """
            <html>
                <head>
                    <style>
                        @font-face {
                          font-family: 'Open Sans';
                          src: url($fontUrl) format('woff');
                          font-weight: 700;
                          font-style: normal;
                        }
                    </style>
                </head>
                <body>
                    <div class="bg-image"></div>
                </body>
            </html>
            """.trimIndent()
        val bitmapCache = DrawableCacheImpl(context)
        val fontCache = FontCacheImpl(context)
        val result = getHtmlNormalizer(rawHtml, bitmapCache, fontCache).normalize()
        assertTrue { result.valid }
        assertFalse(result.html!!.contains("css2"))
        assertFalse(result.html!!.contains("data:image/png;base64"))
        assertContainsLocalFont(result.html!!, fontUrl)
    }

    @Test
    fun test_OfflineFontInCss_single_lined() {
        val fontUrl = server.url(pathToFont).toString()
        val rawHtml =
            """
            <html>
                <head>
                    <style>
                        @font-face { font-family: 'Open Sans'; src: url($fontUrl) format('woff'); font-weight: 700; font-style: normal; }
                    </style>
                </head>
                <body>
                    <div class="bg-image"></div>
                </body>
            </html>
            """.trimIndent()
        val bitmapCache = DrawableCacheImpl(context)
        val fontCache = FontCacheImpl(context)
        val result = getHtmlNormalizer(rawHtml, bitmapCache, fontCache).normalize()
        assertTrue { result.valid }
        assertFalse(result.html!!.contains("css2"))
        assertFalse(result.html!!.contains("data:image/png;base64"))
        assertContainsLocalFont(result.html!!, fontUrl)
    }

    @Test
    fun test_OfflineFontInCss_Import() {
        val fontUrl = server.url(pathToFont).toString()
        val rawHtml =
            """
            <html>
                <head>
                    <style>
                        @import url('$fontUrl');
                    </style>
                </head>
                <body>
                    <div style="font-family: 'Roboto', sans-serif;"></div>
                </body>
            </html>
            """.trimIndent()
        val bitmapCache = DrawableCacheImpl(context)
        val fontCache = FontCacheImpl(context)
        val result = getHtmlNormalizer(rawHtml, bitmapCache, fontCache).normalize()
        assertTrue { result.valid }
        assertFalse(result.html!!.contains("css2"))
        assertFalse(result.html!!.contains("data:image/png;base64"))
        assertContainsLocalFont(result.html!!, fontUrl)
    }

    @Test
    fun `should keep original class`() {
        val rawHtml = """
        <html><body>
        <div class='test-class-1'>Hello</div>
        <div data-actiontype='close' class='test-class-2'>Close 1</div>
        <a data-actiontype='close' href='https://example.com/close2' class='test-class-3'>Close 2</a>
        <div data-link='https://example.com/1' class='test-class-4'>Action 1</div>
        <a href='https://example.com/2' class='test-class-5'>Action 2</a>
        <a data-link='https://example.com/3' class='test-class-6'>Action 3</a>
        </body></html>
        """.trimIndent()
        val result = getHtmlNormalizer(rawHtml).normalize().html
        assertNotNull(result)
        assertTrue(result.contains("class=\"test-class-1\""))
        assertTrue(result.contains("class=\"test-class-2\""))
        assertTrue(result.contains("class=\"test-class-3\""))
        assertTrue(result.contains("class=\"test-class-4\""))
        assertTrue(result.contains("class=\"test-class-5\""))
        assertTrue(result.contains("class=\"test-class-6\""))
    }

    @Test
    fun `should parse all possible close buttons`() {
        val rawHtml = """
        <html><body>
        <div id="1" data-actiontype='close'>Close 1</div>
        <div id="2" data-actiontype='close' data-link='https://example.com/close1'>Close 2</div>
        <a id="3" data-actiontype='close'>Close 3</a>
        <a id="4" data-actiontype='close' href='https://example.com/close2'>Close 4</a>
        <div id="5" data-link='https://example.com/1'>Action 1</div>
        <a id="6" href='https://example.com/2'>Action 2</a>
        <a id="7" href='https://example.com/close2'>Prioritized Action 3</a>
        <a id="8" data-link='https://example.com/3'>Action 4</a>
        <a id="9" data-link='https://example.com/4' href='https://example.com/invalid'>Action 5</a>
        </body></html>
        """.trimIndent()
        val result = getHtmlNormalizer(rawHtml).normalize()
        assertTrue(result.valid)
        assertEquals(9, result.actions.size)
        assertEquals(4, result.actions.filter { it.actionType == HtmlActionType.CLOSE }.size)
        // HTML validation
        val document = Jsoup.parse(result.html!!)
        validateChildElement(document.selectFirst("#1"), HtmlActionType.CLOSE)
        validateChildElement(document.selectFirst("#2"), HtmlActionType.CLOSE)
        validateAhrefElement(document.selectFirst("#3"), HtmlActionType.CLOSE)
        validateAhrefElement(document.selectFirst("#4"), HtmlActionType.CLOSE)
        validateChildElement(document.selectFirst("#5"), HtmlActionType.BROWSER)
        validateAhrefElement(document.selectFirst("#6"), HtmlActionType.BROWSER)
        validateAhrefElement(document.selectFirst("#7"), HtmlActionType.BROWSER)
        validateAhrefElement(document.selectFirst("#8"), HtmlActionType.BROWSER)
        validateAhrefElement(document.selectFirst("#9"), HtmlActionType.BROWSER)
        // Normalizer validation
        assertTrue(result.isActionUrl("https://example.com/1"))
        assertTrue(result.isActionUrl("https://example.com/2"))
        assertTrue(result.isActionUrl("https://example.com/close2"))
        assertEquals(HtmlActionType.CLOSE, result.actions.first { it.buttonText == "Close 1" }.actionType)
        assertEquals(HtmlActionType.CLOSE, result.actions.first { it.buttonText == "Close 2" }.actionType)
        assertEquals(HtmlActionType.CLOSE, result.actions.first { it.buttonText == "Close 3" }.actionType)
        assertEquals(HtmlActionType.CLOSE, result.actions.first { it.buttonText == "Close 4" }.actionType)
        assertEquals(HtmlActionType.BROWSER, result.actions.first { it.buttonText == "Action 1" }.actionType)
        assertEquals(HtmlActionType.BROWSER, result.actions.first { it.buttonText == "Action 2" }.actionType)
        assertEquals(HtmlActionType.BROWSER, result.actions.first {
            it.buttonText == "Prioritized Action 3"
        }.actionType)
    }

    private fun validateChildElement(elementToCheck: Element?, actionType: HtmlActionType) {
        assertNotNull(elementToCheck)
        assertEquals(elementToCheck.attr("data-actiontype"), actionType.value)
        val parentToCheck1 = elementToCheck.parent()
        validateAhrefElement(parentToCheck1, actionType)
        assertEquals(parentToCheck1?.attr("data-link"), elementToCheck.attr("data-link"))
    }

    private fun validateAhrefElement(elementToCheck: Element?, actionType: HtmlActionType) {
        assertNotNull(elementToCheck)
        assertEquals(true, elementToCheck.`is`("a"))
        assertEquals(actionType.value, elementToCheck.attr("data-actiontype"))
        assertEquals(elementToCheck.attr("data-link"), elementToCheck.attr("href"))
    }

    @Test
    fun `should rewrite image to local resource url - stress test`() {
        val testImageUrl = server.url(pathToFont).toString()
        val stressTestCount = 1000
        val normalizationDoneCount = AtomicInteger(0)
        val bitmapCache = DrawableCacheImpl(context)
        waitForIt { done ->
            repeat(stressTestCount) { i ->
                runOnBackgroundThread {
                    val rawHtml = """
                    <html>
                        <head>
                            <style>
                                .bg-image {
                                    background-image: url('$testImageUrl')
                                }
                            </style>
                        </head>
                        <body>
                            <div class="bg-image">$i</div>
                        </body>
                    </html>
                    """.trimIndent()
                    val result = getHtmlNormalizer(rawHtml, bitmapCache).normalize()
                    assertTrue { result.valid }
                    assertFalse(result.html!!.contains("test_image"))
                    assertContainsLocalImage(result.html!!, testImageUrl)
                    if (normalizationDoneCount.incrementAndGet() == stressTestCount) {
                        done()
                    }
                }
            }
        }
        assertTrue(bitmapCache.has(testImageUrl))
    }
}
