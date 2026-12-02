package com.exponea.sdk.view

import android.webkit.CookieManager
import android.webkit.WebSettings
import androidx.test.core.app.ApplicationProvider
import com.exponea.sdk.Exponea
import com.exponea.sdk.models.ExponeaConfiguration
import com.exponea.sdk.models.FlushMode
import com.exponea.sdk.models.ProjectConfig
import com.exponea.sdk.repository.FontCacheImpl
import com.exponea.sdk.repository.SimpleFileCache
import com.exponea.sdk.testutil.ExponeaSDKTest
import com.exponea.sdk.util.LocalResourceUrlMapper
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.hamcrest.CoreMatchers.equalTo
import org.hamcrest.CoreMatchers.notNullValue
import org.hamcrest.MatcherAssert.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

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
