package com.exponea.sdk.view

import android.content.Context
import android.os.Build
import android.util.AttributeSet
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.RequiresApi
import com.exponea.sdk.Exponea
import com.exponea.sdk.util.LocalResourceUrlMapper
import com.exponea.sdk.util.Logger
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.net.URLConnection
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

public class ExponeaWebView : WebView {
    constructor(context: Context) : this(context, null)
    constructor(context: Context, attrs: AttributeSet?) : this(context, attrs, 0)
    constructor(
        context: Context,
        attrs: AttributeSet?,
        defStyleAttr: Int
    ) : super(context, attrs, defStyleAttr) {
        init()
    }

    constructor(
        context: Context,
        attrs: AttributeSet?,
        defStyleAttr: Int,
        defStyleRes: Int
    ) : super(context, attrs, defStyleAttr, defStyleRes) {
        init()
    }

    internal companion object {
        /**
         * Maximum number of recent WebView recreations per host after the render process is gone.
         * Protects against content that crashes the renderer repeatedly, see [RenderProcessRecoveryLimiter].
         */
        internal const val MAX_RENDER_PROCESS_RECOVERIES = 3
        private const val PAGE_RENDER_FALLBACK_TIMEOUT = 200L
        private const val PAGE_RENDER_SOURCE_VISUAL_STATE = "webview_visual_state"
        private const val PAGE_RENDER_SOURCE_TIMEOUT = "webview_timeout"
    }

    private var onUrlClickCallback: ((String) -> Unit)? = null
    internal var onPageLoadedCallback: ((String) -> Unit)? = null
    private var onRenderProcessGoneCallback: ((ExponeaWebView, Boolean) -> Unit)? = null
    private var isDestroyed = false
    private val loadedHtmlCrc = AtomicInteger()
    private val pageRenderRequestCounter = AtomicInteger()
    private val pendingPageRenderRequest = AtomicReference<Int?>(null)
    @Volatile private var skipNextPageLoad = false

    private fun init() {
        applyAntiXssSetup()
        logOnError()
        registerUrlHandler()
    }

    private fun registerUrlHandler() {
        webViewClient = object : WebViewClient() {
            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                Logger.d(this, "[HTML] URL invoked from Internal webview $url")
                url?.let { urlAction ->
                    onUrlClickCallback?.invoke(urlAction)
                }
                // stop URL loading, we are using only single-page HTML content
                return true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                Logger.d(this, "[HTML] Web page has been loaded")
                if (skipNextPageLoad) {
                    skipNextPageLoad = false
                    Logger.v(this, "[HTML] Blank reset page loaded, skipping content-ready callback")
                    return
                }
                notifyPageRendered()
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                return request?.url?.toString()?.let { url ->
                    createResourceResponse(url)
                } ?: super.shouldInterceptRequest(view, request)
            }

            @RequiresApi(Build.VERSION_CODES.O)
            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                handleRenderProcessGone(detail?.didCrash())
                // Returning false would kill the whole application
                return true
            }
        }
    }

    internal fun handleRenderProcessGone(didCrash: Boolean?) {
        Logger.e(this, "[HTML] WebView render process is gone (didCrash=$didCrash), WebView cannot be used anymore")
        // Pending render must not report content as rendered from a dead WebView
        pendingPageRenderRequest.set(null)
        onRenderProcessGoneCallback?.let { callback ->
            runCatching {
                // unknown reason is not blamed on content, see callback documentation
                callback.invoke(this, didCrash == true)
            }.onFailure {
                Logger.e(this, "[HTML] WebView recovery failed", it)
            }
        }
        // Dead WebView must not be used anymore; no-op if callback already replaced it
        removeFromParentAndDestroy()
    }

    /**
     * Registers callback invoked when WebView render process has been gone.
     * Callback is responsible to replace this WebView instance (see [recreateInParent]),
     * otherwise WebView is only removed from view hierarchy and destroyed.
     * Callback gets gone WebView and `didCrash` flag: true if render process crashed (shown content
     * may be the reason), false if it was killed by system (typically to reclaim memory).
     */
    internal fun setOnRenderProcessGoneCallback(callback: ((ExponeaWebView, didCrash: Boolean) -> Unit)?) {
        onRenderProcessGoneCallback = callback
    }

    /**
     * Creates new instance of WebView and puts it into parent in place of this instance, which is destroyed.
     * Callbacks are not copied, caller has to register them for new instance.
     * Returns null if this instance has no parent.
     */
    internal fun recreateInParent(): ExponeaWebView? {
        val parentView = parent as? ViewGroup ?: run {
            removeFromParentAndDestroy()
            return null
        }
        val newWebView = ExponeaWebView(context)
        newWebView.id = id
        newWebView.visibility = visibility
        val index = parentView.indexOfChild(this)
        val params = layoutParams
        removeFromParentAndDestroy()
        if (params != null) {
            parentView.addView(newWebView, index, params)
        } else {
            parentView.addView(newWebView, index)
        }
        return newWebView
    }

    private fun removeFromParentAndDestroy() {
        if (isDestroyed) {
            return
        }
        isDestroyed = true
        onRenderProcessGoneCallback = null
        onUrlClickCallback = null
        onPageLoadedCallback = null
        runCatching {
            (parent as? ViewGroup)?.removeView(this)
        }.onFailure {
            Logger.e(this, "[HTML] Unable to remove WebView from parent", it)
        }
        runCatching {
            destroy()
        }.onFailure {
            Logger.e(this, "[HTML] Unable to destroy WebView", it)
        }
    }

    private fun logOnError() {
        webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                Logger.d(this, "[HTML] ${message.message()} -- From line ${message.lineNumber()}")
                return true
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun applyAntiXssSetup() {
        Exponea.getComponent()?.let {
            val allowWebViewCookies = it.exponeaConfiguration.allowWebViewCookies
            CookieManager.getInstance().setAcceptCookie(allowWebViewCookies)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, allowWebViewCookies)
        }
        this.settings.apply {
            setGeolocationEnabled(false)
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            allowContentAccess = false
            allowFileAccess = false
            saveFormData = false
            savePassword = false
            javaScriptEnabled = false
            javaScriptCanOpenWindowsAutomatically = false
            blockNetworkImage = false
            blockNetworkLoads = false
            databaseEnabled = false
            domStorageEnabled = false
            loadWithOverviewMode = false
            cacheMode = WebSettings.LOAD_NO_CACHE
        }
    }

    public fun loadData(html: String) {
        val htmlCrc = html.hashCode()
        if (loadedHtmlCrc.getAndSet(htmlCrc) == htmlCrc) {
            Logger.v(this, "[HTML] WebView wants to load same HTML content, skipping redundant reload")
            return
        }
        // New navigation replaces a pending blank reset, its onPageFinished (also reported as about:blank)
        // belongs to this content and must not be skipped
        skipNextPageLoad = false
        loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
    }

    fun setOnUrlCallback(callback: ((String) -> Unit)?) {
        onUrlClickCallback = callback
    }

    fun setOnPageLoadedCallback(callback: ((String) -> Unit)?) {
        onPageLoadedCallback = callback
    }

    private fun notifyPageRendered() {
        val requestId = pageRenderRequestCounter.incrementAndGet()
        pendingPageRenderRequest.set(requestId)
        postDelayed({
            completePageRenderRequest(requestId, PAGE_RENDER_SOURCE_TIMEOUT)
        }, PAGE_RENDER_FALLBACK_TIMEOUT)
        postVisualStateCallback(requestId.toLong(), object : VisualStateCallback() {
            override fun onComplete(requestId: Long) {
                completePageRenderRequest(requestId.toInt(), PAGE_RENDER_SOURCE_VISUAL_STATE)
            }
        })
    }

    private fun completePageRenderRequest(requestId: Int, source: String) {
        if (!pendingPageRenderRequest.compareAndSet(requestId, null)) {
            return
        }
        Logger.d(this, "[HTML] Web page render completed with source=$source")
        onPageLoadedCallback?.invoke(source)
    }

    internal fun createLocalResourceResponse(url: String): WebResourceResponse? {
        val localResource = LocalResourceUrlMapper.parse(url) ?: return null
        val component = Exponea.getComponent()
        if (component == null) {
            Logger.e(this, "[HTML] Local resource cannot be served, SDK is not initialized")
            return null
        }
        val resourceFile = when (localResource.type) {
            LocalResourceUrlMapper.ResourceType.IMAGE -> component.drawableCache.getFile(localResource.originalUrl)
            LocalResourceUrlMapper.ResourceType.FONT -> component.fontCache.getFontFile(localResource.originalUrl)
        }
        if (resourceFile == null || !resourceFile.exists()) {
            Logger.e(this, "[HTML] Local resource is missing from cache: ${localResource.originalUrl}")
            return null
        }
        Logger.d(
            this,
            "[HTML] Serving local ${localResource.type.name.lowercase()} resource from cache: " +
                localResource.originalUrl
        )
        return runCatching {
            // HTML is loaded with a null base URL (opaque origin), so CORS-mode requests
            // such as @font-face need an explicit Access-Control-Allow-Origin header
            WebResourceResponse(
                detectMimeType(resourceFile, localResource),
                null,
                200,
                "OK",
                mapOf("Access-Control-Allow-Origin" to "*"),
                FileInputStream(resourceFile)
            )
        }.getOrElse {
            Logger.e(this, "[HTML] Local resource cannot be opened: ${localResource.originalUrl}", it)
            null
        }
    }

    internal fun createResourceResponse(url: String): WebResourceResponse? {
        createLocalResourceResponse(url)?.let {
            return it
        }
        if (url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)) {
            Logger.w(this, "[HTML] Blocking external resource request from WebView: $url")
            return WebResourceResponse(
                "text/plain",
                "UTF-8",
                ByteArrayInputStream(ByteArray(0))
            )
        }
        return null
    }

    private fun detectMimeType(
        resourceFile: File,
        localResource: LocalResourceUrlMapper.LocalResource
    ): String {
        return runCatching {
            BufferedInputStream(FileInputStream(resourceFile)).use {
                URLConnection.guessContentTypeFromStream(it)
            }
        }.getOrNull()
            ?: URLConnection.guessContentTypeFromName(localResource.originalUrl)
            ?: URLConnection.guessContentTypeFromName(resourceFile.name)
            ?: when (localResource.type) {
                LocalResourceUrlMapper.ResourceType.IMAGE -> "image/png"
                LocalResourceUrlMapper.ResourceType.FONT -> "application/font"
            }
    }

    /**
     * Replaces loaded HTML content by blank page. Does nothing if there is no HTML content to clear:
     * `skipNextPageLoad` is able to hide only a single load of blank page, another one would keep it active
     * and content-ready callback of next HTML content would be skipped.
     */
    fun clearContent() {
        if (loadedHtmlCrc.getAndSet(0) == 0) {
            Logger.v(this, "[HTML] No HTML content to clear, skipping blank reset page")
            return
        }
        skipNextPageLoad = true
        loadUrl("about:blank")
    }
}
