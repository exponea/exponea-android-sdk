package com.exponea.sdk.view

import android.app.Activity
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebSettings
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.exponea.sdk.Exponea
import com.exponea.sdk.models.ExponeaConfiguration
import com.exponea.sdk.models.FlushMode
import com.exponea.sdk.models.ProjectConfig
import com.exponea.sdk.repository.FontCacheImpl
import com.exponea.sdk.repository.SimpleFileCache
import com.exponea.sdk.testutil.ExponeaSDKTest
import com.exponea.sdk.util.LocalResourceUrlMapper
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.hamcrest.CoreMatchers.equalTo
import org.hamcrest.CoreMatchers.not
import org.hamcrest.CoreMatchers.notNullValue
import org.hamcrest.CoreMatchers.nullValue
import org.hamcrest.CoreMatchers.sameInstance
import org.hamcrest.MatcherAssert.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric.buildActivity
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
internal class ExponeaWebViewTest : ExponeaSDKTest() {
    @Test
    fun `should create webview with anti-XSS setup`() {
        val webview = ExponeaWebView(ApplicationProvider.getApplicationContext())
        // TODO: no getter for geolocation flag
        assertEquals(false, webview.settings.allowFileAccessFromFileURLs)
        assertEquals(false, webview.settings.allowUniversalAccessFromFileURLs)
        assertEquals(false, webview.settings.allowContentAccess)
        assertEquals(false, webview.settings.allowFileAccess)
        assertEquals(false, webview.settings.saveFormData)
        assertEquals(false, webview.settings.savePassword)
        assertEquals(false, webview.settings.javaScriptEnabled)
        assertEquals(false, webview.settings.javaScriptCanOpenWindowsAutomatically)
        assertEquals(false, webview.settings.blockNetworkImage)
        assertEquals(false, webview.settings.blockNetworkLoads)
        assertEquals(false, webview.settings.databaseEnabled)
        assertEquals(false, webview.settings.domStorageEnabled)
        assertEquals(false, webview.settings.loadWithOverviewMode)
        assertEquals(WebSettings.LOAD_NO_CACHE, webview.settings.cacheMode)
    }

    @Test
    fun `should allow cookies if SDK init allows`() {
        initSdk(true)
        val webview = ExponeaWebView(ApplicationProvider.getApplicationContext())
        assertEquals(true, CookieManager.getInstance().acceptCookie())
        // TODO: Invalid test! should be TRUE.
        // There is an issue with RoboCookieManager and it returns false always
        // Real usage on device is working expected
        assertEquals(false, CookieManager.getInstance().acceptThirdPartyCookies(webview))
    }

    @Test
    fun `should deny cookies if SDK init denies`() {
        initSdk(false)
        val webview = ExponeaWebView(ApplicationProvider.getApplicationContext())
        assertEquals(false, CookieManager.getInstance().acceptCookie())
        assertEquals(false, CookieManager.getInstance().acceptThirdPartyCookies(webview))
    }

    @Test
    fun `should deny cookies by default`() {
        initSdk(null)
        val webview = ExponeaWebView(ApplicationProvider.getApplicationContext())
        assertEquals(false, CookieManager.getInstance().acceptCookie())
        assertEquals(false, CookieManager.getInstance().acceptThirdPartyCookies(webview))
    }

    @Test
    fun `should keep system defaults if SDK is not init`() {
        val webview = ExponeaWebView(ApplicationProvider.getApplicationContext())
        assertEquals(false, CookieManager.getInstance().acceptCookie())
        assertEquals(false, CookieManager.getInstance().acceptThirdPartyCookies(webview))
    }

    @Test
    fun `should serve local resource url from SDK cache`() {
        initSdk(null)
        val originalUrl = "https://example.com/image.png"
        val cachedFile = Exponea.getComponent()!!.drawableCache.fileCache.retrieveFileDirectly(originalUrl)
        cachedFile.parentFile?.mkdirs()
        cachedFile.writeText("image-data")

        val webview = ExponeaWebView(ApplicationProvider.getApplicationContext())
        val response = webview.createLocalResourceResponse(LocalResourceUrlMapper.imageUrl(originalUrl))

        assertNotNull(response)
        assertEquals("image/png", response.mimeType)
        assertEquals("image-data", response.data.bufferedReader().readText())
        cachedFile.delete()
    }

    @Test
    fun `should serve gif local resource with gif mime type`() {
        initSdk(null)
        val originalUrl = "https://example.com/image.gif"
        val cachedFile = Exponea.getComponent()!!.drawableCache.fileCache.retrieveFileDirectly(originalUrl)
        cachedFile.parentFile?.mkdirs()
        cachedFile.writeText("gif-data")

        val webview = ExponeaWebView(ApplicationProvider.getApplicationContext())
        val response = webview.createLocalResourceResponse(LocalResourceUrlMapper.imageUrl(originalUrl))

        assertNotNull(response)
        assertEquals("image/gif", response.mimeType)
        assertEquals("gif-data", response.data.bufferedReader().readText())
        cachedFile.delete()
    }

    @Test
    fun `should detect image mime type from cached bytes`() {
        initSdk(null)
        val originalUrl = "https://example.com/image"
        val cachedFile = Exponea.getComponent()!!.drawableCache.fileCache.retrieveFileDirectly(originalUrl)
        cachedFile.parentFile?.mkdirs()
        cachedFile.writeBytes("GIF89a".toByteArray())

        val webview = ExponeaWebView(ApplicationProvider.getApplicationContext())
        val response = webview.createLocalResourceResponse(LocalResourceUrlMapper.imageUrl(originalUrl))

        assertNotNull(response)
        assertEquals("image/gif", response.mimeType)
        assertEquals("GIF89a", response.data.bufferedReader().readText())
        cachedFile.delete()
    }

    @Test
    fun `should serve local font resource with CORS header`() {
        initSdk(null)
        val originalUrl = "https://example.com/font.ttf"
        val cachedFile = SimpleFileCache(ApplicationProvider.getApplicationContext(), FontCacheImpl.DIRECTORY)
            .retrieveFileDirectly(originalUrl)
        cachedFile.parentFile?.mkdirs()
        cachedFile.writeText("font-data")

        val webview = ExponeaWebView(ApplicationProvider.getApplicationContext())
        val response = webview.createLocalResourceResponse(LocalResourceUrlMapper.fontUrl(originalUrl))

        assertThat(response, notNullValue())
        assertThat(response!!.statusCode, equalTo(200))
        assertThat(response.responseHeaders["Access-Control-Allow-Origin"], equalTo("*"))
        assertThat(response.data.bufferedReader().readText(), equalTo("font-data"))
        cachedFile.delete()
    }

    @Test
    fun `should ignore non-local resource url`() {
        initSdk(null)
        val webview = ExponeaWebView(ApplicationProvider.getApplicationContext())

        assertNull(webview.createLocalResourceResponse("https://example.com/image.png"))
    }

    @Test
    fun `should block non-local network resource url`() {
        initSdk(null)
        val webview = ExponeaWebView(ApplicationProvider.getApplicationContext())

        val response = webview.createResourceResponse("https://example.com/image.png")

        assertNotNull(response)
        assertEquals("text/plain", response.mimeType)
        assertEquals("", response.data.bufferedReader().readText())
    }

    @Test
    fun `should notify loaded content after repeated clear`() {
        val activity = buildActivity(Activity::class.java).setup().get()
        val webview = ExponeaWebView(activity)
        activity.setContentView(webview)
        var loadedContentCount = 0
        webview.setOnPageLoadedCallback { loadedContentCount++ }
        val finishPageLoad = {
            shadowOf(webview).webViewClient.onPageFinished(webview, "about:blank")
            // content-ready callback is invoked by visual state callback or by timeout
            ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
        }
        webview.loadData("<html><body>First</body></html>")
        finishPageLoad()
        assertThat(loadedContentCount, equalTo(1))
        // content is cleared when view is detached; blank page is not notified as content
        webview.clearContent()
        finishPageLoad()
        assertThat(loadedContentCount, equalTo(1))
        // and once again when view is recycled; blank page is shown already, so nothing is loaded nor finished
        webview.clearContent()
        webview.loadData("<html><body>Second</body></html>")
        finishPageLoad()
        assertThat(loadedContentCount, equalTo(2))
        // webview without content has nothing to clear, so next content is notified
        val emptyWebview = ExponeaWebView(activity)
        activity.setContentView(emptyWebview)
        var emptyWebviewLoadedContentCount = 0
        emptyWebview.setOnPageLoadedCallback { emptyWebviewLoadedContentCount++ }
        emptyWebview.clearContent()
        emptyWebview.loadData("<html><body>First</body></html>")
        shadowOf(emptyWebview).webViewClient.onPageFinished(emptyWebview, "about:blank")
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
        assertThat(emptyWebviewLoadedContentCount, equalTo(1))
    }

    @Test
    fun `should handle render process gone instead of crashing the app`() {
        val parent = FrameLayout(ApplicationProvider.getApplicationContext())
        val webview = ExponeaWebView(ApplicationProvider.getApplicationContext())
        parent.addView(webview)

        val handled = renderProcessGone(webview)

        assertThat(handled, equalTo(true))
        assertThat(webview.parent, nullValue())
        assertThat(parent.childCount, equalTo(0))
        assertThat(shadowOf(webview).wasDestroyCalled(), equalTo(true))
    }

    @Test
    fun `should notify render process gone callback`() {
        val parent = FrameLayout(ApplicationProvider.getApplicationContext())
        val webview = ExponeaWebView(ApplicationProvider.getApplicationContext())
        parent.addView(webview)
        var goneWebView: ExponeaWebView? = null
        var newWebView: ExponeaWebView? = null
        var crashed: Boolean? = null
        webview.setOnRenderProcessGoneCallback { gone, didCrash ->
            goneWebView = gone
            crashed = didCrash
            newWebView = gone.recreateInParent()
        }

        renderProcessGone(webview)

        assertThat(goneWebView, sameInstance(webview))
        assertThat(crashed, equalTo(true))
        assertThat(parent.childCount, equalTo(1))
        assertThat(parent.getChildAt(0), sameInstance(newWebView))
        assertThat(shadowOf(webview).wasDestroyCalled(), equalTo(true))
        assertThat(shadowOf(newWebView!!).wasDestroyCalled(), equalTo(false))
    }

    @Test
    fun `should destroy gone webview even if callback does not replace it`() {
        val parent = FrameLayout(ApplicationProvider.getApplicationContext())
        val webview = ExponeaWebView(ApplicationProvider.getApplicationContext())
        parent.addView(webview)
        webview.setOnRenderProcessGoneCallback { _, _ -> throw RuntimeException("Recovery failure") }

        renderProcessGone(webview)

        assertThat(parent.childCount, equalTo(0))
        assertThat(shadowOf(webview).wasDestroyCalled(), equalTo(true))
    }

    @Test
    fun `should tell if render process crashed or was killed`() {
        val crashes = mutableListOf<Boolean>()
        val notifyRenderProcessGone = { didCrash: Boolean? ->
            val webview = ExponeaWebView(ApplicationProvider.getApplicationContext())
            webview.setOnRenderProcessGoneCallback { _, crashed -> crashes.add(crashed) }
            webview.handleRenderProcessGone(didCrash)
        }

        notifyRenderProcessGone(true)
        notifyRenderProcessGone(false)
        // unknown reason is not blamed on content
        notifyRenderProcessGone(null)

        assertThat(crashes, equalTo(listOf(true, false, false)))
    }

    @Test
    fun `should not notify page loaded after render process gone`() {
        val webview = attachedWebView()
        var pageLoadedCount = 0
        webview.setOnPageLoadedCallback { pageLoadedCount++ }
        // finished page is notified by render completion posted on the view
        finishPageLoad(webview)
        assertThat(pageLoadedCount, equalTo(1))
        shadowOf(webview).webViewClient.onPageFinished(webview, "about:blank")

        renderProcessGone(webview)
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)

        assertThat(pageLoadedCount, equalTo(1))
    }

    @Test
    fun `should notify content loaded when content replaces pending blank reset`() {
        val webview = attachedWebView()
        var pageLoadedCount = 0
        webview.setOnPageLoadedCallback { pageLoadedCount++ }
        webview.loadData("<html><body>First</body></html>")
        finishPageLoad(webview)
        assertThat(pageLoadedCount, equalTo(1))

        webview.clearContent()
        webview.loadData("<html><body>Second</body></html>")
        // blank reset was superseded, the only finished page is the content (also reported as about:blank)
        finishPageLoad(webview)

        assertThat(pageLoadedCount, equalTo(2))
    }

    @Test
    fun `should skip finished blank reset page`() {
        val webview = attachedWebView()
        var pageLoadedCount = 0
        webview.setOnPageLoadedCallback { pageLoadedCount++ }
        webview.loadData("<html><body>First</body></html>")
        finishPageLoad(webview)
        assertThat(pageLoadedCount, equalTo(1))

        webview.clearContent()
        finishPageLoad(webview)

        assertThat(pageLoadedCount, equalTo(1))
    }

    @Test
    fun `should recreate webview in place of original one`() {
        val parent = FrameLayout(ApplicationProvider.getApplicationContext())
        val before = TextView(ApplicationProvider.getApplicationContext())
        val after = TextView(ApplicationProvider.getApplicationContext())
        val webview = ExponeaWebView(ApplicationProvider.getApplicationContext())
        webview.id = 1234
        webview.visibility = android.view.View.INVISIBLE
        val params = FrameLayout.LayoutParams(100, 200)
        parent.addView(before)
        parent.addView(webview, params)
        parent.addView(after)

        val newWebView = webview.recreateInParent()

        assertThat(newWebView, not(nullValue()))
        assertThat(newWebView, not(sameInstance(webview)))
        assertThat(parent.childCount, equalTo(3))
        assertThat(parent.getChildAt(1), sameInstance(newWebView))
        assertThat(newWebView!!.id, equalTo(1234))
        assertThat(newWebView.visibility, equalTo(android.view.View.INVISIBLE))
        assertThat(newWebView.layoutParams, sameInstance(params))
        assertThat(shadowOf(webview).wasDestroyCalled(), equalTo(true))
    }

    @Test
    fun `should not recreate webview without parent`() {
        val webview = ExponeaWebView(ApplicationProvider.getApplicationContext())

        assertThat(webview.recreateInParent(), nullValue())
        assertThat(shadowOf(webview).wasDestroyCalled(), equalTo(true))
    }

    /**
     * Render completion is posted on the view, it runs only while view is attached to window.
     */
    private fun attachedWebView(): ExponeaWebView {
        val activity = buildActivity(Activity::class.java).setup().get()
        return ExponeaWebView(activity).also { activity.setContentView(it) }
    }

    private fun finishPageLoad(webview: ExponeaWebView) {
        shadowOf(webview).webViewClient.onPageFinished(webview, "about:blank")
        // content-ready callback is invoked by visual state callback or by timeout
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
    }

    private fun renderProcessGone(webview: ExponeaWebView): Boolean {
        val detail = mockk<RenderProcessGoneDetail> {
            every { didCrash() } returns true
        }
        return shadowOf(webview).webViewClient.onRenderProcessGone(webview, detail)
    }

    private fun initSdk(allowCookies: Boolean?) {
        Exponea.flushMode = FlushMode.MANUAL
        val configuration = ExponeaConfiguration(integrationConfig = ProjectConfig(projectToken = "mock-token"))
        allowCookies?.let {
            configuration.allowWebViewCookies = it
        }
        Exponea.init(
                ApplicationProvider.getApplicationContext(),
                configuration
        )
    }
}
