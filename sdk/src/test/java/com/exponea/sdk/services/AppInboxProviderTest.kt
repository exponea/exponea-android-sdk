package com.exponea.sdk.services

import android.content.Context
import android.net.Uri
import android.os.Looper
import android.view.View
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import androidx.test.core.app.ApplicationProvider
import com.exponea.sdk.Exponea
import com.exponea.sdk.manager.AppInboxManagerImplTest
import com.exponea.sdk.models.ExponeaConfiguration
import com.exponea.sdk.models.FlushMode
import com.exponea.sdk.models.MessageItem
import com.exponea.sdk.models.ProjectConfig
import com.exponea.sdk.testutil.ExponeaMockServer
import com.exponea.sdk.testutil.ExponeaSDKTest
import com.exponea.sdk.util.LocalResourceUrlMapper
import com.exponea.sdk.view.AppInboxDetailView
import com.exponea.sdk.view.ExponeaWebView
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.hamcrest.CoreMatchers.equalTo
import org.hamcrest.CoreMatchers.not
import org.hamcrest.CoreMatchers.sameInstance
import org.hamcrest.MatcherAssert.assertThat
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
internal class AppInboxProviderTest : ExponeaSDKTest() {

    private lateinit var server: MockWebServer

    @Before
    fun before() {
        server = ExponeaMockServer.createServer()
        // Need to be initialized to use bitmapCache for HTML parser
        val context = ApplicationProvider.getApplicationContext<Context>()
        Exponea.flushMode = FlushMode.MANUAL
        Exponea.init(
            context,
            ExponeaConfiguration(
                integrationConfig = ProjectConfig(
                    baseUrl = "https://base-url.com",
                    projectToken = "project-token",
                    authorization = "Token auth"
                )
            )
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `should show empty view for missing message`() {
        mockkObject(Exponea)
        every { Exponea.fetchAppInboxItem(any(), any()) } answers {
            secondArg<(MessageItem?) -> Unit>().invoke(null)
        }
        val provider = DefaultAppInboxProvider()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val view = provider.getAppInboxDetailView(context, "id1")
        val htmlDetailView = view as AppInboxDetailView
        assertEquals(View.GONE, htmlDetailView.htmlContainer.visibility)
        assertEquals(View.GONE, htmlDetailView.pushContainer.visibility)
    }

    @Test
    fun `should show empty view for unknown type`() {
        mockkObject(Exponea)
        every { Exponea.fetchAppInboxItem(any(), any()) } answers {
            secondArg<(MessageItem?) -> Unit>().invoke(AppInboxManagerImplTest.buildMessage(
                id = "id1",
                type = "blablabla",
                data = mapOf(
                    "title" to "Title",
                    "pre_header" to "Message",
                    "message" to AppInboxManagerImplTest.buildHtmlMessageContent()
                )))
        }
        val provider = DefaultAppInboxProvider()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val view = provider.getAppInboxDetailView(context, "id1")
        val htmlDetailView = view as AppInboxDetailView
        assertEquals(View.GONE, htmlDetailView.htmlContainer.visibility)
        assertEquals(View.GONE, htmlDetailView.pushContainer.visibility)
    }

    @Test
    fun `should show push notification view`() {
        mockkObject(Exponea)
        every { Exponea.fetchAppInboxItem(any(), any()) } answers {
            secondArg<(MessageItem?) -> Unit>().invoke(AppInboxManagerImplTest.buildMessage(
                id = "id1", type = "html", data = mapOf(
                "title" to "Title",
                "pre_header" to "Message",
                "message" to buildHtmlMessageContentWithServedImage()
            )))
        }
        val provider = DefaultAppInboxProvider()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val view = provider.getAppInboxDetailView(context, "id1")
        val htmlDetailView = view as AppInboxDetailView
        assertEquals(View.VISIBLE, htmlDetailView.htmlContainer.visibility)
        assertEquals(View.GONE, htmlDetailView.pushContainer.visibility)
    }

    @Test
    fun `should show html notification view`() {
        mockkObject(Exponea)
        every { Exponea.fetchAppInboxItem(any(), any()) } answers {
            secondArg<(MessageItem?) -> Unit>().invoke(AppInboxManagerImplTest.buildMessage(
                id = "id1", type = "html", data = mapOf(
                "title" to "Title",
                "pre_header" to "Message",
                "message" to buildHtmlMessageContentWithServedImage()
            )))
        }
        val provider = DefaultAppInboxProvider()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val view = provider.getAppInboxDetailView(context, "id1")
        val htmlDetailView = view as AppInboxDetailView
        assertEquals(View.VISIBLE, htmlDetailView.htmlContainer.visibility)
        assertEquals(View.GONE, htmlDetailView.pushContainer.visibility)
        assertThat(server.requestCount, equalTo(1))
    }

    @Test
    fun `should serve cached local resources from html detail webview client`() {
        val originalImageUrl = "https://example.com/image.png"
        val cachedFile = Exponea.getComponent()!!.drawableCache.fileCache.retrieveFileDirectly(originalImageUrl)
        cachedFile.parentFile?.mkdirs()
        cachedFile.writeText("cached-image")
        mockkObject(Exponea)
        every { Exponea.fetchAppInboxItem(any(), any()) } answers {
            secondArg<(MessageItem?) -> Unit>().invoke(AppInboxManagerImplTest.buildMessage(
                id = "id1", type = "html", data = mapOf(
                    "message" to "<img src=\"$originalImageUrl\">"
                )
            ))
        }
        val provider = DefaultAppInboxProvider()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val detailView = provider.getAppInboxDetailView(context, "id1") as AppInboxDetailView
        val client = shadowOf(detailView.webView).webViewClient
        val localUrl = LocalResourceUrlMapper.imageUrl(originalImageUrl)
        val request = mockk<WebResourceRequest> {
            every { url } returns Uri.parse(localUrl)
        }

        val response = client.shouldInterceptRequest(detailView.webView, request)

        assertNotNull(response)
        assertEquals("image/png", response!!.mimeType)
        assertEquals("cached-image", response.data.bufferedReader().readText())
        cachedFile.delete()
    }

    @Test
    fun `should block non local HTTPS resources from html detail webview client`() {
        mockkObject(Exponea)
        every { Exponea.fetchAppInboxItem(any(), any()) } answers {
            secondArg<(MessageItem?) -> Unit>().invoke(AppInboxManagerImplTest.buildMessage(
                id = "id1", type = "html", data = mapOf("message" to "<p>Content</p>")
            ))
        }
        val provider = DefaultAppInboxProvider()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val detailView = provider.getAppInboxDetailView(context, "id1") as AppInboxDetailView
        val client = shadowOf(detailView.webView).webViewClient
        val request = mockk<WebResourceRequest> {
            every { url } returns Uri.parse("https://example.com/image.png")
        }

        val response = client.shouldInterceptRequest(detailView.webView, request)

        assertNotNull(response)
        assertEquals("text/plain", response!!.mimeType)
        assertEquals("", response.data.bufferedReader().readText())
    }

    @Test
    fun `should reload html detail into new webview when render process is gone`() {
        val detailView = showHtmlDetail()
        val originalWebView = detailView.webView
        val originalHtml = shadowOf(originalWebView).lastLoadDataWithBaseURL.data

        val handled = renderProcessGone(originalWebView)
        shadowOf(Looper.getMainLooper()).idle()

        assertThat(handled, equalTo(true))
        assertThat(detailView.webView, not(sameInstance(originalWebView)))
        assertThat(detailView.webView.parent, sameInstance(detailView.htmlContainer))
        assertThat(shadowOf(originalWebView).wasDestroyCalled(), equalTo(true))
        assertThat(shadowOf(detailView.webView).lastLoadDataWithBaseURL.data, equalTo(originalHtml))
        assertThat(detailView.htmlContainer.visibility, equalTo(View.VISIBLE))
    }

    @Test
    fun `should hide html detail when render process is gone too many times`() {
        val detailView = showHtmlDetail()

        repeat(ExponeaWebView.MAX_RENDER_PROCESS_RECOVERIES) {
            renderProcessGone(detailView.webView)
        }
        assertThat(detailView.htmlContainer.visibility, equalTo(View.VISIBLE))
        val lastWebView = detailView.webView
        renderProcessGone(lastWebView)

        assertThat(detailView.htmlContainer.visibility, equalTo(View.GONE))
        assertThat(shadowOf(lastWebView).wasDestroyCalled(), equalTo(true))
        // public webView must not be a destroyed instance
        assertThat(shadowOf(detailView.webView).wasDestroyCalled(), equalTo(false))
    }

    @Test
    fun `should load html detail into new webview when render process is gone before message is loaded`() {
        mockkObject(Exponea)
        var onMessageLoaded: ((MessageItem?) -> Unit)? = null
        every { Exponea.fetchAppInboxItem(any(), any()) } answers {
            onMessageLoaded = secondArg()
        }
        val provider = DefaultAppInboxProvider()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val detailView = provider.getAppInboxDetailView(context, "id1") as AppInboxDetailView
        val originalWebView = detailView.webView

        renderProcessGone(originalWebView)
        onMessageLoaded?.invoke(AppInboxManagerImplTest.buildMessage(
            id = "id1", type = "html", data = mapOf("message" to "<p>Content</p>")
        ))
        shadowOf(Looper.getMainLooper()).idle()

        assertThat(detailView.webView, not(sameInstance(originalWebView)))
        assertThat(shadowOf(originalWebView).wasDestroyCalled(), equalTo(true))
        assertThat(shadowOf(detailView.webView).wasDestroyCalled(), equalTo(false))
        assertThat(shadowOf(detailView.webView).lastLoadDataWithBaseURL.data.contains("Content"), equalTo(true))
        assertThat(detailView.htmlContainer.visibility, equalTo(View.VISIBLE))
    }

    private fun showHtmlDetail(): AppInboxDetailView {
        mockkObject(Exponea)
        every { Exponea.fetchAppInboxItem(any(), any()) } answers {
            secondArg<(MessageItem?) -> Unit>().invoke(AppInboxManagerImplTest.buildMessage(
                id = "id1", type = "html", data = mapOf("message" to "<p>Content</p>")
            ))
        }
        val provider = DefaultAppInboxProvider()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val detailView = provider.getAppInboxDetailView(context, "id1") as AppInboxDetailView
        shadowOf(Looper.getMainLooper()).idle()
        return detailView
    }

    private fun renderProcessGone(webView: ExponeaWebView): Boolean {
        val detail = mockk<RenderProcessGoneDetail> {
            every { didCrash() } returns false
        }
        return shadowOf(webView).webViewClient.onRenderProcessGone(webView, detail)
    }

    private fun buildHtmlMessageContentWithServedImage(): String {
        server.enqueue(MockResponse().setBody("mock-image-response"))
        return AppInboxManagerImplTest.buildHtmlMessageContent(imageUrl = server.url("/images/image.jpg").toString())
    }
}
