package com.exponea.sdk.manager

import android.app.Activity
import android.content.Context
import com.exponea.sdk.Exponea
import com.exponea.sdk.manager.TrackingConsentManager.MODE.CONSIDER_CONSENT
import com.exponea.sdk.models.Constants
import com.exponea.sdk.models.CustomerIds
import com.exponea.sdk.models.DeviceProperties
import com.exponea.sdk.models.Event
import com.exponea.sdk.models.EventType
import com.exponea.sdk.models.ExportedEvent
import com.exponea.sdk.models.FetchError
import com.exponea.sdk.models.FlushMode
import com.exponea.sdk.models.InAppMessage
import com.exponea.sdk.models.InAppMessageButton
import com.exponea.sdk.models.InAppMessageButtonType.BROWSER
import com.exponea.sdk.models.InAppMessageButtonType.DEEPLINK
import com.exponea.sdk.models.InAppMessagePayloadButton
import com.exponea.sdk.models.InAppMessageType
import com.exponea.sdk.repository.CustomerIdsRepository
import com.exponea.sdk.repository.DrawableCache
import com.exponea.sdk.repository.FontCache
import com.exponea.sdk.repository.InAppMessageDisplayStateRepository
import com.exponea.sdk.repository.InAppMessagesCache
import com.exponea.sdk.repository.InAppMessagesETagStore
import com.exponea.sdk.services.ExponeaContextProvider
import com.exponea.sdk.services.IntegrationConfigFactory
import com.exponea.sdk.style.InAppRichstylePayloadBuilder
import com.exponea.sdk.telemetry.model.TelemetryEvent
import com.exponea.sdk.util.ExponeaGson
import com.exponea.sdk.util.GdprTracking
import com.exponea.sdk.util.HtmlNormalizer
import com.exponea.sdk.util.Logger
import com.exponea.sdk.util.UrlOpener
import com.exponea.sdk.util.buildCustomerIdsCacheKey
import com.exponea.sdk.util.currentTimeSeconds
import com.exponea.sdk.util.ensureOnBackgroundThread
import com.exponea.sdk.util.ensureOnMainThread
import com.exponea.sdk.util.runOnBackgroundThread
import com.exponea.sdk.view.InAppMessagePresenter
import java.security.MessageDigest
import java.util.Collections
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal data class InAppMessageShowRequest(
    val eventType: String,
    val properties: Map<String, Any?>,
    val eventTimestamp: Double,
    val requestedAt: Long,
    val customerIds: HashMap<String, String?>
)
internal class InAppMessageManagerImpl(
    private val customerIdsRepository: CustomerIdsRepository,
    private val inAppMessagesCache: InAppMessagesCache,
    private val fetchManager: FetchManager,
    private val displayStateRepository: InAppMessageDisplayStateRepository,
    private val drawableCache: DrawableCache,
    private val fontCache: FontCache,
    private val presenter: InAppMessagePresenter,
    private val eventManager: TrackingConsentManager,
    private val integrationConfigFactory: IntegrationConfigFactory,
    private val etagStore: InAppMessagesETagStore,
    private val offlineEnabled: Boolean = false
) : InAppMessageManager {
    companion object {
        const val REFRESH_CACHE_AFTER = 1000 * 60 * 30 // when session is started and cache is older than this, refresh
        const val MAX_PENDING_MESSAGE_AGE = 1000 * 3 // time window to show pending message after preloading
        const val MAX_RETRY_COUNT = 3 // message fetch retry count for failure
        const val MAX_PAYLOAD_SHOW_DELAY = 1000 * 10 // time window to show a message whose content is loaded on demand
    }

    private var isLoading = false
    private var pendingShowRequestsMap: Map<String, InAppMessageShowRequest> = mutableMapOf()
    internal var pendingShowRequests: List<InAppMessageShowRequest>
        get() {
            return pendingShowRequestsMap.values.toList()
        }
        set(value) {
            pendingShowRequestsMap = value
                .sortedBy { it.eventTimestamp }
                .associateBy { it.eventType }
        }
    private val inAppUiPayloadBuilder = InAppRichstylePayloadBuilder(drawableCache, fontCache)
    /** Render bodies are deliberately separate from the persisted summary catalog. */
    private val payloadCache = ConcurrentHashMap<String, InAppMessage>()
    /**
     * Token of the message content load in progress, null when none runs. Only one content is loaded at a time,
     * another show request is dropped meanwhile. A load releases only its own token, so a load dropped by [clear]
     * cannot release a newer one.
     */
    private val payloadLoad = AtomicReference<Any?>(null)
    /** Catalog entries the server returned no payload for (customer filter), keyed as [payloadCache]. */
    private val ineligibleMessages: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    private var sessionStartDate = Date()

    /**
     * Guards messages cache together with ETag store. There is only one cache for all customers,
     * so store has to keep only ETag of messages that are in cache.
     */
    private val cachedMessagesLock = Any()

    override fun reload(callback: ((Result<Unit>) -> Unit)?) {
        reload(
            customerIdsRepository.get().toHashMap(),
            callback,
            0
        )
    }

    /**
     * A catalog reload that is running. Further [reload] calls for the same customer join it instead of
     * starting another fetch, and their callbacks are completed with its result.
     */
    private class RunningReload(val customerIds: HashMap<String, String?>) {
        val joinedCallbacks = mutableListOf<(Result<Unit>) -> Unit>()
    }

    private val runningReloadLock = Any()
    private var runningReload: RunningReload? = null

    internal fun reload(
        customerIds: HashMap<String, String?>,
        callback: ((Result<Unit>) -> Unit)? = null,
        retryCount: Int = 0
    ) {
        if (retryCount > 0) {
            // Retry of a running reload, it already owns the running state
            performReload(customerIds, callback, retryCount)
            return
        }
        val reload: RunningReload
        synchronized(runningReloadLock) {
            val running = runningReload
            if (running != null && running.customerIds == customerIds) {
                Logger.d(this, "[InApp] Messages fetch is already running, waiting for its result")
                callback?.let(running.joinedCallbacks::add)
                return
            }
            reload = RunningReload(HashMap(customerIds))
            runningReload = reload
        }
        val completed = AtomicBoolean(false)
        val completion: (Result<Unit>) -> Unit = completion@{ result ->
            if (!completed.compareAndSet(false, true)) return@completion
            val joined = synchronized(runningReloadLock) {
                if (runningReload === reload) runningReload = null
                reload.joinedCallbacks.toList().also { reload.joinedCallbacks.clear() }
            }
            callback?.invoke(result)
            joined.forEach { it.invoke(result) }
        }
        try {
            performReload(customerIds, completion, retryCount)
        } catch (e: Exception) {
            completion(Result.failure(e))
            throw e
        }
    }

    private fun performReload(
        customerIds: HashMap<String, String?>,
        callback: ((Result<Unit>) -> Unit)?,
        retryCount: Int
    ) {
        if (!ExponeaContextProvider.applicationIsForeground) {
            Logger.d(
                this,
                "[InApp] Skipping messages fetch because app is not in foreground state"
            )
            callback?.invoke(Result.failure(Exception("Preloading in-app messages stopped for background state.")))
            return
        }
        if (Exponea.isStopped) {
            Logger.e(this, "In-app fetch failed, SDK is stopping")
            callback?.invoke(Result.failure(Exception("In-app fetch failed, SDK is stopping")))
            return
        }
        preloadStarted()
        val customerIdsForFetch = CustomerIds(HashMap(customerIds)).apply {
            // CustomerIds constructor removes cookie, add it back:
            cookie = customerIds[CustomerIds.COOKIE]
        }
        val integrationConfig = integrationConfigFactory.integrationConfig
        val cacheKey = buildCustomerIdsCacheKey(customerIdsForFetch.toHashMap())
        val storedEtag = etagStore.retrieve(cacheKey)
        // ETag of response is stored only together with its messages; 304 without ETag header keeps the sent one
        var responseEtag = storedEtag
        fun handleLoadedMessages(result: com.exponea.sdk.models.Result<ArrayList<InAppMessage>>) {
            if (Exponea.isStopped) {
                Logger.e(this, "In-app fetch failed, SDK is stopping")
                preloadFinished()
                callback?.invoke(Result.failure(Exception("In-app fetch failed, SDK is stopping")))
                return
            }
            trackTelemetry(result)
            val cachedMessages = result.results.filterNot(::isPermanentlyExpired)
            val isStored = synchronized(cachedMessagesLock) {
                // checked under the lock, result of a previous customer cannot overwrite messages stored meanwhile
                if (areCustomerIdsActual(customerIds)) {
                    // The catalog carries no payload revision, so payloads and eligibility
                    // are re-fetched lazily after every catalog load.
                    clearPayloadCaches()
                    inAppMessagesCache.set(cachedMessages)
                    // ETags of other customers do not describe cached messages anymore
                    etagStore.clearAll()
                    responseEtag?.let { etagStore.store(it, cacheKey) }
                    true
                } else {
                    false
                }
            }
            if (isStored) {
                Logger.d(this, "[InApp] In-app messages preloaded successfully")
                preloadOnlineResourcesAsync(messages = cachedMessages.filter(::isCurrentlyPreloadable))
                preloadFinished()
                callback?.invoke(Result.success(Unit))
            } else {
                preloadFinished()
                notifyAboutObsoleteFetch(callback)
            }
        }
        // The reload must always complete, otherwise later reloads for the same customer keep joining it
        fun completeOnException(block: () -> Unit) {
            try {
                block()
            } catch (e: Exception) {
                Logger.e(this, "[InApp] Processing in-app messages fetch result failed", e)
                preloadFinished()
                callback?.invoke(Result.failure(e))
            }
        }
        fun handleFetchFailure(it: com.exponea.sdk.models.Result<FetchError>) {
            if (Exponea.isStopped) {
                Logger.e(this, "In-app fetch failed, SDK is stopping")
                preloadFinished()
                callback?.invoke(Result.failure(Exception("In-app fetch failed, SDK is stopping")))
                return
            }
            if (retryCount < MAX_RETRY_COUNT) {
                Logger.w(this, "[InApp] Preloading in-app messages failed, going to retry")
                reload(customerIds, callback, retryCount + 1)
            } else if (areCustomerIdsActual(customerIds)) {
                Logger.e(this, "[InApp] Preloading in-app messages failed. ${it.results.message}")
                preloadFinished()
                callback?.invoke(Result.failure(Exception("Preloading in-app messages failed.")))
            } else {
                preloadFinished()
                notifyAboutObsoleteFetch(callback)
            }
        }
        fun handleNotModified() {
            val cachedMessages = synchronized(cachedMessagesLock) {
                // cache may have been written for another customer while this request was running
                val isCacheForSentEtag = storedEtag != null && etagStore.retrieve(cacheKey) == storedEtag
                if (isCacheForSentEtag && inAppMessagesCache.getTimestamp() > 0L) {
                    ArrayList(inAppMessagesCache.get())
                } else {
                    etagStore.remove(cacheKey)
                    null
                }
            }
            if (cachedMessages != null) {
                Logger.d(this, "[InApp] 304 Not Modified - using cached in-app messages")
                handleLoadedMessages(com.exponea.sdk.models.Result(true, cachedMessages))
            } else {
                Logger.d(this, "[InApp] 304 Not Modified but in-app messages cache is missing or not actual")
                handleFetchFailure(
                    com.exponea.sdk.models.Result(
                        false,
                        FetchError(null, "No cached in-app messages available for 304 response")
                    )
                )
            }
        }
        fetchManager.fetchInAppMessages(
            integrationConfig = integrationConfig,
            customerIds = customerIdsForFetch,
            etag = storedEtag,
            onNotModified = { completeOnException(::handleNotModified) },
            onEtagHeader = { etag -> responseEtag = etag },
            onSuccess = { completeOnException { handleLoadedMessages(it) } },
            onFailure = { completeOnException { handleFetchFailure(it) } },
            // Offline mode needs message content in the persisted cache, the catalog has none
            useCatalog = !offlineEnabled
        )
    }

    private fun trackTelemetry(result: com.exponea.sdk.models.Result<ArrayList<InAppMessage>>) {
        Exponea.telemetry?.reportEvent(TelemetryEvent.IN_APP_MESSAGE_FETCH, hashMapOf(
            "count" to result.results.size.toString(),
            "data" to ExponeaGson.instance.toJson(result.results.map {
                if (it.rawMessageType == null && it.isHtml == null) {
                    // Catalog entry, its type is known only after the content is loaded
                    mapOf("messageId" to it.id)
                } else {
                    mapOf(
                        "type" to it.messageType.value,
                        "isRichStyle" to it.isRichStyled,
                        "messageId" to it.id
                    )
                }
            })
        ))
    }

    private fun notifyAboutObsoleteFetch(callback: ((Result<Unit>) -> Unit)?) {
        Logger.w(this, "[InApp] In-app loading was done for obsolete customer IDs, ignoring result")
        preloadFinished()
        callback?.invoke(Result.failure(Exception("Preloading in-app messages expired.")))
    }

    private fun areCustomerIdsActual(customerIds: HashMap<String, String?>): Boolean {
        return customerIdsRepository.get().toHashMap() == customerIds
    }

    private fun payloadCacheScope(customerIds: HashMap<String, String?>): String {
        val rawScope = "${integrationConfigFactory.integrationConfig}|${buildCustomerIdsCacheKey(customerIds)}"
        return MessageDigest.getInstance("SHA-256").digest(rawScope.toByteArray())
            .joinToString("") { "%02x".format(it) } + "|"
    }

    private fun clearPayloadCaches() {
        payloadCache.clear()
        ineligibleMessages.clear()
    }

    internal fun preloadStarted() {
        isLoading = true
    }

    internal fun preloadFinished() {
        isLoading = false
    }

    internal fun detectReloadMode(
        eventType: EventType,
        timestamp: Double,
        properties: Map<String, Any>
    ): ReloadMode {
        if (!ExponeaContextProvider.applicationIsForeground) {
            Logger.d(
                this,
                "[InApp] Skipping messages fetch for type $eventType because app is not in foreground state"
            )
            return ReloadMode.STOP
        }
        if (Exponea.isStopped) {
            Logger.d(this, "[InApp] Skipping messages fetch for type $eventType because SDK is stopping")
            return ReloadMode.STOP
        }
        if (eventType == EventType.PUSH_DELIVERED ||
            eventType == EventType.PUSH_OPENED ||
            eventType == EventType.SESSION_END
        ) {
            Logger.d(
                this,
                "[InApp] Auto-skipping messages fetch for type $eventType"
            )
            return ReloadMode.SHOW
        }
        if (eventType == EventType.TRACK_CUSTOMER) {
            Logger.d(this, "[InApp] Forcing messages fetch for type $eventType")
            return ReloadMode.FETCH_AND_SHOW
        }
        if (isInAppShowEvent(eventType, properties)) {
            Logger.d(this, "[InApp] Skipping messages process for In-app show event")
            return ReloadMode.STOP
        }
        if (isLoading) {
            Logger.d(
                this,
                "[InApp] Skipping messages fetch for type $eventType because of running fetch"
            )
            return ReloadMode.STOP
        }
        val cacheExpired = (inAppMessagesCache.getTimestamp() + REFRESH_CACHE_AFTER) < timestamp
        if (cacheExpired) {
            Logger.d(
                this,
                "[InApp] Loading messages fetch for type $eventType because cache expires"
            )
            return ReloadMode.FETCH_AND_SHOW
        }
        Logger.d(
            this,
            "[InApp] Skipping messages fetch for type $eventType because cache is valid"
        )
        return ReloadMode.SHOW
    }

    private fun isInAppShowEvent(eventType: EventType, properties: Map<String, Any>): Boolean {
        return eventType == EventType.BANNER && properties["action"] == "show"
    }

    override fun sessionStarted(sessionStartDate: Date) {
        Logger.d(this, "[InApp] Updating session start value to $sessionStartDate")
        this.sessionStartDate = sessionStartDate
    }

    private fun isPermanentlyExpired(message: InAppMessage): Boolean {
        val dateFilter = message.dateFilter
        return dateFilter.enabled &&
            dateFilter.toDate != null &&
            dateFilter.toDate < System.currentTimeMillis() / 1000
    }

    private fun isCurrentlyPreloadable(message: InAppMessage): Boolean {
        return !isPermanentlyExpired(message) &&
            message.applyFrequencyFilter(displayStateRepository.get(message), sessionStartDate)
    }

    private fun collectResourceUrls(messages: List<InAppMessage>): HtmlNormalizer.ResourceUrls {
        return messages.fold(HtmlNormalizer.ResourceUrls()) { urls, message ->
            val messageUrls = collectResourceUrls(message)
            HtmlNormalizer.ResourceUrls(
                images = urls.images + messageUrls.images,
                fonts = urls.fonts + messageUrls.fonts
            )
        }
    }

    private fun collectResourceUrls(message: InAppMessage): HtmlNormalizer.ResourceUrls {
        val imageUrls = mutableSetOf<String>()
        val fontUrls = mutableSetOf<String>()
        message.payloadHtml?.let { html ->
            val htmlUrls = HtmlNormalizer(drawableCache, fontCache, html).collectResourceUrls()
            imageUrls.addAll(htmlUrls.images)
            fontUrls.addAll(htmlUrls.fonts)
        }
        message.payload?.let { payload ->
            payload.imageUrl?.takeIf { it.isNotBlank() }?.let(imageUrls::add)
            payload.closeButtonIconUrl?.takeIf { it.isNotBlank() }?.let(imageUrls::add)
            payload.titleFontUrl?.takeIf { it.isNotBlank() }?.let(fontUrls::add)
            payload.bodyFontUrl?.takeIf { it.isNotBlank() }?.let(fontUrls::add)
            payload.buttons?.mapNotNull { it.fontUrl?.takeIf(String::isNotBlank) }?.let(fontUrls::addAll)
        }
        return HtmlNormalizer.ResourceUrls(imageUrls, fontUrls)
    }

    internal fun pickPendingMessage(): Pair<InAppMessageShowRequest, InAppMessage>? {
        synchronized(this) {
            // collect messages by pending requests
            val currentCustomerIds = customerIdsRepository.get().toHashMap()
            val pendingMessages: List<Pair<InAppMessageShowRequest, InAppMessage>> = pendingShowRequests
                // if any In-app is shown, pick is meaningless
                .filter {
                    val isOtherMsgPresenting = !presenter.isPresenting()
                    if (!isOtherMsgPresenting) {
                        Logger.d(
                            this,
                            "[InApp] Show request ${it.eventType} skipped, another In-app message is shown"
                        )
                    }
                    return@filter isOtherMsgPresenting
                }
                // show request lifetime
                .filter {
                    val requestTimeStillValid = it.requestedAt + MAX_PENDING_MESSAGE_AGE > System.currentTimeMillis()
                    if (!requestTimeStillValid) {
                        Logger.d(
                            this,
                            "[InApp] Show request ${it.eventType} has time-outed"
                        )
                    }
                    return@filter requestTimeStillValid
                }
                // show request meant for current customer
                .filter {
                    val customerStillValid = it.customerIds == currentCustomerIds
                    if (!customerStillValid) {
                        Logger.d(
                            this,
                            "[InApp] Show request ${it.eventType} has been created for different customer"
                        )
                    }
                    return@filter customerStillValid
                }
                // message filter
                .mapNotNull { request ->
                    val topMessageForRequest = findMessagesByFilter(
                        request.eventType,
                        request.properties,
                        request.eventTimestamp
                    ).randomOrNull()
                    Logger.i(
                        this, "[InApp] Picking top message '${topMessageForRequest?.name ?: "none"}'" +
                        " for eventType ${request.eventType}"
                    )
                    return@mapNotNull topMessageForRequest?.let { Pair(request, it) }
                }
            Logger.d(this, "[InApp] Clearing all show requests because messages has been selected")
            clearPendingShowRequests()
            // find messages with highest priority
            Logger.i(
                this,
                "[InApp] Got ${pendingMessages.size} messages available to show." +
                    " ${pendingMessages.map { it.second.name }}"
            )
            val highestPriorityFound = pendingMessages.maxOfOrNull { it.second.priority ?: 0 } ?: 0
            val prioritizedMessages = pendingMessages.filter { (it.second.priority ?: 0) >= highestPriorityFound }
            // return random from priority messages or top priority message for single
            val topMessage = prioritizedMessages.randomOrNull()
            Logger.i(
                this,
                "[InApp] Picking top message '${topMessage?.second?.name ?: "none"}' to be shown."
            )
            return topMessage
        }
    }

    override fun findMessagesByFilter(
        eventType: String,
        properties: Map<String, Any?>,
        timestamp: Double?
    ): List<InAppMessage> {
        var messages = inAppMessagesCache.get()
        Logger.i(
            this,
            "[InApp] Picking in-app message for eventType $eventType. " +
                "${messages.size} messages available: ${messages.map { it.name } }."
        )
        // Messages the server did not serve to this customer are skipped until the next catalog load
        val scope = if (ineligibleMessages.isEmpty()) {
            ""
        } else {
            payloadCacheScope(customerIdsRepository.get().toHashMap())
        }
        messages = messages.filter {
                (scope + it.id) !in ineligibleMessages &&
                it.applyDateFilter(System.currentTimeMillis() / 1000) &&
                it.applyEventFilter(eventType, properties, timestamp) &&
                it.applyFrequencyFilter(displayStateRepository.get(it), sessionStartDate)
        }
        Logger.i(this,
            "[InApp] ${messages.size} messages available after filtering." +
                " Going to pick the highest priority messages."
        )
        val highestPriority = messages.mapNotNull { it.priority }.maxOrNull() ?: 0
        messages = messages.filter { (it.priority ?: 0) >= highestPriority }
        Logger.i(
            this,
            "[InApp] Got ${messages.size} messages with highest priority for eventType $eventType." +
                " ${messages.map { it.name } }"
        )
        return messages
    }

    internal fun show(message: InAppMessage) {
        if (Exponea.isStopped) {
            Logger.e(this, "In-app UI is unavailable, SDK is stopping")
            return
        }
        if (message.variantId == -1 && !message.hasPayload()) {
            Logger.i(this, "[InApp] Only logging in-app message for control group '${message.name}'")
            trackShowEvent(message)
            ensureOnMainThread {
                Exponea.inAppMessageActionCallback.inAppMessageShown(message, presenter.context)
            }
            return
        }
        if (!message.hasPayload()) {
            Logger.e(this, "[InApp] Not showing message with empty payload '${message.name}'")
            return
        }
        Logger.i(
            this,
            "[InApp] Attempting to show in-app message '${message.name}' with delay ${message.delay ?: 0}ms."
        )
        runOnBackgroundThread(message.delay ?: 0) {
            if (Exponea.isStopped) {
                Logger.e(this, "In-app UI is unavailable, SDK is stopping")
                return@runOnBackgroundThread
            }
            val htmlPayload: HtmlNormalizer.NormalizedResult?
            if (message.messageType == InAppMessageType.FREEFORM && !message.payloadHtml.isNullOrEmpty()) {
                htmlPayload = HtmlNormalizer(drawableCache, fontCache, message.payloadHtml).normalize()
            } else {
                htmlPayload = null
            }
            val uiPayload = message.payload?.let {
                if (message.isRichStyled) {
                    inAppUiPayloadBuilder.build(it)
                } else {
                    null
                }
            }
            val presented = presenter.show(
                messageType = message.messageType,
                payload = message.payload,
                uiPayload = uiPayload,
                payloadHtml = htmlPayload,
                timeout = message.timeout,
                actionCallback = { activity, button ->
                    Logger.i(this, "In-app message button clicked!")
                    displayStateRepository.setInteracted(message, Date())
                    if (Exponea.inAppMessageActionCallback.trackActions) {
                        eventManager.trackInAppMessageClick(
                            message,
                            button.text,
                            button.link,
                            CONSIDER_CONSENT
                        )
                    }
                    val buttonInfo = InAppMessageButton(button.text, button.link)
                    ensureOnMainThread {
                        Exponea.inAppMessageActionCallback.inAppMessageClickAction(
                            message,
                            buttonInfo,
                            activity
                        )
                    }
                    if (!Exponea.inAppMessageActionCallback.overrideDefaultBehavior) {
                        ensureOnMainThread {
                            processInAppMessageAction(activity, button)
                        }
                    }
                },
                dismissedCallback = { activity, userInteraction, cancelButton ->
                    if (Exponea.inAppMessageActionCallback.trackActions) {
                        eventManager.trackInAppMessageClose(
                            message,
                            cancelButton?.text,
                            userInteraction,
                            CONSIDER_CONSENT
                        )
                    }
                    val buttonInfo = cancelButton?.let {
                        InAppMessageButton(it.text, it.link)
                    }
                    ensureOnMainThread {
                        Exponea.inAppMessageActionCallback.inAppMessageCloseAction(
                            message,
                            buttonInfo,
                            userInteraction,
                            activity
                        )
                    }
                },
                failedCallback = { error ->
                    trackError(message, error)
                    ensureOnMainThread {
                        Exponea.inAppMessageActionCallback.inAppMessageError(message, error, presenter.context)
                    }
                }
            )
            presented?.let {
                ensureOnBackgroundThread {
                    trackShowEvent(message)
                }
                ensureOnMainThread {
                    Exponea.inAppMessageActionCallback.inAppMessageShown(message, presenter.context)
                }
            }
        }
    }

    private fun trackShowEvent(message: InAppMessage) {
        displayStateRepository.setDisplayed(message, Date())
        eventManager.trackInAppMessageShown(message, CONSIDER_CONSENT)
        Exponea.telemetry?.reportEvent(
            TelemetryEvent.IN_APP_MESSAGE_SHOWN,
            hashMapOf(
                "type" to message.messageType.value,
                "isRichStyle" to message.isRichStyled.toString(),
                "messageId" to message.id
            )
        )
    }

    fun processInAppMessageAction(activity: Activity, button: InAppMessagePayloadButton) {
        when (button.buttonType) {
            DEEPLINK, BROWSER -> {
                UrlOpener.openUrlInApp(context = activity, url = button.link)
            }
            else -> {}
        }
    }

    override fun onEventUploaded(event: ExportedEvent) {
        val eventType = event.type
        val sdkEventType = event.sdkEventType?.let { EventType.valueOfOrNull(it) }
        if (sdkEventType != EventType.TRACK_CUSTOMER) {
            Logger.d(this, "[InApp] Event $sdkEventType is ignored for In-app fetch")
            return
        }
        Logger.d(
            this,
            "[InApp] Event $sdkEventType is uploaded to backend, going to trigger In-app handling"
        )
        val properties = event.properties?.toMap() ?: mapOf()
        val timestamp = event.timestamp ?: currentTimeSeconds()
        val customerIds = event.customerIds ?: customerIdsRepository.get().toHashMap()
        inAppShowingTriggered(sdkEventType, eventType, properties, timestamp, customerIds)
    }

    override fun onEventCreated(event: Event, type: EventType) {
        val eventType = event.type
        val properties = event.properties?.toMap() ?: mapOf()
        val timestamp = event.timestamp ?: currentTimeSeconds()
        val customerIds = event.customerIds ?: customerIdsRepository.get().toHashMap()
        if (type == EventType.TRACK_CUSTOMER) {
            Logger.d(this, "[InApp] Clearing all show requests due to customers login")
            clearPendingShowRequests()
            if (Exponea.flushMode == FlushMode.IMMEDIATE) {
                Logger.d(
                    this,
                    "[InApp] Skipping messages handling due to upcoming customer online login"
                )
                return
            }
        }
        inAppShowingTriggered(type, eventType, properties, timestamp, customerIds)
    }

    private fun clearPendingShowRequests() {
        synchronized(this) {
            pendingShowRequests = arrayListOf()
            Logger.d(this, "[InApp] Pending ShowRequests have been cleared")
        }
    }

    internal fun inAppShowingTriggered(
        type: EventType,
        eventType: String?,
        properties: Map<String, Any>,
        timestamp: Double,
        customerIds: HashMap<String, String?>
    ) {
        ensureOnBackgroundThread {
            if (Exponea.isStopped) {
                Logger.e(this, "In-app UI is unavailable, SDK is stopping")
                return@ensureOnBackgroundThread
            }
            Logger.i(
                this,
                "[InApp] Event $type:$eventType occurred, going to trigger In-app show process"
            )
            registerPendingShowRequest(eventType, properties, timestamp, customerIds)
            val eventTimestampInMillis = timestamp * 1000
            if (type == EventType.SESSION_START) {
                sessionStarted(Date(eventTimestampInMillis.toLong()))
            }
            Logger.v(this, "[InApp] Detecting reload mode for $type")
            synchronized(this) {
                when (detectReloadMode(type, eventTimestampInMillis, properties)) {
                    ReloadMode.FETCH_AND_SHOW -> {
                        reload(customerIds, callback = { result ->
                            if (result.isFailure) {
                                Logger.e(
                                    this,
                                    "[InApp] Messages fetch failed: ${result.exceptionOrNull()?.localizedMessage}"
                                )
                            } else {
                                Logger.i(this, "[InApp] In-app message data preloaded. Picking a message to display")
                                pickAndShowMessage()
                            }
                        })
                    }
                    ReloadMode.SHOW -> {
                        Logger.d(this, "[InApp] Picking a message to display")
                        runOnBackgroundThread {
                            pickAndShowMessage()
                        }
                    }
                    ReloadMode.STOP -> {
                        Logger.w(
                            this,
                            "[InApp] Stops loading and showing a message for event type $type"
                        )
                    }
                }
            }
        }
    }

    internal fun pickAndShowMessage() {
        val message = pickPendingMessage()
        message?.let { preloadAndShow(message.second, message.first) }
        preloadOnlineResourcesAsync(
            messages = inAppMessagesCache.get()
                .filter { it.id != message?.second?.id }
                .filter(::isCurrentlyPreloadable)
        ) {
            Logger.d(this, "[InApp] Rest of online resources has been cached: $it")
        }
    }

    internal fun preloadAndShow(message: InAppMessage, origin: InAppMessageShowRequest) {
        if (customerIdsRepository.get().toHashMap() != origin.customerIds) {
            if (message.hasPayload() || message.variantId == -1) {
                reportStaleCustomerIdentity(message)
            } else {
                // Catalog entry without variant data, it must not reach tracking or the public callback
                Logger.w(this, "[InApp] Customer changed before loading content of '${message.id}', dropping it")
            }
            return
        }
        if (!message.hasPayload() && message.variantId != -1) {
            loadPayloadThenShow(message, origin)
            return
        }
        preloadPayloadAndShow(message, origin)
    }

    private fun loadPayloadThenShow(summary: InAppMessage, origin: InAppMessageShowRequest) {
        val key = payloadCacheScope(origin.customerIds) + summary.id
        payloadCache[key]?.let { payload ->
            if (ExponeaContextProvider.applicationIsForeground &&
                areCustomerIdsActual(origin.customerIds) &&
                summary.applyDateFilter(System.currentTimeMillis() / 1000) &&
                summary.applyFrequencyFilter(displayStateRepository.get(summary), sessionStartDate)
            ) {
                preloadPayloadAndShow(payload, origin, checkShowDelay = true)
            }
            return
        }
        val loadToken = Any()
        if (!payloadLoad.compareAndSet(null, loadToken)) {
            Logger.i(this, "[InApp] Content of another message is loading, skipping '${summary.name}'")
            return
        }
        // Releases the load, false when it was cleared meanwhile and its result is stale
        val finishLoad = {
            payloadLoad.compareAndSet(loadToken, null).also { isCurrent ->
                if (!isCurrent) {
                    Logger.i(this, "[InApp] Content load of '${summary.name}' was cleared meanwhile, dropping it")
                }
            }
        }
        try {
            requestPayload(summary, origin, key, finishLoad)
        } catch (e: Exception) {
            // Neither fetch callback runs for a request that failed to start
            payloadLoad.compareAndSet(loadToken, null)
            Logger.e(this, "[InApp] Unable to load content of '${summary.id}'", e)
        }
    }

    private fun requestPayload(
        summary: InAppMessage,
        origin: InAppMessageShowRequest,
        key: String,
        finishLoad: () -> Boolean
    ) {
        fetchManager.fetchInAppMessagePayload(
            integrationConfigFactory.integrationConfig,
            CustomerIds(HashMap(origin.customerIds)).apply { cookie = origin.customerIds[CustomerIds.COOKIE] },
            summary.id,
            onSuccess = { result ->
                if (!finishLoad()) return@fetchInAppMessagePayload
                if (!ExponeaContextProvider.applicationIsForeground || !areCustomerIdsActual(origin.customerIds)) {
                    Logger.i(this, "[InApp] Content of '${summary.name}' loaded for a stale state, dropping it")
                    return@fetchInAppMessagePayload
                }
                val body = result.results
                if (body == null) {
                    Logger.i(this, "[InApp] Message '${summary.name}' is not served to the customer, picking next")
                    ineligibleMessages.add(key)
                    showNextCandidate(origin)
                    return@fetchInAppMessagePayload
                }
                // Selection fields come from the catalog, the variant and its render data from the payload
                val merged = summary.copy(
                    rawMessageType = body.rawMessageType,
                    payload = body.payload,
                    payloadHtml = body.payloadHtml,
                    isHtml = body.isHtml,
                    isRichText = body.isRichText,
                    variantId = body.variantId,
                    variantName = body.variantName,
                    rawHasTrackingConsent = body.rawHasTrackingConsent,
                    consentCategoryTracking = body.consentCategoryTracking
                )
                payloadCache[key] = merged
                if (isShowRequestTooOld(origin)) {
                    Logger.i(this, "[InApp] Content of '${summary.name}' loaded too late, not showing it")
                    return@fetchInAppMessagePayload
                }
                preloadPayloadAndShow(merged, origin, checkShowDelay = true)
            },
            onFailure = { error ->
                if (!finishLoad()) return@fetchInAppMessagePayload
                Logger.e(this, "[InApp] Loading payload for '${summary.id}' failed: ${error.results.message}")
            }
        )
    }

    private fun isShowRequestTooOld(origin: InAppMessageShowRequest): Boolean =
        origin.requestedAt + MAX_PAYLOAD_SHOW_DELAY < System.currentTimeMillis()

    private fun showNextCandidate(origin: InAppMessageShowRequest) {
        if (presenter.isPresenting()) return
        if (isShowRequestTooOld(origin)) {
            Logger.i(this, "[InApp] Show request ${origin.eventType} is too old to pick next message")
            return
        }
        val next = findMessagesByFilter(
            origin.eventType,
            origin.properties,
            origin.eventTimestamp
        ).randomOrNull() ?: return
        preloadAndShow(next, origin)
    }

    /**
     * @param checkShowDelay drops the message when its show request got older than [MAX_PAYLOAD_SHOW_DELAY]
     * while its content and resources were loading on demand.
     */
    private fun preloadPayloadAndShow(
        message: InAppMessage,
        origin: InAppMessageShowRequest,
        checkShowDelay: Boolean = false
    ) {
        preloadOnlineResourcesAsync(messages = listOf(message)) { resourcesLoaded ->
            val customerIdsAfterLoad = customerIdsRepository.get().toHashMap()
            if (customerIdsAfterLoad != origin.customerIds) {
                reportStaleCustomerIdentity(message)
            } else if (checkShowDelay && isShowRequestTooOld(origin)) {
                Logger.i(this, "[InApp] Resources of '${message.name}' loaded too late, not showing it")
            } else if (resourcesLoaded) {
                show(message)
            } else {
                "Resources has not been preloaded".let {
                    trackError(message, it)
                    ensureOnMainThread {
                        Exponea.inAppMessageActionCallback.inAppMessageError(message, it, presenter.context)
                    }
                }
            }
        }
    }

    private fun reportStaleCustomerIdentity(message: InAppMessage) {
        "Another customer login while resource load".let {
            trackError(message, it)
            ensureOnMainThread {
                Exponea.inAppMessageActionCallback.inAppMessageError(message, it, presenter.context)
            }
        }
    }

    private fun preloadOnlineResourcesAsync(
        withTimeoutSeconds: Long? = null,
        messages: List<InAppMessage>,
        callback: ((Boolean) -> Unit)? = null
    ) {
        var callbackProxy = callback
        val singleInvokeCallback = { success: Boolean ->
            callbackProxy?.invoke(success)
            callbackProxy = null
        }
        if (Exponea.isStopped) {
            Logger.e(this, "Online resources fetch was stopped, SDK is stopping")
            singleInvokeCallback(false)
            return
        }
        runOnBackgroundThread(
            delayMillis = 0,
            timeoutMillis = withTimeoutSeconds?.let { it * 1000 },
            block = {
                if (Exponea.isStopped) {
                    Logger.e(this, "Online resources fetch was stopped, SDK is stopping")
                    singleInvokeCallback(false)
                    return@runOnBackgroundThread
                }
                var imagesLoaded: Boolean? = null
                var fontsLoaded: Boolean? = null
                val resourceUrls = collectResourceUrls(messages)
                drawableCache.preload(resourceUrls.images.toList()) { loaded ->
                    imagesLoaded = loaded
                    fontsLoaded?.let { singleInvokeCallback.invoke(loaded && it) }
                }
                fontCache.preload(resourceUrls.fonts.toList()) { loaded ->
                    fontsLoaded = loaded
                    imagesLoaded?.let { singleInvokeCallback.invoke(loaded && it) }
                }
            },
            onTimeout = {
                singleInvokeCallback.invoke(false)
            }
        )
    }

    internal fun trackError(message: InAppMessage, error: String) {
        eventManager.trackInAppMessageError(message, error, CONSIDER_CONSENT)
    }

    internal fun registerPendingShowRequest(
        eventType: String?,
        properties: Map<String, Any>,
        timestamp: Double,
        customerIds: HashMap<String, String?>
    ) {
        if (eventType == null) {
            Logger.v(this, "[InApp] Pending show request registration skipped due to no event type")
            return
        }
        synchronized(this) {
            Logger.i(
                this,
                "[InApp] Register request for in-app message to be shown for $eventType"
            )
            pendingShowRequests += InAppMessageShowRequest(
                eventType,
                properties,
                timestamp,
                System.currentTimeMillis(),
                customerIds
            )
        }
    }

    override fun clear() {
        Logger.d(this, "[InApp] Clearing all data")
        // A reload still running finishes for its callers, but new reloads must not join it
        synchronized(runningReloadLock) { runningReload = null }
        clearPayloadCaches()
        // A payload request still running is dropped as stale, it must not block messages of the next customer
        payloadLoad.set(null)
        synchronized(cachedMessagesLock) {
            etagStore.clearAll()
            inAppMessagesCache.clear()
        }
        displayStateRepository.clear()
        clearPendingShowRequests()
    }

    override fun onIntegrationStopped() {
        clear()
        fontCache.clear()
        drawableCache.clear()
    }
}

internal enum class ReloadMode {
    FETCH_AND_SHOW, SHOW, STOP
}

internal class EventManagerInAppMessageTrackingDelegate(
    context: Context,
    private val eventManager: EventManager
) : InAppMessageTrackingDelegate {
    private val deviceProperties = DeviceProperties(context)

    override fun track(
        message: InAppMessage,
        action: String,
        interaction: Boolean,
        trackingAllowed: Boolean,
        text: String?,
        link: String?,
        error: String?
    ) {
        val properties = HashMap<String, Any>()
        properties.putAll(
            hashMapOf(
            "action" to action,
            "banner_id" to message.id,
            "banner_name" to message.name,
            "banner_type" to message.messageType.value,
            "interaction" to interaction,
            "os" to "Android",
            "platform" to "Android",
            "type" to "in-app message",
            "variant_id" to message.variantId,
            "variant_name" to message.variantName
        ))
        properties.putAll(deviceProperties.toHashMap())
        if (text != null) {
            properties["text"] = text
        }
        if (link != null) {
            properties["link"] = link
        }
        error?.let { properties["error"] = it }
        if (message.consentCategoryTracking != null) {
            properties["consent_category_tracking"] = message.consentCategoryTracking
        }
        if (GdprTracking.isTrackForced(link)) {
            properties["tracking_forced"] = true
        }
        eventManager.processTrack(
            eventType = Constants.EventTypes.banner,
            properties = properties,
            type = EventType.BANNER,
            trackingAllowed = trackingAllowed
        )
    }
}
