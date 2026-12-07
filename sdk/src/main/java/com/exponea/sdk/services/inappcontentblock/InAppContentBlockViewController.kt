package com.exponea.sdk.services.inappcontentblock

import com.exponea.sdk.Exponea
import com.exponea.sdk.models.HtmlActionType
import com.exponea.sdk.models.InAppContentBlock
import com.exponea.sdk.models.InAppContentBlockAction
import com.exponea.sdk.models.InAppContentBlockActionType
import com.exponea.sdk.models.InAppContentBlockActionType.BROWSER
import com.exponea.sdk.models.InAppContentBlockActionType.CLOSE
import com.exponea.sdk.models.InAppContentBlockActionType.DEEPLINK
import com.exponea.sdk.models.InAppContentBlockCallback
import com.exponea.sdk.models.InAppContentBlockPlaceholderConfiguration
import com.exponea.sdk.models.InAppContentBlockType.HTML
import com.exponea.sdk.models.InAppContentBlockType.NATIVE
import com.exponea.sdk.models.InAppContentBlockType.NOT_DEFINED
import com.exponea.sdk.models.InAppContentBlockType.UNKNOWN
import com.exponea.sdk.repository.DrawableCache
import com.exponea.sdk.repository.FontCache
import com.exponea.sdk.repository.HtmlNormalizedCache
import com.exponea.sdk.telemetry.model.TelemetryEvent
import com.exponea.sdk.util.ExponeaGson
import com.exponea.sdk.util.HtmlNormalizer
import com.exponea.sdk.util.HtmlNormalizer.HtmlNormalizerConfig
import com.exponea.sdk.util.HtmlNormalizer.NormalizedResult
import com.exponea.sdk.util.Logger
import com.exponea.sdk.util.logOnException
import com.exponea.sdk.util.runOnBackgroundThread
import com.exponea.sdk.util.runOnMainThread
import com.exponea.sdk.view.InAppContentBlockPlaceholderView
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal open class InAppContentBlockViewController(
    internal val placeholderId: String,
    private val config: InAppContentBlockPlaceholderConfiguration,
    private val imageCache: DrawableCache,
    private val fontCache: FontCache,
    private val htmlCache: HtmlNormalizedCache,
    private val actionDispatcher: InAppContentBlockActionDispatcher,
    private val dataLoader: InAppContentBlockDataLoader,
    internal var behaviourCallback: InAppContentBlockCallback
) {

    private companion object {
        private const val RENDER_PROCESS_GONE_ERROR = "WebView render process gone"
    }

    internal lateinit var view: InAppContentBlockPlaceholderView
    @Volatile private var isViewAttachedToWindow: Boolean = false
    private val stateLock = Any()
    private var contentLoaded: AtomicBoolean = AtomicBoolean(false)
    private val messageShown: AtomicBoolean = AtomicBoolean(false)
    private val lastTrackedMessageId: AtomicReference<String?> = AtomicReference(null)
    private val renderTrackingPending: AtomicBoolean = AtomicBoolean(false)
    private val renderInstanceSequence = AtomicLong(0)
    private val controllerInstanceId = Integer.toHexString(System.identityHashCode(this))
    private var lastRenderedNormalizedHtml: String? = null
    /**
     * HTML that was rendered while WebView render process crashed repeatedly.
     * It is not loaded into WebView again, as one such content may kill WebViews of whole application.
     */
    private var renderFailedNormalizedHtml: String? = null
    private var activeRenderInstanceId: String? = null
    internal var assignedHtmlContent: NormalizedResult? = null
    internal var assignedMessage: InAppContentBlock? = null
    /**
     * Standalone placeholder picks next content block after action. Carousel decides what to show by itself,
     * reloading here would race with carousel rebinding this view to another content block.
     */
    internal var reloadAfterAction: Boolean = true

    internal fun onUrlClick(url: String) {
        Logger.i(this, "InAppCB: Placeholder $placeholderId is clicked for action $url")
        val action = parseInAppContentBlockAction(url)
        val message = synchronized(stateLock) { assignedMessage }
        if (action == null || message == null) {
            Logger.e(
                this,
                "InAppCB: Placeholder $placeholderId has invalid state - action or message is invalid"
            )
            val errorMessage = "Invalid action definition"
            actionDispatcher.onError(placeholderId, message, errorMessage)
            kotlin.runCatching {
                behaviourCallback.onError(placeholderId, message, errorMessage)
            }.logOnException()
            return
        }
        if (action.type == CLOSE) {
            Logger.i(this, "InAppCB: Placeholder $placeholderId is closed by user")
            actionDispatcher.onClose(placeholderId, message)
            kotlin.runCatching {
                behaviourCallback.onCloseClicked(placeholderId, message)
            }.logOnException()
        } else {
            Logger.i(
                this,
                "InAppCB: Placeholder $placeholderId action detected with type ${action.type}"
            )
            actionDispatcher.onAction(placeholderId, message, action)
            kotlin.runCatching {
                behaviourCallback.onActionClicked(placeholderId, message, action)
            }.logOnException()
        }
        if (reloadAfterAction) {
            reloadContent()
        }
    }

    private fun reloadContent() {
        Logger.i(this, "InAppCB: Placeholder $placeholderId is reloading for next content block")
        cleanUp()
        loadContent(true)
    }

    private fun parseInAppContentBlockAction(url: String): InAppContentBlockAction? {
        val htmlAction = synchronized(stateLock) {
            assignedHtmlContent?.findActionInfoByUrl(url)
        }
        if (htmlAction == null) {
            Logger.e(this, "InAppCB: Placeholder $placeholderId has invalid state - action is invalid")
            return null
        }
        return InAppContentBlockAction(
            type = detectActionType(htmlAction.actionType),
            name = htmlAction.buttonText,
            url = htmlAction.actionUrl
        )
    }

    private fun detectActionType(from: HtmlActionType): InAppContentBlockActionType {
        return when (from) {
            HtmlActionType.DEEPLINK -> DEEPLINK
            HtmlActionType.BROWSER -> BROWSER
            HtmlActionType.CLOSE -> CLOSE
        }
    }

    fun loadContent(requiresAttachedView: Boolean) {
        if (Exponea.isStopped) {
            Logger.e(this, "In-app content blocks UI is unavailable, SDK is stopping")
            return
        }
        val renderSequence = renderInstanceSequence.incrementAndGet()
        val renderInstanceId = "$controllerInstanceId-$renderSequence"
        runOnBackgroundThread {
            Logger.i(this, "Loading InApp Content Block for placeholder $placeholderId")
            val loadedMessage = dataLoader.loadContent(placeholderId)
            loadedMessage?.let {
                InAppContentBlockTiming.log(
                    contentBlockId = it.id,
                    source = InAppContentBlockTiming.RequestSource.CONTENT_LOADED,
                    contentBlockName = it.name,
                    properties = mapOf("renderInstanceId" to renderInstanceId)
                )
            }
            val normalizedHtml = normalizeHtmlIfPossible(loadedMessage, renderInstanceId)
            val contentChanged = hasRenderableContentChanged(loadedMessage, normalizedHtml)
            if (contentLoaded.get() && messageShown.get() && !contentChanged) {
                Logger.d(
                    this,
                    "InAppCB: Placeholder $placeholderId content is unchanged, skipping redundant load"
                )
                return@runOnBackgroundThread
            }
            val isLatestLoad = synchronized(stateLock) {
                // Loads run concurrently; a slower, older load must not overwrite a newer assignment.
                if (renderSequence != renderInstanceSequence.get()) {
                    false
                } else {
                    assignedMessage = loadedMessage
                    assignedHtmlContent = normalizedHtml
                    activeRenderInstanceId = renderInstanceId
                    true
                }
            }
            if (!isLatestLoad) {
                Logger.d(
                    this,
                    "InAppCB: Placeholder $placeholderId load $renderInstanceId is outdated, skipping"
                )
                return@runOnBackgroundThread
            }
            renderTrackingPending.set(true)
            contentLoaded.set(true)
            if (contentChanged) {
                messageShown.set(false)
                lastTrackedMessageId.set(null)
            }
            if (isViewAttachedToWindow || !requiresAttachedView) {
                Logger.d(
                    this,
                    """
                    InAppCB: Placeholder $placeholderId attached to window ($isViewAttachedToWindow), showing message
                    """.trimIndent()
                )
                val (currentAssignedMessage, currentRenderInstanceId) = synchronized(stateLock) {
                    assignedMessage to activeRenderInstanceId
                }
                showMessage(
                    currentAssignedMessage,
                    currentRenderInstanceId,
                    allowDetachedRender = !requiresAttachedView
                )
            } else {
                Logger.d(
                    this,
                    "InAppCB: Placeholder $placeholderId not attached to window, will be shown on next attach"
                )
            }
        }
    }

    private fun hasRenderableContentChanged(
        loadedMessage: InAppContentBlock?,
        normalizedHtml: NormalizedResult?
    ): Boolean {
        if (!contentLoaded.get()) {
            return true
        }
        val currentMessage = synchronized(stateLock) { assignedMessage }
        if (currentMessage?.id != loadedMessage?.id) {
            return true
        }
        if (currentMessage?.contentType != loadedMessage?.contentType) {
            return true
        }
        val currentAssignedHtml = synchronized(stateLock) { assignedHtmlContent }
        return currentAssignedHtml?.html != normalizedHtml?.html
    }

    private fun normalizeHtmlIfPossible(
        message: InAppContentBlock?,
        renderInstanceId: String
    ): NormalizedResult? {
        val htmlContent = message?.htmlContent
        if (message == null || message.contentType != HTML || htmlContent == null) {
            message?.let {
                InAppContentBlockTiming.log(
                    contentBlockId = it.id,
                    source = InAppContentBlockTiming.RequestSource.NORMALIZATION_FINISHED,
                    contentBlockName = it.name,
                    normalizationMode = InAppContentBlockTiming.NormalizationMode.NOT_HTML,
                    properties = mapOf("renderInstanceId" to renderInstanceId)
                )
            }
            return null
        }
        Logger.d(this, "InAppCB: Normalizing HTML content of message ${message.id}")
        var normalizationMode = InAppContentBlockTiming.NormalizationMode.CACHE_HIT
        var normalizedHtml = htmlCache.get(message.id, htmlContent)
        if (normalizedHtml == null || !normalizedHtml.valid) {
            normalizationMode = InAppContentBlockTiming.NormalizationMode.CACHE_MISS
            Logger.d(this, "InAppCB: No html cache for message ${message.id}, creating new")
            val normalizer = HtmlNormalizer(
                imageCache = imageCache,
                fontCache = fontCache,
                originalHtml = htmlContent
            )
            val normalizedResult = normalizer.normalize(HtmlNormalizerConfig(
                makeResourcesOffline = true,
                ensureCloseButton = false
            ))
            htmlCache.set(message.id, htmlContent, normalizedResult)
            normalizedHtml = normalizedResult
            if (!normalizedResult.valid) {
                normalizationMode = InAppContentBlockTiming.NormalizationMode.INVALID
            }
        } else {
            Logger.d(
                this,
                "InAppCB: Using already normalized HTML content of message ${message.id} from cache"
            )
        }
        InAppContentBlockTiming.log(
            contentBlockId = message.id,
            source = InAppContentBlockTiming.RequestSource.NORMALIZATION_FINISHED,
            contentBlockName = message.name,
            normalizationMode = normalizationMode,
            properties = mapOf("renderInstanceId" to renderInstanceId)
        )
        return normalizedHtml
    }

    private fun showMessage(
        message: InAppContentBlock?,
        renderInstanceId: String?,
        allowDetachedRender: Boolean = false
    ) {
        if (!messageShown.compareAndSet(false, true)) {
            Logger.d(
                this,
                "InAppCB: Placeholder $placeholderId message already shown, skipping duplicate showMessage call"
            )
            return
        }
        if (message == null) {
            Logger.i(this, "InAppCB: No message found for placeholder $placeholderId")
            finishRenderIfActive(
                renderInstanceId,
                viewUpdate = { view.showNoContent(renderInstanceId) }
            ) {
                runCatching {
                    behaviourCallback.onNoMessageFound(placeholderId)
                }.logOnException()
            }
            return
        }
        Logger.i(this, "InAppCB: Message ${message.id} going to be shown for placeholder $placeholderId")
        Exponea.telemetry?.reportEvent(TelemetryEvent.CONTENT_BLOCK_SHOWN, hashMapOf(
            "type" to "static",
            "messageId" to message.id,
            "placeholders" to ExponeaGson.instance.toJson(message.placeholders)
        ))
        when (message.contentType) {
            HTML -> showHtmlContent(message, renderInstanceId, allowDetachedRender)
            NATIVE -> showNativeContent(renderInstanceId)
            UNKNOWN -> showNoContent(renderInstanceId)
            NOT_DEFINED -> showNoContent(renderInstanceId)
        }
    }

    private fun showNativeContent(renderInstanceId: String?) {
        Logger.e(this, "InAppCB: Upgrade SDK!!! Native InApp Content Blocks are not supported here")
        // !!! Dont produce onError event
        showNoContent(renderInstanceId)
    }

    private fun showNoContent(renderInstanceId: String?) {
        Logger.i(this, "InAppCB: No message content for placeholder $placeholderId")
        finishRenderIfActive(
            renderInstanceId,
            viewUpdate = { view.showNoContent(renderInstanceId) }
        ) { message ->
            actionDispatcher.onNoContent(placeholderId, message)
            if (message == null) {
                Logger.i(this, "InAppCB: No message content for placeholder $placeholderId")
                runCatching {
                    behaviourCallback.onNoMessageFound(placeholderId)
                }.logOnException()
            } else {
                // possibility of AB testing
                Logger.i(this, "InAppCB: Message with empty content found for placeholder $placeholderId")
                runCatching {
                    behaviourCallback.onMessageShown(placeholderId, message)
                }.logOnException()
            }
        }
    }

    private fun showHtmlContent(
        message: InAppContentBlock,
        renderInstanceId: String?,
        allowDetachedRender: Boolean
    ) {
        runOnBackgroundThread {
            if (!isViewAttachedToWindow && !allowDetachedRender) {
                Logger.d(this, "InAppCB: Placeholder $placeholderId view not attached, skipping HTML load")
                messageShown.set(false)
                return@runOnBackgroundThread
            }
            Logger.i(this, "InAppCB: Loading HTML content for placeholder $placeholderId")
            val htmlContent = message.htmlContent
            if (htmlContent.isNullOrEmpty()) {
                // possible AB testing
                Logger.i(this, "InAppCB: No HTML content provided for message ${message.id}")
                showNoContent(renderInstanceId)
                return@runOnBackgroundThread
            }
            val normalizedHtml = synchronized(stateLock) { assignedHtmlContent?.html }
            if (normalizedHtml.isNullOrEmpty()) {
                // htmlContent is non-null, normalized HTML has to be prepared; otherwise htmlContent is invalid
                Logger.e(this, "InAppCB: HTML content for message ${message.id} is invalid")
                showError(message, "Invalid HTML or empty", renderInstanceId)
                return@runOnBackgroundThread
            }
            if (synchronized(stateLock) { renderFailedNormalizedHtml == normalizedHtml }) {
                // error has been reported already when render process was gone
                Logger.w(
                    this,
                    "InAppCB: HTML content for message ${message.id} is skipped, $RENDER_PROCESS_GONE_ERROR"
                )
                finishRenderIfActive(
                    renderInstanceId,
                    viewUpdate = { view.showNoContent(renderInstanceId) }
                ) {}
                return@runOnBackgroundThread
            }
            Logger.i(this, "InAppCB: HTML content for placeholder $placeholderId is valid")
            InAppContentBlockTiming.log(
                contentBlockId = message.id,
                source = InAppContentBlockTiming.RequestSource.DISPLAY_STARTED,
                contentBlockName = message.name,
                properties = mapOf("renderInstanceId" to renderInstanceId)
            )
            runOnMainThread {
                if (!isViewAttachedToWindow && !allowDetachedRender) {
                    Logger.d(this, "InAppCB: Placeholder $placeholderId view detached before render, skipping")
                    messageShown.set(false)
                    return@runOnMainThread
                }
                if (!isRenderActive(renderInstanceId)) {
                    Logger.d(this, "InAppCB: Placeholder $placeholderId render $renderInstanceId is outdated, skipping")
                    return@runOnMainThread
                }
                val shouldShowExisting = synchronized(stateLock) {
                    if (lastRenderedNormalizedHtml == normalizedHtml) {
                        true
                    } else {
                        lastRenderedNormalizedHtml = normalizedHtml
                        false
                    }
                }
                if (shouldShowExisting) {
                    view.showExistingContent(renderInstanceId)
                } else {
                    view.showHtmlContent(normalizedHtml, renderInstanceId)
                }
                // Track only what has really been rendered; skipped (outdated/detached) render must not
                // mark message as displayed, otherwise frequency (ONLY_ONCE, ONCE_PER_VISIT) would hide it
                runOnBackgroundThread {
                    trackMessageShown(message)
                }
            }
        }
    }

    private fun trackMessageShown(message: InAppContentBlock) {
        if (lastTrackedMessageId.getAndSet(message.id) != message.id) {
            actionDispatcher.onShown(placeholderId, message)
            runCatching {
                behaviourCallback.onMessageShown(placeholderId, message)
            }.logOnException()
        }
    }

    private fun showError(
        message: InAppContentBlock,
        errorMessage: String,
        renderInstanceId: String?
    ) {
        Logger.e(
            this,
            "InAppCB: Content for placeholder $placeholderId cannot be shown because of: $errorMessage"
        )
        finishRenderIfActive(
            renderInstanceId,
            viewUpdate = { view.showNoContent(renderInstanceId) }
        ) {
            actionDispatcher.onError(placeholderId, message, errorMessage)
            runCatching {
                behaviourCallback.onError(placeholderId, message, errorMessage)
            }.logOnException()
        }
    }

    /**
     * Applies view update and then side effects (tracking, callbacks) only if render is still active.
     * Outdated render (newer load or clean up meanwhile) must not track nor notify anything.
     * Side effects receive message assigned to that render.
     */
    private inline fun finishRenderIfActive(
        renderInstanceId: String?,
        crossinline viewUpdate: () -> Unit,
        crossinline sideEffects: (assignedMessage: InAppContentBlock?) -> Unit
    ) {
        runOnMainThread {
            val (active, message) = synchronized(stateLock) {
                (activeRenderInstanceId == renderInstanceId) to assignedMessage
            }
            if (!active) {
                Logger.d(this, "InAppCB: Placeholder $placeholderId render $renderInstanceId is outdated, skipping")
                return@runOnMainThread
            }
            viewUpdate()
            // Callbacks are invoked on background thread, as integrators may expect
            runOnBackgroundThread {
                sideEffects(message)
            }
        }
    }

    private fun isRenderActive(renderInstanceId: String?): Boolean = synchronized(stateLock) {
        activeRenderInstanceId == renderInstanceId
    }

    /**
     * Drops assigned content and invalidates any load or render still in progress.
     * Used also by carousel when its view holder is recycled for another content block.
     */
    internal fun cleanUp() {
        Logger.d(this, "InAppCB: Clean up for placeholder $placeholderId")
        // invalidates any load still in progress
        renderInstanceSequence.incrementAndGet()
        contentLoaded.set(false)
        messageShown.set(false)
        lastTrackedMessageId.set(null)
        renderTrackingPending.set(false)
        synchronized(stateLock) {
            lastRenderedNormalizedHtml = null
            assignedMessage = null
            assignedHtmlContent = null
            activeRenderInstanceId = null
        }
    }

    fun onViewAttachedToWindow() {
        isViewAttachedToWindow = true
        if (Exponea.isStopped) {
            Logger.e(this, "In-app content blocks UI is unavailable, SDK is stopping")
            return
        }
        if (contentLoaded.get()) {
            Logger.d(
                this,
                """
                InAppCB: Placeholder $placeholderId view attached to window, content is loaded, going to show content
                """.trimIndent()
            )
            val (currentAssignedMessage, currentRenderInstanceId) = synchronized(stateLock) {
                assignedMessage to activeRenderInstanceId
            }
            showMessage(currentAssignedMessage, currentRenderInstanceId)
        } else if (config.defferedLoad) {
            Logger.d(
                this,
                """
                InAppCB: Placeholder $placeholderId view attached to window, content needs to be loaded
                """.trimIndent()
            )
            loadContent(true)
        }
    }

    /**
     * Called by view after its WebView has been replaced because WebView render process was gone.
     * New WebView is empty so render cache is dropped and already rendered content is rendered again.
     * [mayRecover] is asked only if there is rendered content to recover. If it returns false (render process
     * is gone repeatedly), rendered content is reported as error and is not rendered again now.
     * Such content is not rendered by this placeholder anymore only if render process crashed ([didCrash]).
     * Render process killed by system (to reclaim memory) is not a fault of content, so it is rendered
     * again by next load or attach.
     */
    internal fun onWebViewRecreated(didCrash: Boolean, mayRecover: () -> Boolean) {
        val (renderedHtml, currentAssignedMessage, currentRenderInstanceId) = synchronized(stateLock) {
            val renderedHtml = lastRenderedNormalizedHtml
            lastRenderedNormalizedHtml = null
            Triple(renderedHtml, assignedMessage, activeRenderInstanceId)
        }
        if (renderedHtml == null) {
            // No content (nothing to recover, callbacks must not be repeated) or render is still on its way
            // to main thread (it loads HTML into new WebView by itself) or view is detached (renders on attach)
            Logger.d(this, "InAppCB: Placeholder $placeholderId WebView recreated, it had no rendered content")
            return
        }
        val recoverContent = mayRecover()
        if (!recoverContent) {
            if (didCrash) {
                synchronized(stateLock) {
                    renderFailedNormalizedHtml = renderedHtml
                }
            } else {
                // content is not shown now, but next load has to render it again
                messageShown.set(false)
            }
            if (currentAssignedMessage == null) {
                view.showNoContent(currentRenderInstanceId)
            } else {
                showError(currentAssignedMessage, RENDER_PROCESS_GONE_ERROR, currentRenderInstanceId)
            }
            return
        }
        messageShown.set(false)
        if (Exponea.isStopped) {
            return
        }
        if (!isViewAttachedToWindow || !contentLoaded.get()) {
            Logger.d(this, "InAppCB: Placeholder $placeholderId WebView recreated, content will be shown on attach")
            return
        }
        Logger.i(this, "InAppCB: Placeholder $placeholderId WebView recreated, showing content again")
        showMessage(currentAssignedMessage, currentRenderInstanceId)
    }

    fun onViewDetachedFromWindow() {
        isViewAttachedToWindow = false
        messageShown.set(false)
        // Placeholder reset clears WebView content; drop render cache to force real reload on next attach.
        synchronized(stateLock) {
            lastRenderedNormalizedHtml = null
        }
        // For deferred-load views (carousels), holders are recycled across different blocks.
        // Resetting contentLoaded forces loadContent() on re-attach so the controller picks up
        // the new assigned block instead of showing stale content from the previous one.
        if (config.defferedLoad) {
            contentLoaded.set(false)
        }
    }

    internal fun onContentReady(
        contentLoaded: Boolean,
        finishSource: String,
        renderInstanceId: String?
    ) {
        if (!renderTrackingPending.getAndSet(false)) {
            return
        }
        val message = synchronized(stateLock) { assignedMessage }
        val messageId = message?.id
        message?.let {
            InAppContentBlockTiming.log(
                contentBlockId = it.id,
                source = InAppContentBlockTiming.RequestSource.RENDER_FINISHED,
                contentBlockName = it.name,
                properties = mapOf(
                    "contentLoaded" to contentLoaded,
                    "finishSource" to finishSource,
                    "renderInstanceId" to renderInstanceId
                )
            )
        }
        Logger.i(
            this,
            "InAppCB: Placeholder $placeholderId render completed with contentLoaded=$contentLoaded, " +
                "finishSource=$finishSource, messageId=${messageId ?: "none"}"
        )
        val properties = hashMapOf(
            "placeholderId" to placeholderId,
            "contentLoaded" to contentLoaded.toString(),
            "finishSource" to finishSource,
            "result" to if (contentLoaded) "rendered" else "not_rendered"
        )
        messageId?.let {
            properties["messageId"] = it
        }
        Exponea.telemetry?.reportEvent(TelemetryEvent.CONTENT_BLOCK_RENDERED, properties)
    }
}
