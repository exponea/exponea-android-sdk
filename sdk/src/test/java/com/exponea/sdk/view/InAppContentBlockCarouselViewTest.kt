package com.exponea.sdk.view

import android.app.Activity
import android.content.Context
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.widget.FrameLayout
import androidx.browser.customtabs.CustomTabsClient
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.RecyclerViewAccessibilityDelegate
import androidx.test.core.app.ApplicationProvider
import androidx.viewpager2.widget.ViewPager2
import com.exponea.sdk.Exponea
import com.exponea.sdk.R
import com.exponea.sdk.manager.EventManagerImpl
import com.exponea.sdk.manager.FetchManagerImpl
import com.exponea.sdk.manager.InAppContentBlockManagerImpl
import com.exponea.sdk.manager.InAppContentBlockManagerImplTest.Companion.buildHtmlMessageContent
import com.exponea.sdk.manager.InAppContentBlockManagerImplTest.Companion.buildMessage
import com.exponea.sdk.mockkConstructorFix
import com.exponea.sdk.models.ContentBlockCarouselCallback
import com.exponea.sdk.models.ContentBlockSelector
import com.exponea.sdk.models.Event
import com.exponea.sdk.models.ExponeaConfiguration
import com.exponea.sdk.models.FlushMode
import com.exponea.sdk.models.HtmlActionType
import com.exponea.sdk.models.InAppContentBlock
import com.exponea.sdk.models.InAppContentBlockAction
import com.exponea.sdk.models.InAppContentBlockFrequency
import com.exponea.sdk.models.InAppContentBlockPersonalizedData
import com.exponea.sdk.models.ProjectConfig
import com.exponea.sdk.models.Result
import com.exponea.sdk.repository.DrawableCacheImpl
import com.exponea.sdk.repository.FontCacheImpl
import com.exponea.sdk.services.inappcontentblock.ContentBlockCarouselAccessibilityDelegate
import com.exponea.sdk.services.inappcontentblock.ContentBlockCarouselAdapter
import com.exponea.sdk.services.inappcontentblock.ContentBlockCarouselAdapter.Companion.LOOP_CENTER_POSITION
import com.exponea.sdk.services.inappcontentblock.ContentBlockCarouselAdapter.Companion.LOOP_WINDOW_SIZE
import com.exponea.sdk.services.inappcontentblock.ContentBlockCarouselAdapter.Companion.PRELOADED_PAGES
import com.exponea.sdk.services.inappcontentblock.ContentBlockCarouselViewHolder
import com.exponea.sdk.services.inappcontentblock.InAppContentBlockActionDispatcher
import com.exponea.sdk.telemetry.TelemetryManager
import com.exponea.sdk.telemetry.model.TelemetryEvent
import com.exponea.sdk.testutil.ExponeaSDKTest
import com.exponea.sdk.testutil.MockFile
import com.exponea.sdk.testutil.RecordingLoggerCallback
import com.exponea.sdk.testutil.assertNonNegativeTimingFields
import com.exponea.sdk.testutil.componentForTesting
import com.exponea.sdk.testutil.latestInAppContentBlockTimingLog
import com.exponea.sdk.testutil.parseInAppContentBlockTimingLog
import com.exponea.sdk.testutil.reset
import com.exponea.sdk.testutil.runInSingleThread
import com.exponea.sdk.testutil.shutdown
import com.exponea.sdk.testutil.testFontFile
import com.exponea.sdk.util.Logger
import com.exponea.sdk.util.UrlOpener
import com.exponea.sdk.util.deepCopy
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.spyk
import io.mockk.unmockkObject
import io.mockk.verify
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.hamcrest.CoreMatchers.equalTo
import org.hamcrest.MatcherAssert.assertThat
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric.buildActivity
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLooper
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
internal class InAppContentBlockCarouselViewTest : ExponeaSDKTest() {

    @Before
    fun before() {
        // Cold start
        Exponea.reset()
        Exponea.shutdown()
        // CustomTabsClient service off
        mockkStatic(CustomTabsClient::class)
        every {
            CustomTabsClient.bindCustomTabsService(any(), any(), any())
        } returns true
        mockkConstructorFix(FetchManagerImpl::class) {
            every { anyConstructed<FetchManagerImpl>().fetchSegments(any<ProjectConfig>(), any(), any(), any()) }
        }
        mockkConstructorFix(InAppContentBlockManagerImpl::class)
        // mock image and font resources
        mockkConstructorFix(DrawableCacheImpl::class) {
            every { anyConstructed<DrawableCacheImpl>().has(any()) }
        }
        every {
            anyConstructed<DrawableCacheImpl>().has(any())
        } returns true
        every {
            anyConstructed<DrawableCacheImpl>().preload(any<List<String>>(), any())
        } answers {
            arg<((Boolean) -> Unit)?>(1)?.invoke(true)
        }
        every {
            anyConstructed<DrawableCacheImpl>().getFile(any())
        } returns MockFile()
        mockkConstructorFix(FontCacheImpl::class) {
            every { anyConstructed<FontCacheImpl>().has(any()) }
        }
        every { anyConstructed<FontCacheImpl>().getFontFile(any()) } returns testFontFile()
        every {
            anyConstructed<FontCacheImpl>().preload(any<List<String>>(), any())
        } answers {
            arg<((Boolean) -> Unit)?>(1)?.invoke(true)
        }
        every { anyConstructed<FontCacheImpl>().has(any()) } returns true
    }

    @Test
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `browser action opens before Custom Tabs session is ready`() = runInSingleThread { idleThreads ->
        initSdk()
        idleThreads()
        val context = ApplicationProvider.getApplicationContext<android.app.Application>()
        val carousel = Exponea.getInAppContentBlocksCarousel(context, "placeholder_1")
        assertNotNull(carousel)
        assertNull(carousel.customTabsHelper.getSession())
        carousel.openInnerBrowser("https://example.com/early")
        assertEquals("https://example.com/early", shadowOf(context).nextStartedActivity.dataString)
    }

    @Test
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should load message assigned to placeholder ID`() = runInSingleThread { idleThreads ->
        prepareContentBlockMessages(
            arrayListOf(
                buildMessage(
                    "id1",
                    type = "html",
                    data = mapOf("html" to buildHtmlMessageContent())
                )
            ))
        initSdk()
        idleThreads()
        Exponea.componentForTesting.inAppContentBlockManager.loadInAppContentBlockPlaceholders()
        idleThreads()
        mockkConstructorFix(TelemetryManager::class)
        val telemetryTelemetryEventSlot = slot<TelemetryEvent>()
        val telemetryPropertiesSlot = slot<MutableMap<String, String>>()
        every {
            anyConstructed<TelemetryManager>().reportEvent(
                capture(telemetryTelemetryEventSlot),
                capture(telemetryPropertiesSlot)
            )
        } just Runs
        Exponea.telemetry = TelemetryManager(ApplicationProvider.getApplicationContext())
        val carousel = Exponea.getInAppContentBlocksCarousel(
            ApplicationProvider.getApplicationContext(),
            "placeholder_1"
        )
        assertNotNull(carousel)
        carousel.reload()
        idleThreads()
        assertTrue(telemetryTelemetryEventSlot.isCaptured)
        val capturedEventType = telemetryTelemetryEventSlot.captured
        assertNotNull(capturedEventType)
        assertEquals(TelemetryEvent.CONTENT_BLOCK_SHOWN, capturedEventType)
        assertTrue(telemetryPropertiesSlot.isCaptured)
        val capturedProps = telemetryPropertiesSlot.captured
        assertNotNull(capturedProps)
        assertEquals("static", capturedProps["type"])
    }

    @Test
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should emit timing debug log from carousel holder render`() = runInSingleThread { idleThreads ->
        val loggerCallback = RecordingLoggerCallback()
        val previousLoggerLevel = Logger.level
        Logger.level = Logger.Level.DEBUG
        Exponea.registerLoggerCallback(loggerCallback)
        try {
            prepareContentBlockMessages(
                arrayListOf(
                    buildMessage(
                        "id1",
                        type = "html",
                        data = mapOf("html" to buildHtmlMessageContent())
                    )
                )
            )
            initSdk()
            idleThreads()
            Exponea.componentForTesting.inAppContentBlockManager.loadInAppContentBlockPlaceholders()
            idleThreads()
            val carousel = Exponea.getInAppContentBlocksCarousel(
                ApplicationProvider.getApplicationContext(),
                "placeholder_1"
            )
            assertNotNull(carousel)
            carousel.reload()
            idleThreads()

            val adapter = carousel.viewController.contentBlockCarouselAdapter
            val holder = adapter.createViewHolder(carousel, 0)
            adapter.onBindViewHolder(holder, 0)
            val placeholderView = requireNotNull(holder.getContentBlockPlaceholderView())
            placeholderView.controller.loadContent(false)
            idleThreads()
            placeholderView.htmlContainer.onPageLoadedCallback?.invoke("webview_visual_state")
            idleThreads()

            val (level, message) = latestInAppContentBlockTimingLog(loggerCallback)
            assertEquals(Logger.Level.DEBUG, level)
            val fields = parseInAppContentBlockTimingLog(message)
            assertEquals("id1", fields["contentBlockId"])
            assertEquals("render_finished", fields["source"])
            assertEquals("true", fields["contentLoaded"])
            assertEquals("webview_visual_state", fields["finishSource"])
            assertNonNegativeTimingFields(
                fields,
                "timestampMs"
            )
        } finally {
            Exponea.unregisterLoggerCallback(loggerCallback)
            Logger.level = previousLoggerLevel
        }
    }

    @Test
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should notify shown message assigned to placeholder ID`() = runInSingleThread { idleThreads ->
        prepareContentBlockMessages(
            arrayListOf(
                buildMessage(
                    "id1",
                    type = "html",
                    data = mapOf("html" to buildHtmlMessageContent())
                )
            ))
        initSdk()
        idleThreads()
        Exponea.componentForTesting.inAppContentBlockManager.loadInAppContentBlockPlaceholders()
        idleThreads()
        val carousel = Exponea.getInAppContentBlocksCarousel(
            ApplicationProvider.getApplicationContext(),
            "placeholder_1"
        )
        assertNotNull(carousel)
        var shownPlaceholderId: String? = null
        var shownContentBlock: InAppContentBlock? = null
        carousel.behaviourCallback = object : EmptyCarouselBehaviourCallback() {
            override fun onMessageShown(
                placeholderId: String,
                contentBlock: InAppContentBlock,
                index: Int,
                count: Int
            ) {
                shownPlaceholderId = placeholderId
                shownContentBlock = contentBlock
            }
        }
        carousel.reload()
        idleThreads()
        assertEquals("placeholder_1", shownPlaceholderId)
        assertNotNull(shownContentBlock)
        assertEquals("id1", shownContentBlock?.id)
    }

    @Test
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should notify not-shown message`() = runInSingleThread { idleThreads ->
        prepareContentBlockMessages(
            arrayListOf(
                buildMessage(
                    "id1",
                    type = "html",
                    data = mapOf("html" to buildHtmlMessageContent())
                )
            ))
        initSdk()
        idleThreads()
        Exponea.componentForTesting.inAppContentBlockManager.loadInAppContentBlockPlaceholders()
        idleThreads()
        val carousel = Exponea.getInAppContentBlocksCarousel(
            ApplicationProvider.getApplicationContext(),
            "placeholder_2"
        )
        assertNotNull(carousel)
        var notifiedPlaceholderId: String? = null
        carousel.behaviourCallback = object : EmptyCarouselBehaviourCallback() {
            override fun onNoMessageFound(placeholderId: String) {
                notifiedPlaceholderId = placeholderId
            }
        }
        carousel.reload()
        idleThreads()
        assertEquals("placeholder_2", notifiedPlaceholderId)
    }

    @Test
    fun `should sort messages by name as for same priority`() = runInSingleThread { idleThreads ->
        val htmlMessageContent = mapOf("html" to buildHtmlMessageContent())
        val messages = arrayListOf(
            buildMessage("id1", priority = 10, name = "D", data = htmlMessageContent, type = "html"),
            buildMessage("id2", priority = 10, name = "B", data = htmlMessageContent, type = "html"),
            buildMessage("id3", priority = 10, name = "C", data = htmlMessageContent, type = "html"),
            buildMessage("id4", priority = 10, name = "A", data = htmlMessageContent, type = "html")
        )
        prepareContentBlockMessages(messages)
        initSdk()
        idleThreads()
        Exponea.componentForTesting.inAppContentBlockManager.loadInAppContentBlockPlaceholders()
        idleThreads()
        val carousel = Exponea.getInAppContentBlocksCarousel(
            ApplicationProvider.getApplicationContext(),
            "placeholder_1"
        )
        assertNotNull(carousel)
        carousel.reload()
        idleThreads()
        val loadedMessages = carousel.viewController.contentBlockCarouselAdapter.getLoadedData()
        assertEquals(4, loadedMessages.size)
        assertEquals("id4", loadedMessages[0].id)
        assertEquals("id2", loadedMessages[1].id)
        assertEquals("id3", loadedMessages[2].id)
        assertEquals("id1", loadedMessages[3].id)
    }

    @Test
    fun `should sort messages by priority primary`() = runInSingleThread { idleThreads ->
        val htmlMessageContent = mapOf("html" to buildHtmlMessageContent())
        val messages = arrayListOf(
            buildMessage("id1", priority = 10, name = "D", data = htmlMessageContent, type = "html"),
            buildMessage("id2", priority = 20, name = "C", data = htmlMessageContent, type = "html"),
            buildMessage("id3", priority = 30, name = "B", data = htmlMessageContent, type = "html"),
            buildMessage("id4", priority = 40, name = "A", data = htmlMessageContent, type = "html")
        )
        prepareContentBlockMessages(messages)
        initSdk()
        idleThreads()
        Exponea.componentForTesting.inAppContentBlockManager.loadInAppContentBlockPlaceholders(emptyList())
        idleThreads()
        val carousel = Exponea.getInAppContentBlocksCarousel(
            ApplicationProvider.getApplicationContext(),
            "placeholder_1"
        )
        assertNotNull(carousel)
        carousel.reload()
        idleThreads()
        val loadedMessages = carousel.viewController.contentBlockCarouselAdapter.getLoadedData()
        assertEquals(4, loadedMessages.size)
        assertEquals("id4", loadedMessages[0].id)
        assertEquals("id3", loadedMessages[1].id)
        assertEquals("id2", loadedMessages[2].id)
        assertEquals("id1", loadedMessages[3].id)
    }

    @Test
    fun `should sort messages by custom impl`() = runInSingleThread { idleThreads ->
        val htmlMessageContent = mapOf("html" to buildHtmlMessageContent())
        val messages = arrayListOf(
            buildMessage("id1", priority = 10, name = "D", data = htmlMessageContent, type = "html"),
            buildMessage("id2", priority = 20, name = "C", data = htmlMessageContent, type = "html"),
            buildMessage("id3", priority = 30, name = "B", data = htmlMessageContent, type = "html"),
            buildMessage("id4", priority = 40, name = "A", data = htmlMessageContent, type = "html")
        )
        prepareContentBlockMessages(messages)
        initSdk()
        idleThreads()
        Exponea.componentForTesting.inAppContentBlockManager.loadInAppContentBlockPlaceholders()
        idleThreads()
        val carousel = Exponea.getInAppContentBlocksCarousel(
            ApplicationProvider.getApplicationContext(),
            "placeholder_1"
        )
        carousel?.contentBlockSelector = object : ContentBlockSelector() {
            override fun sortContentBlocks(source: List<InAppContentBlock>): List<InAppContentBlock> {
                // default result is id4, id3, id2, id1
                val defaultSort = super.sortContentBlocks(source)
                // shuffle and miss index 2 by purpose
                return arrayListOf(defaultSort[1], defaultSort[3], defaultSort[0])
            }
        }
        assertNotNull(carousel)
        carousel.reload()
        idleThreads()
        val loadedMessages = carousel.viewController.contentBlockCarouselAdapter.getLoadedData()
        assertEquals(3, loadedMessages.size)
        assertEquals("id3", loadedMessages[0].id)
        assertEquals("id1", loadedMessages[1].id)
        assertEquals("id4", loadedMessages[2].id)
    }

    @Test
    fun `should filter messages by custom impl`() = runInSingleThread { idleThreads ->
        val htmlMessageContent = mapOf("html" to buildHtmlMessageContent())
        val messages = arrayListOf(
            buildMessage("id1", priority = 10, name = "D", data = htmlMessageContent, type = "html"),
            buildMessage("id2", priority = 20, name = "C", data = htmlMessageContent, type = "html"),
            buildMessage("id3", priority = 30, name = "B", data = htmlMessageContent, type = "html"),
            buildMessage("id4", priority = 40, name = "A", data = htmlMessageContent, type = "html")
        )
        prepareContentBlockMessages(messages)
        initSdk()
        idleThreads()
        Exponea.componentForTesting.inAppContentBlockManager.loadInAppContentBlockPlaceholders()
        idleThreads()
        val carousel = Exponea.getInAppContentBlocksCarousel(
            ApplicationProvider.getApplicationContext(),
            "placeholder_1"
        )
        carousel?.contentBlockSelector = object : ContentBlockSelector() {
            override fun filterContentBlocks(source: List<InAppContentBlock>): List<InAppContentBlock> {
                return source.filter { it.id == "id3" }
            }
        }
        assertNotNull(carousel)
        carousel.reload()
        idleThreads()
        val loadedMessages = carousel.viewController.contentBlockCarouselAdapter.getLoadedData()
        assertEquals(1, loadedMessages.size)
        assertEquals("id3", loadedMessages[0].id)
    }

    @Test
    fun `should shown valid counter info after reload`() = runInSingleThread { idleThreads ->
        val htmlMessageContent = mapOf("html" to buildHtmlMessageContent())
        val messages = arrayListOf(
            buildMessage("id1", priority = 10, name = "D", data = htmlMessageContent, type = "html"),
            buildMessage("id2", priority = 20, name = "C", data = htmlMessageContent, type = "html"),
            buildMessage("id3", priority = 30, name = "B", data = htmlMessageContent, type = "html"),
            buildMessage("id4", priority = 40, name = "A", data = htmlMessageContent, type = "html")
        )
        prepareContentBlockMessages(arrayListOf())
        initSdk()
        idleThreads()
        val carousel = Exponea.getInAppContentBlocksCarousel(
            ApplicationProvider.getApplicationContext(),
            "placeholder_1"
        )
        assertNotNull(carousel)
        carousel.reload()
        idleThreads()
        assertNull(carousel.getShownContentBlock())
        assertEquals(-1, carousel.getShownIndex())
        assertEquals(0, carousel.getShownCount())
        prepareContentBlockMessages(messages)
        Exponea.componentForTesting.inAppContentBlockManager.loadInAppContentBlockPlaceholders()
        idleThreads()
        carousel.reload()
        idleThreads()
        assertNotNull(carousel.getShownContentBlock())
        assertEquals(0, carousel.getShownIndex())
        assertEquals(4, carousel.getShownCount())
    }

    @Test
    fun `should keep neighbour pages attached`() = runInSingleThread { idleThreads ->
        prepareContentBlockMessages(arrayListOf())
        initSdk()
        idleThreads()
        val carousel = Exponea.getInAppContentBlocksCarousel(
            ApplicationProvider.getApplicationContext(),
            "placeholder_1"
        )
        assertNotNull(carousel)
        val viewPager = carousel.findViewById<ViewPager2>(R.id.content_block_carousel_pager)
        assertThat(viewPager.offscreenPageLimit, equalTo(PRELOADED_PAGES))
    }

    @Test
    fun `should track show only once per message`() = runInSingleThread { idleThreads ->
        mockkConstructorFix(EventManagerImpl::class) {
            every { anyConstructed<EventManagerImpl>().addEventToQueue(any(), any(), any()) }
        }
        val htmlMessageContent = mapOf("html" to buildHtmlMessageContent())
        val messages = arrayListOf(
            buildMessage("id1", priority = 30, name = "D", data = htmlMessageContent, type = "html"),
            buildMessage("id2", priority = 20, name = "C", data = htmlMessageContent, type = "html"),
            buildMessage("id3", priority = 10, name = "B", data = htmlMessageContent, type = "html")
        )
        prepareContentBlockMessages(messages)
        initSdk()
        idleThreads()
        val eventSlot = slot<Event>()
        val eventTypeSlot = slot<com.exponea.sdk.models.EventType>()
        every {
            anyConstructed<EventManagerImpl>().addEventToQueue(capture(eventSlot), capture(eventTypeSlot), any())
        } just Runs
        val carousel = Exponea.getInAppContentBlocksCarousel(
            ApplicationProvider.getApplicationContext(),
            "placeholder_1"
        )
        assertNotNull(carousel)
        idleThreads()
        carousel.reload()
        idleThreads()
        for (i in 0..100) {
            carousel.viewController.moveToIndex(0)
            idleThreads()
            carousel.viewController.moveToIndex(1)
            idleThreads()
            carousel.viewController.moveToIndex(2)
            idleThreads()
        }
        verify(exactly = 3) {
            anyConstructed<EventManagerImpl>().addEventToQueue(any(), any(), any())
        }
        assertEquals("banner", eventSlot.captured.type)
        assertEquals(com.exponea.sdk.models.EventType.BANNER, eventTypeSlot.captured)
    }

    @Test
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should notify error for message`() = runInSingleThread { idleThreads ->
        prepareContentBlockMessages(
            arrayListOf(
                buildMessage(
                    "id1",
                    type = "html",
                    data = mapOf("html" to buildHtmlMessageContent())
                )
            ))
        initSdk()
        idleThreads()
        Exponea.componentForTesting.inAppContentBlockManager.loadInAppContentBlockPlaceholders(emptyList())
        idleThreads()
        val carousel = Exponea.getInAppContentBlocksCarousel(
            ApplicationProvider.getApplicationContext(),
            "placeholder_1"
        )
        assertNotNull(carousel)
        var notifiedPlaceholderId: String? = null
        var notifiedContentBlock: InAppContentBlock? = null
        var notifiedError: String? = null
        carousel.behaviourCallback = object : EmptyCarouselBehaviourCallback() {
            override fun onError(placeholderId: String, contentBlock: InAppContentBlock?, errorMessage: String) {
                notifiedPlaceholderId = placeholderId
                notifiedContentBlock = contentBlock
                notifiedError = errorMessage
            }
        }
        var createdCbView: InAppContentBlockPlaceholderView? = null
        carousel.viewController.contentBlockCarouselAdapter = ContentBlockCarouselAdapter(
            placeholderId = "placeholder_1",
            onPlaceholderCreated = {
                carousel.viewController.modifyPlaceholderBehaviour(it)
                createdCbView = it
            }
        )
        carousel.reload()
        idleThreads()
        val cbViewHolder = carousel.viewController.contentBlockCarouselAdapter.createViewHolder(carousel, 0)
        cbViewHolder.updateContent(carousel.getShownContentBlock())
        assertNotNull(createdCbView)
        createdCbView?.controller?.loadContent(false)
        createdCbView?.controller?.onUrlClick("invalid_url")
        assertEquals("placeholder_1", notifiedPlaceholderId)
        assertNotNull(notifiedContentBlock)
        assertEquals("id1", notifiedContentBlock?.id)
        assertEquals("Invalid action definition", notifiedError)
    }

    @Test
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should notify click for message`() = runInSingleThread { idleThreads ->
        prepareContentBlockMessages(
            arrayListOf(
                buildMessage(
                    "id1",
                    type = "html",
                    data = mapOf("html" to buildHtmlMessageContent())
                )
            ))
        initSdk()
        idleThreads()
        Exponea.componentForTesting.inAppContentBlockManager.loadInAppContentBlockPlaceholders()
        idleThreads()
        val carousel = Exponea.getInAppContentBlocksCarousel(
            ApplicationProvider.getApplicationContext(),
            "placeholder_1"
        )
        assertNotNull(carousel)
        var notifiedPlaceholderId: String? = null
        var notifiedContentBlock: InAppContentBlock? = null
        var notifiedAction: InAppContentBlockAction? = null
        carousel.behaviourCallback = object : EmptyCarouselBehaviourCallback() {
            override val overrideDefaultBehavior = true
            override fun onActionClicked(
                placeholderId: String,
                contentBlock: InAppContentBlock,
                action: InAppContentBlockAction
            ) {
                notifiedPlaceholderId = placeholderId
                notifiedContentBlock = contentBlock
                notifiedAction = action
            }
        }
        var createdCbView: InAppContentBlockPlaceholderView? = null
        carousel.viewController.contentBlockCarouselAdapter = ContentBlockCarouselAdapter(
            placeholderId = "placeholder_1",
            onPlaceholderCreated = {
                carousel.viewController.modifyPlaceholderBehaviour(it)
                createdCbView = it
            }
        )
        carousel.reload()
        idleThreads()
        val cbViewHolder = carousel.viewController.contentBlockCarouselAdapter.createViewHolder(carousel, 0)
        cbViewHolder.updateContent(carousel.getShownContentBlock())
        assertNotNull(createdCbView)
        createdCbView?.controller?.loadContent(false)
        createdCbView?.controller?.onUrlClick("https://exponea.com?xnpe_force_track=true")
        assertEquals("placeholder_1", notifiedPlaceholderId)
        assertNotNull(notifiedContentBlock)
        assertEquals("id1", notifiedContentBlock?.id)
        assertEquals("https://exponea.com?xnpe_force_track=true", notifiedAction?.url)
    }

    @Test
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should notify close for message`() = runInSingleThread { idleThreads ->
        prepareContentBlockMessages(
            arrayListOf(
                buildMessage(
                    "id1",
                    type = "html",
                    data = mapOf("html" to buildHtmlMessageContent())
                )
            ))
        initSdk()
        idleThreads()
        Exponea.componentForTesting.inAppContentBlockManager.loadInAppContentBlockPlaceholders()
        idleThreads()
        val carousel = Exponea.getInAppContentBlocksCarousel(
            ApplicationProvider.getApplicationContext(),
            "placeholder_1"
        )
        assertNotNull(carousel)
        var notifiedPlaceholderId: String? = null
        var notifiedContentBlock: InAppContentBlock? = null
        carousel.behaviourCallback = object : EmptyCarouselBehaviourCallback() {
            override fun onCloseClicked(placeholderId: String, contentBlock: InAppContentBlock) {
                notifiedPlaceholderId = placeholderId
                notifiedContentBlock = contentBlock
            }
        }
        var createdCbView: InAppContentBlockPlaceholderView? = null
        carousel.viewController.contentBlockCarouselAdapter = ContentBlockCarouselAdapter(
            placeholderId = "placeholder_1",
            onPlaceholderCreated = {
                carousel.viewController.modifyPlaceholderBehaviour(it)
                createdCbView = it
            }
        )
        carousel.reload()
        idleThreads()
        val cbViewHolder = carousel.viewController.contentBlockCarouselAdapter.createViewHolder(carousel, 0)
        cbViewHolder.updateContent(carousel.getShownContentBlock())
        assertNotNull(createdCbView)
        createdCbView?.controller?.loadContent(false)
        val manualCloseUrl = createdCbView?.controller?.assignedHtmlContent?.actions?.find {
            it.actionType == HtmlActionType.CLOSE
        }
        createdCbView?.controller?.onUrlClick(manualCloseUrl?.actionUrl!!)
        assertEquals("placeholder_1", notifiedPlaceholderId)
        assertNotNull(notifiedContentBlock)
        assertEquals("id1", notifiedContentBlock?.id)
    }

    @Test
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should invoke callbacks safely`() = runInSingleThread { idleThreads ->
        Exponea.safeModeEnabled = true
        prepareContentBlockMessages(
            arrayListOf(
                buildMessage(
                    "id1",
                    type = "html",
                    data = mapOf("html" to buildHtmlMessageContent())
                )
            )
        )
        initSdk()
        idleThreads()
        Exponea.componentForTesting.inAppContentBlockManager.loadInAppContentBlockPlaceholders()
        idleThreads()
        val carousel = Exponea.getInAppContentBlocksCarousel(
            ApplicationProvider.getApplicationContext(),
            "placeholder_1"
        )
        assertNotNull(carousel)
        var filterMessagesOutMode = false
        var onMessageShownCalled = false
        var onMessagesChangedCalled = false
        var onNoMessageFoundCalled = false
        var onErrorCalled = false
        var onCloseClickedCalled = false
        var onActionClickedCalled = false
        var onHeightUpdateCalled = false
        var filterContentBlocksCalled = false
        var sortContentBlocksCalled = false
        carousel.contentBlockSelector = object : ContentBlockSelector() {
            override fun filterContentBlocks(source: List<InAppContentBlock>): List<InAppContentBlock> {
                if (filterMessagesOutMode) return emptyList()
                filterContentBlocksCalled = true
                throw RuntimeException("Test error")
            }

            override fun sortContentBlocks(source: List<InAppContentBlock>): List<InAppContentBlock> {
                sortContentBlocksCalled = true
                throw RuntimeException("Test error")
            }
        }
        carousel.behaviourCallback = object : ContentBlockCarouselCallback {
            override val overrideDefaultBehavior = false
            override val trackActions = true
            override fun onMessageShown(
                placeholderId: String,
                contentBlock: InAppContentBlock,
                index: Int,
                count: Int
            ) {
                onMessageShownCalled = true
                throw RuntimeException("Test error")
            }

            override fun onMessagesChanged(count: Int, messages: List<InAppContentBlock>) {
                onMessagesChangedCalled = true
                throw RuntimeException("Test error")
            }

            override fun onNoMessageFound(placeholderId: String) {
                onNoMessageFoundCalled = true
                throw RuntimeException("Test error")
            }

            override fun onError(placeholderId: String, contentBlock: InAppContentBlock?, errorMessage: String) {
                onErrorCalled = true
                throw RuntimeException("Test error")
            }

            override fun onCloseClicked(placeholderId: String, contentBlock: InAppContentBlock) {
                onCloseClickedCalled = true
                throw RuntimeException("Test error")
            }

            override fun onActionClicked(
                placeholderId: String,
                contentBlock: InAppContentBlock,
                action: InAppContentBlockAction
            ) {
                onActionClickedCalled = true
                throw RuntimeException("Test error")
            }

            override fun onHeightUpdate(placeholderId: String, height: Int) {
                onHeightUpdateCalled = true
                throw RuntimeException("Test error")
            }
        }
        var createdCbView: InAppContentBlockPlaceholderView? = null
        carousel.viewController.contentBlockCarouselAdapter = ContentBlockCarouselAdapter(
            placeholderId = "placeholder_1",
            onPlaceholderCreated = {
                carousel.viewController.modifyPlaceholderBehaviour(it)
                createdCbView = it
            }
        )
        carousel.reload()
        idleThreads()
        val cbViewHolder = carousel.viewController.contentBlockCarouselAdapter.createViewHolder(carousel, 0)
        cbViewHolder.updateContent(carousel.getShownContentBlock())
        assertNotNull(createdCbView)
        createdCbView?.controller?.loadContent(false)
        val manualCloseUrl = createdCbView?.controller?.assignedHtmlContent?.actions?.find {
            it.actionType == HtmlActionType.CLOSE
        }
        // simulates closing
        createdCbView?.controller?.onUrlClick(manualCloseUrl?.actionUrl!!)
        // simulates action click
        createdCbView?.controller?.onUrlClick("https://exponea.com?xnpe_force_track=true")
        // simulates onError - action not found
        createdCbView?.controller?.onUrlClick("non-existing")
        // reloads no messages
        filterMessagesOutMode = true
        carousel.reload()
        idleThreads()
        // not simulation but invokes callback for height update directly
        carousel.viewController.onHeightChanged(100)
        assertTrue(onMessageShownCalled)
        assertTrue(onMessagesChangedCalled)
        assertTrue(onNoMessageFoundCalled)
        assertTrue(onErrorCalled)
        assertTrue(onCloseClickedCalled)
        assertTrue(onActionClickedCalled)
        assertTrue(onHeightUpdateCalled)
        assertTrue(filterContentBlocksCalled)
        assertTrue(sortContentBlocksCalled)
    }

    @Test
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should notify no message if SDK is stopped`() = runInSingleThread { idleThreads ->
        prepareContentBlockMessages(
            arrayListOf(
                buildMessage(
                    "id1",
                    type = "html",
                    data = mapOf("html" to buildHtmlMessageContent())
                )
            ))
        initSdk()
        idleThreads()
        Exponea.componentForTesting.inAppContentBlockManager.loadInAppContentBlockPlaceholders(emptyList())
        idleThreads()
        val carousel = Exponea.getInAppContentBlocksCarousel(
            ApplicationProvider.getApplicationContext(),
            "placeholder_1"
        )
        assertNotNull(carousel)
        var changeCount: Int? = null
        var changeMsgs: List<InAppContentBlock>? = null
        var noMsgPlaceholderId: String? = null
        carousel.behaviourCallback = object : EmptyCarouselBehaviourCallback() {
            override fun onMessagesChanged(count: Int, messages: List<InAppContentBlock>) {
                changeCount = count
                changeMsgs = messages
            }
            override fun onNoMessageFound(placeholderId: String) {
                noMsgPlaceholderId = placeholderId
            }
        }
        Exponea.isStopped = true
        carousel.viewController.onIntegrationStopped()
        idleThreads()
        assertEquals(0, changeCount)
        assertEquals(0, changeMsgs?.size)
        assertEquals("placeholder_1", noMsgPlaceholderId)
    }

    @Test
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should open deeplink action via UrlOpener in carousel`() = runInSingleThread { idleThreads ->
        mockkObject(UrlOpener)
        every { UrlOpener.openUrlInApp(any(), any()) } just Runs

        val (_, createdCbView) = prepareLoadedCarouselPlaceholderView(idleThreads)
        val deeplinkUrl = "message:%3C3358921718340173851@unknownmsgid%3E"
        createdCbView.controller.onUrlClick(deeplinkUrl)
        idleThreads()

        verify(exactly = 1) { UrlOpener.openUrlInApp(any(), deeplinkUrl) }
        unmockkObject(UrlOpener)
    }

    @Test
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should open universal link deeplink action via UrlOpener in carousel`() = runInSingleThread { idleThreads ->
        mockkObject(UrlOpener)
        every { UrlOpener.openUrlInApp(any(), any()) } just Runs

        val universalLinkUrl = "https://example.com/app/universal-link"
        val (_, createdCbView) = prepareLoadedCarouselPlaceholderView(
            idleThreads,
            htmlContent = buildHtmlWithExplicitDeepLinkAction(universalLinkUrl)
        )

        createdCbView.controller.onUrlClick(universalLinkUrl)
        idleThreads()

        verify(exactly = 1) { UrlOpener.openUrlInApp(any(), universalLinkUrl) }
        verify(exactly = 0) { UrlOpener.openUrlExternal(any(), any()) }
        unmockkObject(UrlOpener)
    }

    @Test
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should open browser action in inner browser not UrlOpener in carousel`() = runInSingleThread { idleThreads ->
        mockkObject(UrlOpener)
        every { UrlOpener.openUrlInApp(any(), any()) } just Runs
        every { UrlOpener.openUrlExternal(any(), any()) } just Runs

        val (carousel, createdCbView) = prepareLoadedCarouselPlaceholderView(idleThreads)
        spyk(carousel)
        every { carousel.openInnerBrowser(any()) } just Runs

        val browserUrl = "https://exponea.com?xnpe_force_track=true"
        createdCbView.controller.onUrlClick(browserUrl)
        idleThreads()

        verify(exactly = 1) { carousel.openInnerBrowser(browserUrl) }
        verify(exactly = 0) { UrlOpener.openUrlInApp(any(), any()) }
        unmockkObject(UrlOpener)
    }

    @Test
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should not invoke default action when overrideDefaultBehavior is true`() = runInSingleThread { idleThreads ->
        mockkObject(UrlOpener)
        every { UrlOpener.openUrlInApp(any(), any()) } just Runs

        val (_, placeholderView) = prepareLoadedCarouselPlaceholderView(
            idleThreads,
            behaviourCallback = object : EmptyCarouselBehaviourCallback() {
                override val overrideDefaultBehavior = true
            }
        )

        placeholderView.controller.onUrlClick("message:%3C3358921718340173851@unknownmsgid%3E")
        placeholderView.controller.onUrlClick("https://exponea.com?xnpe_force_track=true")
        idleThreads()

        verify(exactly = 0) { UrlOpener.openUrlInApp(any(), any()) }
        unmockkObject(UrlOpener)
    }

    @Test
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should rebind holder when content of same block changes`() = runInSingleThread { idleThreads ->
        prepareContentBlockMessages(arrayListOf())
        initSdk()
        idleThreads()
        val carousel = Exponea.getInAppContentBlocksCarousel(
            ApplicationProvider.getApplicationContext(),
            "placeholder_1"
        )
        assertNotNull(carousel)
        var createdCbView: InAppContentBlockPlaceholderView? = null
        val adapter = ContentBlockCarouselAdapter(
            placeholderId = "placeholder_1",
            onPlaceholderCreated = { createdCbView = it }
        )
        val cbViewHolder = adapter.createViewHolder(carousel, 0)
        val oldHtml = buildHtmlMessageContent().replace("</body>", "<p>PROMO-OLD</p></body>")
        val newHtml = buildHtmlMessageContent().replace("</body>", "<p>PROMO-NEW</p></body>")
        cbViewHolder.updateContent(buildMessage("id1", type = "html", data = mapOf("html" to oldHtml)))
        cbViewHolder.updateContent(buildMessage("id1", type = "html", data = mapOf("html" to newHtml)))
        createdCbView?.controller?.loadContent(false)
        idleThreads()
        assertEquals(newHtml, createdCbView?.controller?.assignedMessage?.htmlContent)
    }

    @Test
    fun `adapter should expose window of pages around shown content block`() = runInSingleThread { idleThreads ->
        val adapter = ContentBlockCarouselAdapter(placeholderId = "placeholder_1", onPlaceholderCreated = {})
        assertThat(adapter.itemCount, equalTo(0))
        assertThat(adapter.getDataIndex(0), equalTo(-1))
        adapter.updateData(listOf(buildMessage("id1", type = "html")))
        idleThreads()
        // single item is not looped
        assertThat(adapter.isLooped(), equalTo(false))
        assertThat(adapter.itemCount, equalTo(1))
        assertThat(adapter.getDataIndex(0), equalTo(0))
        assertThat(adapter.centerOn(0), equalTo(0))
        adapter.updateData((1..3).map { buildMessage("id$it", type = "html") })
        idleThreads()
        assertThat(adapter.isLooped(), equalTo(true))
        assertThat(adapter.itemCount, equalTo(LOOP_WINDOW_SIZE))
        assertThat(adapter.pagesAroundCenter(), equalTo(listOf(1, 2, 0, 1, 2)))
        // all pages of window follow order of content blocks
        val lastPosition = LOOP_WINDOW_SIZE - 1
        assertThat(adapter.getDataIndex(0), equalTo((0 - LOOP_CENTER_POSITION).mod(3)))
        assertThat(adapter.getDataIndex(lastPosition), equalTo((lastPosition - LOOP_CENTER_POSITION).mod(3)))
        assertThat(adapter.centerOn(2), equalTo(LOOP_CENTER_POSITION))
        assertThat(adapter.pagesAroundCenter(), equalTo(listOf(0, 1, 2, 0, 1)))
        // new data are shown from first content block
        adapter.updateData((1..2).map { buildMessage("id$it", type = "html") })
        idleThreads()
        assertThat(adapter.itemCount, equalTo(LOOP_WINDOW_SIZE))
        assertThat(adapter.pagesAroundCenter(), equalTo(listOf(0, 1, 0, 1, 0)))
    }

    @Test
    fun `adapter should move window of pages without rebinding them`() = runInSingleThread { idleThreads ->
        val adapter = ContentBlockCarouselAdapter(placeholderId = "placeholder_1", onPlaceholderCreated = {})
        adapter.updateData((1..3).map { buildMessage("id$it", type = "html") })
        idleThreads()
        val changes = mutableListOf<String>()
        adapter.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {
            override fun onChanged() {
                changes.add("changed")
            }
            override fun onItemRangeChanged(positionStart: Int, itemCount: Int) {
                changes.add("changed $positionStart $itemCount")
            }
            override fun onItemRangeRemoved(positionStart: Int, itemCount: Int) {
                changes.add("removed $positionStart $itemCount")
            }
            override fun onItemRangeInserted(positionStart: Int, itemCount: Int) {
                changes.add("inserted $positionStart $itemCount")
            }
        })
        adapter.recenter(LOOP_CENTER_POSITION)
        assertThat(changes, equalTo(emptyList()))
        // next page: first page leaves the window, new one is added to the end
        adapter.recenter(LOOP_CENTER_POSITION + 1)
        assertThat(changes, equalTo(listOf("removed 0 1", "inserted ${LOOP_WINDOW_SIZE - 1} 1")))
        assertThat(adapter.pagesAroundCenter(), equalTo(listOf(2, 0, 1, 2, 0)))
        changes.clear()
        // previous page: last page leaves the window, new one is added to the begin
        adapter.recenter(LOOP_CENTER_POSITION - 1)
        assertThat(changes, equalTo(listOf("removed ${LOOP_WINDOW_SIZE - 1} 1", "inserted 0 1")))
        assertThat(adapter.pagesAroundCenter(), equalTo(listOf(1, 2, 0, 1, 2)))
        changes.clear()
        // two pages at once
        adapter.recenter(LOOP_CENTER_POSITION + 2)
        assertThat(changes, equalTo(listOf("removed 0 2", "inserted ${LOOP_WINDOW_SIZE - 2} 2")))
        assertThat(adapter.pagesAroundCenter(), equalTo(listOf(0, 1, 2, 0, 1)))
        changes.clear()
        // single item is not looped
        adapter.updateData(listOf(buildMessage("id1", type = "html")))
        idleThreads()
        changes.clear()
        adapter.recenter(LOOP_CENTER_POSITION + 1)
        assertThat(changes, equalTo(emptyList()))
    }

    /**
     * Indexes of content blocks shown by two pages before shown content block, by its page and by two pages after.
     */
    private fun ContentBlockCarouselAdapter.pagesAroundCenter() =
        (LOOP_CENTER_POSITION - 2..LOOP_CENTER_POSITION + 2).map { getDataIndex(it) }

    @Test
    fun `should wrap carousel from last to first message without jump`() = runInSingleThread { idleThreads ->
        val (carousel, viewPager) = buildCarouselWithThreeMessages(
            ApplicationProvider.getApplicationContext(),
            idleThreads
        )
        carousel.reload()
        idleThreads()
        assertThat(carousel.getShownIndex(), equalTo(0))
        assertThat(viewPager.currentItem, equalTo(LOOP_CENTER_POSITION))
        // forward, as auto-scroll or user swipe does; last message is followed by first one
        listOf(1, 2, 0, 1).forEach { expectedIndex ->
            settleOnPage(carousel, viewPager, LOOP_CENTER_POSITION + 1)
            idleThreads()
            assertThat(carousel.getShownIndex(), equalTo(expectedIndex))
            assertThat(carousel.getShownContentBlock()?.id, equalTo("id${expectedIndex + 1}"))
            assertThat(viewPager.currentItem, equalTo(LOOP_CENTER_POSITION))
        }
        // backward; first message is followed by last one
        listOf(0, 2, 1).forEach { expectedIndex ->
            settleOnPage(carousel, viewPager, LOOP_CENTER_POSITION - 1)
            idleThreads()
            assertThat(carousel.getShownIndex(), equalTo(expectedIndex))
            assertThat(carousel.getShownContentBlock()?.id, equalTo("id${expectedIndex + 1}"))
            assertThat(viewPager.currentItem, equalTo(LOOP_CENTER_POSITION))
        }
        // more fast swipes without settle between them
        settleOnPage(carousel, viewPager, LOOP_CENTER_POSITION + 4)
        idleThreads()
        assertThat(carousel.getShownIndex(), equalTo(2))
        assertThat(viewPager.currentItem, equalTo(LOOP_CENTER_POSITION))
        // settle on same page keeps it
        settleOnPage(carousel, viewPager, LOOP_CENTER_POSITION)
        idleThreads()
        assertThat(carousel.getShownIndex(), equalTo(2))
        assertThat(viewPager.currentItem, equalTo(LOOP_CENTER_POSITION))
    }

    @Test
    fun `should keep rendered page while carousel wraps`() = runInSingleThread { idleThreads ->
        val activity = buildActivity(Activity::class.java).setup().get()
        val (carousel, viewPager) = buildCarouselWithThreeMessages(activity, idleThreads)
        activity.setContentView(carousel)
        idleThreads()
        layoutCarousel(carousel)
        idleThreads()
        layoutCarousel(carousel)
        val recyclerView = viewPager.getChildAt(0) as RecyclerView
        assertThat(carousel.getShownIndex(), equalTo(0))
        assertThat(viewPager.currentItem, equalTo(LOOP_CENTER_POSITION))
        // more steps than messages, so carousel wraps from last to first message
        listOf(1, 2, 0, 1).forEach { expectedIndex ->
            val nextPageHolder = recyclerView.findViewHolderForAdapterPosition(LOOP_CENTER_POSITION + 1)
            assertNotNull(nextPageHolder, "Next page has to be prepared before carousel moves to it")
            var detachCount = 0
            val detachListener = object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    // no action
                }
                override fun onViewDetachedFromWindow(v: View) {
                    detachCount++
                }
            }
            nextPageHolder.itemView.addOnAttachStateChangeListener(detachListener)
            settleOnPage(carousel, viewPager, LOOP_CENTER_POSITION + 1)
            layoutCarousel(carousel)
            idleThreads()
            layoutCarousel(carousel)
            assertThat(carousel.getShownIndex(), equalTo(expectedIndex))
            assertThat(viewPager.currentItem, equalTo(LOOP_CENTER_POSITION))
            // shown page is the same view that has been prepared as next page; it has not been detached nor rebound
            val shownPageHolder = recyclerView.findViewHolderForAdapterPosition(LOOP_CENTER_POSITION)
            assertThat(shownPageHolder === nextPageHolder, equalTo(true))
            assertThat(detachCount, equalTo(0))
            assertThat(nextPageHolder.itemView.left, equalTo(0))
            val shownPlaceholder = (shownPageHolder as ContentBlockCarouselViewHolder).getContentBlockPlaceholderView()
            assertThat(shownPlaceholder?.controller?.assignedMessage?.id, equalTo("id${expectedIndex + 1}"))
            nextPageHolder.itemView.removeOnAttachStateChangeListener(detachListener)
        }
    }

    @Test
    fun `should show rendered page of previous message after shown message is closed`() =
        runInSingleThread { idleThreads ->
            val activity = buildActivity(Activity::class.java).setup().get()
            val (carousel, viewPager) = buildCarouselWithMessages(activity, idleThreads, 4)
            showCarousel(activity, carousel, idleThreads)
            val recyclerView = viewPager.getChildAt(0) as RecyclerView
            settleOnPage(carousel, viewPager, LOOP_CENTER_POSITION + 1)
            layoutPages(carousel, idleThreads)
            assertThat(carousel.getShownContentBlock()?.id, equalTo("id2"))
            val shownPage = recyclerView.pageAt(LOOP_CENTER_POSITION)
            val previousPage = recyclerView.pageAt(LOOP_CENTER_POSITION - 1)
            val nextPage = recyclerView.pageAt(LOOP_CENTER_POSITION + 1)
            assertThat(previousPage.shownMessageId(), equalTo("id1"))
            assertThat(nextPage.shownMessageId(), equalTo("id3"))
            val previousPageDetaches = countDetaches(previousPage)
            val nextPageDetaches = countDetaches(nextPage)
            closeShownMessage(carousel, shownPage)
            layoutPages(carousel, idleThreads)
            assertThat(carousel.getShownCount(), equalTo(3))
            assertThat(carousel.getShownContentBlock()?.id, equalTo("id1"))
            assertThat(viewPager.currentItem, equalTo(LOOP_CENTER_POSITION))
            // page of previous message has been moved to place of closed one, it has not been detached nor rebound
            assertThat(recyclerView.pageAt(LOOP_CENTER_POSITION) === previousPage, equalTo(true))
            assertThat(previousPage.itemView.left, equalTo(0))
            assertThat(previousPage.shownMessageId(), equalTo("id1"))
            assertThat(previousPageDetaches(), equalTo(0))
            // and page of next message is still next to it
            assertThat(recyclerView.pageAt(LOOP_CENTER_POSITION + 1) === nextPage, equalTo(true))
            assertThat(nextPage.shownMessageId(), equalTo("id3"))
            assertThat(nextPageDetaches(), equalTo(0))
        }

    @Test
    fun `should show rendered page of next message after first message is closed`() =
        runInSingleThread { idleThreads ->
            val activity = buildActivity(Activity::class.java).setup().get()
            val (carousel, viewPager) = buildCarouselWithMessages(activity, idleThreads, 4)
            showCarousel(activity, carousel, idleThreads)
            val recyclerView = viewPager.getChildAt(0) as RecyclerView
            assertThat(carousel.getShownContentBlock()?.id, equalTo("id1"))
            val shownPage = recyclerView.pageAt(LOOP_CENTER_POSITION)
            val previousPage = recyclerView.pageAt(LOOP_CENTER_POSITION - 1)
            val nextPage = recyclerView.pageAt(LOOP_CENTER_POSITION + 1)
            assertThat(previousPage.shownMessageId(), equalTo("id4"))
            assertThat(nextPage.shownMessageId(), equalTo("id2"))
            val previousPageDetaches = countDetaches(previousPage)
            val nextPageDetaches = countDetaches(nextPage)
            closeShownMessage(carousel, shownPage)
            layoutPages(carousel, idleThreads)
            assertThat(carousel.getShownCount(), equalTo(3))
            assertThat(carousel.getShownContentBlock()?.id, equalTo("id2"))
            assertThat(viewPager.currentItem, equalTo(LOOP_CENTER_POSITION))
            assertThat(recyclerView.pageAt(LOOP_CENTER_POSITION) === nextPage, equalTo(true))
            assertThat(nextPage.itemView.left, equalTo(0))
            assertThat(nextPage.shownMessageId(), equalTo("id2"))
            assertThat(nextPageDetaches(), equalTo(0))
            assertThat(recyclerView.pageAt(LOOP_CENTER_POSITION - 1) === previousPage, equalTo(true))
            assertThat(previousPage.shownMessageId(), equalTo("id4"))
            assertThat(previousPageDetaches(), equalTo(0))
        }

    @Test
    fun `should keep rendered page of last message after another one is closed`() =
        runInSingleThread { idleThreads ->
            val activity = buildActivity(Activity::class.java).setup().get()
            val (carousel, viewPager) = buildCarouselWithMessages(activity, idleThreads, 2)
            showCarousel(activity, carousel, idleThreads)
            val recyclerView = viewPager.getChildAt(0) as RecyclerView
            assertThat(carousel.getShownContentBlock()?.id, equalTo("id1"))
            val shownPage = recyclerView.pageAt(LOOP_CENTER_POSITION)
            val previousPage = recyclerView.pageAt(LOOP_CENTER_POSITION - 1)
            assertThat(previousPage.shownMessageId(), equalTo("id2"))
            val previousPageDetaches = countDetaches(previousPage)
            closeShownMessage(carousel, shownPage)
            layoutPages(carousel, idleThreads)
            // loop is turned off for single message
            assertThat(carousel.getShownCount(), equalTo(1))
            assertThat(carousel.getShownContentBlock()?.id, equalTo("id2"))
            assertThat(viewPager.adapter?.itemCount, equalTo(1))
            assertThat(viewPager.currentItem, equalTo(0))
            assertThat(recyclerView.pageAt(0) === previousPage, equalTo(true))
            assertThat(previousPage.itemView.left, equalTo(0))
            assertThat(previousPage.shownMessageId(), equalTo("id2"))
            assertThat(previousPageDetaches(), equalTo(0))
        }

    @Test
    fun `should keep rendered page of single message after more messages are loaded`() =
        runInSingleThread { idleThreads ->
            val activity = buildActivity(Activity::class.java).setup().get()
            val (carousel, viewPager) = buildCarouselWithMessages(activity, idleThreads, 1)
            showCarousel(activity, carousel, idleThreads)
            val recyclerView = viewPager.getChildAt(0) as RecyclerView
            assertThat(viewPager.adapter?.itemCount, equalTo(1))
            val singlePage = recyclerView.pageAt(0)
            assertThat(singlePage.shownMessageId(), equalTo("id1"))
            val singlePageDetaches = countDetaches(singlePage)
            prepareContentBlockMessages(buildMessages(3))
            Exponea.componentForTesting.inAppContentBlockManager.loadInAppContentBlockPlaceholders()
            idleThreads()
            carousel.reload()
            layoutPages(carousel, idleThreads)
            // loop is turned on
            assertThat(carousel.getShownCount(), equalTo(3))
            assertThat(carousel.getShownContentBlock()?.id, equalTo("id1"))
            assertThat(viewPager.adapter?.itemCount, equalTo(LOOP_WINDOW_SIZE))
            assertThat(viewPager.currentItem, equalTo(LOOP_CENTER_POSITION))
            assertThat(recyclerView.pageAt(LOOP_CENTER_POSITION) === singlePage, equalTo(true))
            assertThat(singlePage.itemView.left, equalTo(0))
            assertThat(singlePage.shownMessageId(), equalTo("id1"))
            assertThat(singlePageDetaches(), equalTo(0))
            assertThat(recyclerView.pageAt(LOOP_CENTER_POSITION + 1).shownMessageId(), equalTo("id2"))
        }

    @Test
    fun `adapter should move window of pages to show another content block`() = runInSingleThread { idleThreads ->
        val adapter = ContentBlockCarouselAdapter(placeholderId = "placeholder_1", onPlaceholderCreated = {})
        adapter.updateData((1..5).map { buildMessage("id$it", type = "html") })
        idleThreads()
        val changes = mutableListOf<String>()
        adapter.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {
            override fun onChanged() {
                changes.add("changed")
            }
            override fun onItemRangeChanged(positionStart: Int, itemCount: Int) {
                changes.add("changed $positionStart $itemCount")
            }
            override fun onItemRangeRemoved(positionStart: Int, itemCount: Int) {
                changes.add("removed $positionStart $itemCount")
            }
            override fun onItemRangeInserted(positionStart: Int, itemCount: Int) {
                changes.add("inserted $positionStart $itemCount")
            }
        })
        // pages are moved, not rebound, so already rendered page of content block is shown
        assertThat(adapter.centerOn(2), equalTo(LOOP_CENTER_POSITION))
        assertThat(changes, equalTo(listOf("removed 0 2", "inserted ${LOOP_WINDOW_SIZE - 2} 2")))
        assertThat(adapter.pagesAroundCenter(), equalTo(listOf(0, 1, 2, 3, 4)))
        changes.clear()
        // nearest page is used, here the one before shown content block
        assertThat(adapter.centerOn(0), equalTo(LOOP_CENTER_POSITION))
        assertThat(changes, equalTo(listOf("removed ${LOOP_WINDOW_SIZE - 2} 2", "inserted 0 2")))
        assertThat(adapter.pagesAroundCenter(), equalTo(listOf(3, 4, 0, 1, 2)))
        changes.clear()
        assertThat(adapter.centerOn(0), equalTo(LOOP_CENTER_POSITION))
        assertThat(changes, equalTo(emptyList()))
    }

    @Test
    fun `should postpone auto scroll until moved pages are laid out`() = runInSingleThread { idleThreads ->
        val activity = buildActivity(Activity::class.java).setup().get()
        val (carousel, viewPager) = buildCarouselWithThreeMessages(activity, idleThreads)
        activity.setContentView(carousel)
        idleThreads()
        layoutCarousel(carousel)
        idleThreads()
        layoutCarousel(carousel)
        assertThat(carousel.hasPendingPageChanges(), equalTo(false))
        // carousel has stopped on next page and pages have been moved, but layout has not been done yet
        viewPager.setCurrentItem(LOOP_CENTER_POSITION + 1, false)
        layoutCarousel(carousel)
        carousel.viewController.contentBlockCarouselAdapter.recenter(LOOP_CENTER_POSITION + 1)
        viewPager.setCurrentItem(LOOP_CENTER_POSITION, false)
        assertThat(carousel.hasPendingPageChanges(), equalTo(true))
        // scroll would be targeted to page by its old position, so it has to wait
        carousel.viewController.scrollToNext()
        assertThat(viewPager.currentItem, equalTo(LOOP_CENTER_POSITION))
        layoutCarousel(carousel)
        assertThat(carousel.hasPendingPageChanges(), equalTo(false))
        carousel.viewController.scrollToNext()
        assertThat(viewPager.currentItem, equalTo(LOOP_CENTER_POSITION + 1))
    }

    @Test
    fun `carousel should describe itself as pager of content blocks for accessibility`() =
        runInSingleThread { idleThreads ->
            val activity = buildActivity(Activity::class.java).setup().get()
            val (carousel, viewPager) = buildCarouselWithThreeMessages(activity, idleThreads)
            showCarousel(activity, carousel, idleThreads)
            // ViewPager2 reports pages of loop instead of content blocks, so carousel takes its role
            assertThat(
                ViewCompat.getImportantForAccessibility(viewPager),
                equalTo(ViewCompat.IMPORTANT_FOR_ACCESSIBILITY_NO)
            )
            assertThat(
                ViewCompat.getImportantForAccessibility(carousel),
                equalTo(ViewCompat.IMPORTANT_FOR_ACCESSIBILITY_YES)
            )
            val info = AccessibilityNodeInfoCompat.obtain()
            ViewCompat.onInitializeAccessibilityNodeInfo(carousel, info)
            assertThat(info.className?.toString(), equalTo(viewPager.accessibilityClassName.toString()))
            assertThat(info.collectionInfo.columnCount, equalTo(3))
            assertThat(info.isScrollable, equalTo(true))
            assertThat(info.actionList.contains(AccessibilityActionCompat.ACTION_SCROLL_FORWARD), equalTo(true))
            assertThat(info.actionList.contains(AccessibilityActionCompat.ACTION_SCROLL_BACKWARD), equalTo(true))
        }

    @Test
    fun `carousel with single content block should not be scrollable for accessibility`() =
        runInSingleThread { idleThreads ->
            val activity = buildActivity(Activity::class.java).setup().get()
            val (carousel, viewPager) = buildCarouselWithMessages(activity, idleThreads, 1)
            showCarousel(activity, carousel, idleThreads)
            val info = AccessibilityNodeInfoCompat.obtain()
            ViewCompat.onInitializeAccessibilityNodeInfo(carousel, info)
            assertThat(info.collectionInfo.columnCount, equalTo(1))
            assertThat(info.isScrollable, equalTo(false))
            assertThat(info.actionList.contains(AccessibilityActionCompat.ACTION_SCROLL_FORWARD), equalTo(false))
            assertThat(info.actionList.contains(AccessibilityActionCompat.ACTION_SCROLL_BACKWARD), equalTo(false))
            assertThat(
                carousel.performAccessibilityAction(AccessibilityNodeInfoCompat.ACTION_SCROLL_FORWARD, null),
                equalTo(false)
            )
            assertThat(viewPager.currentItem, equalTo(0))
        }

    @Test
    fun `carousel should scroll between content blocks by accessibility actions`() =
        runInSingleThread { idleThreads ->
            val activity = buildActivity(Activity::class.java).setup().get()
            val (carousel, viewPager) = buildCarouselWithThreeMessages(activity, idleThreads)
            showCarousel(activity, carousel, idleThreads)
            assertThat(carousel.getShownIndex(), equalTo(0))
            assertThat(
                carousel.performAccessibilityAction(AccessibilityNodeInfoCompat.ACTION_SCROLL_FORWARD, null),
                equalTo(true)
            )
            assertThat(viewPager.currentItem, equalTo(LOOP_CENTER_POSITION + 1))
            settleOnPage(carousel, viewPager, LOOP_CENTER_POSITION + 1)
            layoutPages(carousel, idleThreads)
            assertThat(carousel.getShownIndex(), equalTo(1))
            assertThat(viewPager.currentItem, equalTo(LOOP_CENTER_POSITION))
            // backward twice, so carousel wraps from first to last content block
            repeat(2) {
                assertThat(
                    carousel.performAccessibilityAction(AccessibilityNodeInfoCompat.ACTION_SCROLL_BACKWARD, null),
                    equalTo(true)
                )
                assertThat(viewPager.currentItem, equalTo(LOOP_CENTER_POSITION - 1))
                settleOnPage(carousel, viewPager, LOOP_CENTER_POSITION - 1)
                layoutPages(carousel, idleThreads)
            }
            assertThat(carousel.getShownIndex(), equalTo(2))
        }

    @Test
    fun `carousel should send events of pager with index and count of content blocks`() =
        runInSingleThread { idleThreads ->
            val activity = buildActivity(Activity::class.java).setup().get()
            enableAccessibility(activity)
            val (carousel, viewPager) = buildCarouselWithThreeMessages(activity, idleThreads)
            // parent of carousel receives all accessibility events that carousel sends or forwards
            val sentEvents = mutableListOf<AccessibilityEvent>()
            val carouselParent = object : FrameLayout(activity) {
                @Suppress("DEPRECATION")
                override fun onRequestSendAccessibilityEvent(child: View, event: AccessibilityEvent): Boolean {
                    sentEvents.add(AccessibilityEvent.obtain(event))
                    return super.onRequestSendAccessibilityEvent(child, event)
                }
            }
            carouselParent.addView(carousel)
            activity.setContentView(carouselParent)
            layoutPages(carousel, idleThreads)
            // last message, then wrap to the first one
            listOf(1, 2, 0).forEach { expectedIndex ->
                sentEvents.clear()
                // ViewPager2 reports scroll to next page by its position
                val pagerEvent = buildAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SCROLLED).apply {
                    className = viewPager.accessibilityClassName
                    itemCount = LOOP_WINDOW_SIZE
                    fromIndex = LOOP_CENTER_POSITION + 1
                    toIndex = LOOP_CENTER_POSITION + 1
                    scrollDeltaX = viewPager.width
                }
                viewPager.requestSendAccessibilityEvent(viewPager.getChildAt(0), pagerEvent)
                val sentEvent = sentEvents.single { it.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED }
                assertThat(
                    sentEvent.className?.toString(),
                    equalTo(ContentBlockCarouselAccessibilityDelegate.PAGER_CLASS_NAME)
                )
                assertThat(sentEvent.itemCount, equalTo(3))
                assertThat(sentEvent.fromIndex, equalTo(expectedIndex))
                assertThat(sentEvent.toIndex, equalTo(expectedIndex))
                // direction of scroll is kept, accessibility services need it to announce the page
                assertThat(sentEvent.scrollDeltaX, equalTo(viewPager.width))
                settleOnPage(carousel, viewPager, LOOP_CENTER_POSITION + 1)
                layoutPages(carousel, idleThreads)
                assertThat(carousel.getShownIndex(), equalTo(expectedIndex))
            }
            // events of page content are forwarded as they are
            sentEvents.clear()
            val contentEvent = buildAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SCROLLED).apply {
                className = "android.webkit.WebView"
                itemCount = 7
                fromIndex = 4
            }
            viewPager.requestSendAccessibilityEvent(viewPager.getChildAt(0), contentEvent)
            val sentContentEvent = sentEvents.single { it.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED }
            assertThat(sentContentEvent.className?.toString(), equalTo("android.webkit.WebView"))
            assertThat(sentContentEvent.itemCount, equalTo(7))
            assertThat(sentContentEvent.fromIndex, equalTo(4))
        }

    @Test
    fun `page should report index of content block instead of its position for accessibility`() =
        runInSingleThread { idleThreads ->
            val activity = buildActivity(Activity::class.java).setup().get()
            enableAccessibility(activity)
            val (carousel, viewPager) = buildCarouselWithThreeMessages(activity, idleThreads)
            showCarousel(activity, carousel, idleThreads)
            val recyclerView = viewPager.getChildAt(0) as RecyclerView
            val contentBlockIndexOfPage = { position: Int ->
                val page = recyclerView.pageAt(position)
                // RecyclerView writes position of page, then delegate of page replaces it
                assertThat(
                    ViewCompat.getAccessibilityDelegate(page.itemView)
                        is RecyclerViewAccessibilityDelegate.ItemDelegate,
                    equalTo(true)
                )
                val info = AccessibilityNodeInfoCompat.obtain()
                ViewCompat.onInitializeAccessibilityNodeInfo(page.itemView, info)
                info.collectionItemInfo.columnIndex
            }
            assertThat(contentBlockIndexOfPage(LOOP_CENTER_POSITION - 1), equalTo(2))
            assertThat(contentBlockIndexOfPage(LOOP_CENTER_POSITION), equalTo(0))
            assertThat(contentBlockIndexOfPage(LOOP_CENTER_POSITION + 1), equalTo(1))
            // last message is shown, so next page wraps to the first one
            repeat(2) {
                settleOnPage(carousel, viewPager, LOOP_CENTER_POSITION + 1)
                layoutPages(carousel, idleThreads)
            }
            assertThat(carousel.getShownIndex(), equalTo(2))
            assertThat(contentBlockIndexOfPage(LOOP_CENTER_POSITION - 1), equalTo(1))
            assertThat(contentBlockIndexOfPage(LOOP_CENTER_POSITION), equalTo(2))
            assertThat(contentBlockIndexOfPage(LOOP_CENTER_POSITION + 1), equalTo(0))
        }

    @Suppress("DEPRECATION")
    private fun buildAccessibilityEvent(eventType: Int): AccessibilityEvent = AccessibilityEvent.obtain(eventType)

    /**
     * Turns on accessibility, as it is with running accessibility service. Views and context
     * may use different instances of manager.
     */
    private fun enableAccessibility(context: Context) {
        val viewsManager = ReflectionHelpers.callStaticMethod<AccessibilityManager>(
            AccessibilityManager::class.java,
            "getInstance",
            ReflectionHelpers.ClassParameter.from(Context::class.java, context)
        )
        val contextManager = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        shadowOf(viewsManager).setEnabled(true)
        shadowOf(contextManager).setEnabled(true)
    }

    private fun buildCarouselWithThreeMessages(
        context: Context,
        idleThreads: () -> Unit
    ) = buildCarouselWithMessages(context, idleThreads, 3)

    /**
     * Messages "id1", "id2", ... are shown in this order and they are removed from carousel by interaction.
     */
    private fun buildMessages(count: Int): ArrayList<InAppContentBlock> {
        val htmlMessageContent = mapOf("html" to buildHtmlMessageContent())
        return ArrayList(
            (1..count).map {
                buildMessage(
                    "id$it",
                    priority = 100 - it,
                    data = htmlMessageContent,
                    type = "html",
                    rawFrequency = InAppContentBlockFrequency.UNTIL_VISITOR_INTERACTS.name.lowercase()
                )
            }
        )
    }

    private fun buildCarouselWithMessages(
        context: Context,
        idleThreads: () -> Unit,
        count: Int
    ): Pair<ContentBlockCarouselView, ViewPager2> {
        prepareContentBlockMessages(buildMessages(count))
        initSdk()
        idleThreads()
        Exponea.componentForTesting.inAppContentBlockManager.loadInAppContentBlockPlaceholders()
        idleThreads()
        val carousel = Exponea.getInAppContentBlocksCarousel(context, "placeholder_1")
        assertNotNull(carousel)
        return carousel to carousel.findViewById(R.id.content_block_carousel_pager)
    }

    /**
     * Simulates carousel that has been scrolled to page at `position` and stopped there.
     */
    private fun settleOnPage(carousel: ContentBlockCarouselView, viewPager: ViewPager2, position: Int) {
        viewPager.setCurrentItem(position, false)
        carousel.viewController.onPageScrollStateChanged(ViewPager2.SCROLL_STATE_IDLE, viewPager.currentItem)
    }

    /**
     * Runs layout pass of carousel with size of its parent, so result does not depend on scheduling of frames.
     */
    /**
     * Shows carousel in activity and waits for its pages.
     */
    private fun showCarousel(activity: Activity, carousel: ContentBlockCarouselView, idleThreads: () -> Unit) {
        activity.setContentView(carousel)
        layoutPages(carousel, idleThreads)
    }

    private fun layoutPages(carousel: ContentBlockCarouselView, idleThreads: () -> Unit) {
        idleThreads()
        layoutCarousel(carousel)
        idleThreads()
        layoutCarousel(carousel)
    }

    private fun RecyclerView.pageAt(position: Int): ContentBlockCarouselViewHolder {
        val holder = findViewHolderForAdapterPosition(position)
        assertNotNull(holder, "Page at position $position is not prepared")
        return holder as ContentBlockCarouselViewHolder
    }

    private fun ContentBlockCarouselViewHolder.shownMessageId() =
        getContentBlockPlaceholderView()?.controller?.assignedMessage?.id

    /**
     * Counts how many times page has been detached from window, that means its content has to be rendered again.
     */
    private fun countDetaches(page: ContentBlockCarouselViewHolder): () -> Int {
        var detachCount = 0
        page.itemView.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                // no action
            }
            override fun onViewDetachedFromWindow(v: View) {
                detachCount++
            }
        })
        return { detachCount }
    }

    /**
     * Closes shown message by its close button, same order as InAppContentBlockViewController.onUrlClick does.
     */
    private fun closeShownMessage(carousel: ContentBlockCarouselView, page: ContentBlockCarouselViewHolder) {
        val shown = carousel.getShownContentBlock()
        assertNotNull(shown)
        (Exponea.componentForTesting.inAppContentBlockManager as InAppContentBlockActionDispatcher)
            .onClose("placeholder_1", shown)
        page.getContentBlockPlaceholderView()!!.behaviourCallback.onCloseClicked("placeholder_1", shown)
    }

    private fun layoutCarousel(carousel: ContentBlockCarouselView) {
        val parent = carousel.parent as View
        carousel.measure(
            View.MeasureSpec.makeMeasureSpec(parent.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(parent.height, View.MeasureSpec.EXACTLY)
        )
        carousel.layout(0, 0, parent.width, parent.height)
    }

    @Test
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should keep content block snapshot after reload`() = runInSingleThread { idleThreads ->
        prepareContentBlockMessages(
            arrayListOf(
                buildMessage("id1", type = "html", data = mapOf("html" to buildHtmlMessageContent()))
            )
        )
        initSdk()
        idleThreads()
        Exponea.componentForTesting.inAppContentBlockManager.loadInAppContentBlockPlaceholders()
        idleThreads()
        val carousel = Exponea.getInAppContentBlocksCarousel(
            ApplicationProvider.getApplicationContext(),
            "placeholder_1"
        )
        assertNotNull(carousel)
        carousel.reload()
        idleThreads()
        val shown = carousel.getShownContentBlock()
        assertNotNull(shown)
        val managerInstance = Exponea.componentForTesting.inAppContentBlockManager
            .getAllInAppContentBlocksForPlaceholder("placeholder_1")
            .first { it.id == shown.id }
        assertTrue(shown !== managerInstance)
    }

    @Test
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should close all messages safely`() = runInSingleThread { idleThreads ->
        val htmlMessageContent = mapOf("html" to buildHtmlMessageContent())
        val untilInteraction = InAppContentBlockFrequency.UNTIL_VISITOR_INTERACTS.name.lowercase()
        prepareContentBlockMessages(
            arrayListOf(
                buildMessage(
                    "id1",
                    priority = 30,
                    data = htmlMessageContent,
                    type = "html",
                    rawFrequency = untilInteraction
                ),
                buildMessage(
                    "id2",
                    priority = 20,
                    data = htmlMessageContent,
                    type = "html",
                    rawFrequency = untilInteraction
                ),
                buildMessage(
                    "id3",
                    priority = 10,
                    data = htmlMessageContent,
                    type = "html",
                    rawFrequency = untilInteraction
                )
            )
        )
        initSdk()
        idleThreads()
        Exponea.componentForTesting.inAppContentBlockManager.loadInAppContentBlockPlaceholders()
        idleThreads()
        val carousel = Exponea.getInAppContentBlocksCarousel(
            ApplicationProvider.getApplicationContext(),
            "placeholder_1"
        )
        assertNotNull(carousel)
        val changeCounts = mutableListOf<Int>()
        var noMessageFoundCount = 0
        carousel.behaviourCallback = object : EmptyCarouselBehaviourCallback() {
            override fun onMessagesChanged(count: Int, messages: List<InAppContentBlock>) {
                changeCounts.add(count)
            }
            override fun onNoMessageFound(placeholderId: String) {
                noMessageFoundCount++
            }
        }
        var createdCbView: InAppContentBlockPlaceholderView? = null
        carousel.viewController.contentBlockCarouselAdapter = ContentBlockCarouselAdapter(
            placeholderId = "placeholder_1",
            onPlaceholderCreated = {
                carousel.viewController.modifyPlaceholderBehaviour(it)
                createdCbView = it
            }
        )
        carousel.reload()
        idleThreads()
        assertEquals(3, carousel.getShownCount())
        carousel.viewController.contentBlockCarouselAdapter.createViewHolder(carousel, 0)
        assertNotNull(createdCbView)
        assertFalse(createdCbView!!.controller.reloadAfterAction)
        repeat(3) {
            val shown = carousel.getShownContentBlock()
            assertNotNull(shown)
            // same order as InAppContentBlockViewController.onUrlClick does
            (Exponea.componentForTesting.inAppContentBlockManager as InAppContentBlockActionDispatcher)
                .onClose("placeholder_1", shown)
            createdCbView!!.behaviourCallback.onCloseClicked("placeholder_1", shown)
            idleThreads()
        }
        assertEquals(0, carousel.getShownCount())
        assertEquals(-1, carousel.getShownIndex())
        assertNull(carousel.getShownContentBlock())
        assertEquals(listOf(3, 2, 1, 0), changeCounts)
        // closing of last message notifies only onMessagesChanged, onNoMessageFound is reserved for reload
        assertEquals(0, noMessageFoundCount)
    }

    @Test
    fun `deepCopy should not fail for personalized data without loadedAt`() {
        val source = buildMessage("id1", type = "html", data = mapOf("html" to buildHtmlMessageContent()))
        source.personalizedData = InAppContentBlockPersonalizedData(
            blockId = "id1",
            rawStatus = "ok",
            timeToLive = null,
            rawHasTrackingConsent = null,
            variantId = null,
            variantName = null,
            rawContentType = "html",
            content = mapOf("html" to buildHtmlMessageContent())
        )
        val copy = source.deepCopy()
        assertTrue(copy !== source)
        assertNull(copy.personalizedData?.loadedAt)
        assertEquals(source.htmlContent, copy.htmlContent)
    }

    @Test
    // PAUSED looper queues posted tasks, so both reloads are in progress at once
    @LooperMode(LooperMode.Mode.PAUSED)
    fun `should not notify callbacks of outdated reload`() = runInSingleThread { idleThreads ->
        prepareContentBlockMessages(
            arrayListOf(
                buildMessage("id1", type = "html", data = mapOf("html" to buildHtmlMessageContent()))
            )
        )
        initSdk()
        idleThreads()
        Exponea.componentForTesting.inAppContentBlockManager.loadInAppContentBlockPlaceholders()
        idleThreads()
        val carousel = Exponea.getInAppContentBlocksCarousel(
            ApplicationProvider.getApplicationContext(),
            "placeholder_1"
        )
        assertNotNull(carousel)
        idleThreads()
        val changeCounts = mutableListOf<Int>()
        carousel.behaviourCallback = object : EmptyCarouselBehaviourCallback() {
            override fun onMessagesChanged(count: Int, messages: List<InAppContentBlock>) {
                changeCounts.add(count)
            }
        }
        // second reload supersedes first one before any of them is processed
        carousel.reload()
        carousel.reload()
        idleThreads()
        assertEquals(listOf(1), changeCounts)
        assertEquals(1, carousel.getShownCount())
    }

    private fun prepareLoadedCarouselPlaceholderView(
        idleThreads: () -> Unit,
        htmlContent: String = buildHtmlMessageContent(),
        behaviourCallback: ContentBlockCarouselCallback? = null
    ): Pair<ContentBlockCarouselView, InAppContentBlockPlaceholderView> {
        prepareContentBlockMessages(
            arrayListOf(
                buildMessage(
                    "id1",
                    type = "html",
                    data = mapOf("html" to htmlContent)
                )
            ))
        initSdk()
        idleThreads()
        Exponea.componentForTesting.inAppContentBlockManager.loadInAppContentBlockPlaceholders()
        idleThreads()
        val carousel = Exponea.getInAppContentBlocksCarousel(
            ApplicationProvider.getApplicationContext(),
            "placeholder_1"
        )
        assertNotNull(carousel)
        behaviourCallback?.let { carousel.behaviourCallback = it }
        var createdCbView: InAppContentBlockPlaceholderView? = null
        carousel.viewController.contentBlockCarouselAdapter = ContentBlockCarouselAdapter(
            placeholderId = "placeholder_1",
            onPlaceholderCreated = {
                carousel.viewController.modifyPlaceholderBehaviour(it)
                createdCbView = it
            }
        )
        carousel.reload()
        idleThreads()
        val cbViewHolder = carousel.viewController.contentBlockCarouselAdapter.createViewHolder(carousel, 0)
        cbViewHolder.updateContent(carousel.getShownContentBlock())
        val placeholderView = requireNotNull(createdCbView)
        placeholderView.controller.loadContent(false)
        idleThreads()
        return carousel to placeholderView
    }

    private fun buildHtmlWithExplicitDeepLinkAction(deepLinkUrl: String): String {
        return """
            <html>
            <body>
            <div class="in-app-message-wrapper">
                <div class="in-app-message modal-in-app-message">
                    <div class="close-icon" data-actiontype="close"></div>
                    <div class="content">
                        <div class="buttons">
                            <span class="button" data-actiontype="deep-link" data-link="$deepLinkUrl">
                                Universal link
                            </span>
                        </div>
                    </div>
                </div>
            </div>
            </body>
            </html>
        """.trimIndent()
    }

    @Test
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should keep force refresh when forced reload is superseded by non-forced reload`() =
        runInSingleThread { idleThreads ->
            val reloads = recordCarouselReloads(idleThreads) { carousel ->
                // forced reload (integrator) superseded by non-forced reload (view attach) before it runs
                ShadowLooper.pauseMainLooper()
                carousel.viewController.reload(forceRefresh = true)
                carousel.viewController.reload(forceRefresh = false)
                ShadowLooper.unPauseMainLooper()
                idleThreads()
            }
            assertThat(reloads, equalTo(listOf<String?>("true")))
        }

    @Test
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should not force refresh after forced reload has been applied`() = runInSingleThread { idleThreads ->
        val reloads = recordCarouselReloads(idleThreads) { carousel ->
            carousel.viewController.reload(forceRefresh = true)
            idleThreads()
            carousel.viewController.reload(forceRefresh = false)
            idleThreads()
        }
        assertThat(reloads, equalTo(listOf<String?>("true", "false")))
    }

    @Test
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should not force refresh again when forced fetch finished before newer reload`() =
        runInSingleThread { idleThreads ->
            val reloads = recordCarouselReloads(idleThreads) { carousel ->
                ShadowLooper.pauseMainLooper()
                carousel.viewController.reload(forceRefresh = true)
                // runs only background step of forced reload (fetch), its result is not applied yet
                ShadowLooper.runMainLooperOneTask()
                carousel.viewController.reload(forceRefresh = false)
                ShadowLooper.unPauseMainLooper()
                idleThreads()
            }
            assertThat(reloads, equalTo(listOf<String?>("true", "false")))
        }

    /**
     * Returns `forceRefresh` values of carousel reloads that went through content loading
     */
    private fun recordCarouselReloads(
        idleThreads: () -> Unit,
        action: (ContentBlockCarouselView) -> Unit
    ): List<String?> {
        prepareContentBlockMessages(
            arrayListOf(
                buildMessage("id1", type = "html", data = mapOf("html" to buildHtmlMessageContent()))
            )
        )
        initSdk()
        idleThreads()
        Exponea.componentForTesting.inAppContentBlockManager.loadInAppContentBlockPlaceholders()
        idleThreads()
        val carousel = Exponea.getInAppContentBlocksCarousel(
            ApplicationProvider.getApplicationContext(),
            "placeholder_1"
        )
        assertNotNull(carousel)
        val loggerCallback = RecordingLoggerCallback()
        val previousLoggerLevel = Logger.level
        Logger.level = Logger.Level.DEBUG
        Exponea.registerLoggerCallback(loggerCallback)
        try {
            action(carousel)
        } finally {
            Exponea.unregisterLoggerCallback(loggerCallback)
            Logger.level = previousLoggerLevel
        }
        return loggerCallback.logs.toList()
            .map { it.second }
            .filter { it.startsWith("InAppCB timing: ") }
            .map { parseInAppContentBlockTimingLog(it) }
            .filter { it["source"] == "carousel_reloaded" }
            .map { it["forceRefresh"] }
    }

    private fun prepareContentBlockMessages(messages: ArrayList<InAppContentBlock>) {
        every {
            anyConstructed<FetchManagerImpl>().fetchStaticInAppContentBlocks(any<ProjectConfig>(), any(), any())
        } answers {
            arg<(Result<ArrayList<InAppContentBlock>?>) -> Unit>(1).invoke(Result(true, messages))
        }
        every {
            anyConstructed<InAppContentBlockManagerImpl>().loadInAppContentBlockPlaceholders()
        } answers {
            callOriginal()
        }
    }

    private fun initSdk() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        skipInstallEvent()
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
}

open class EmptyCarouselBehaviourCallback(
    override val overrideDefaultBehavior: Boolean = false,
    override val trackActions: Boolean = true
) : ContentBlockCarouselCallback {
    override fun onMessageShown(placeholderId: String, contentBlock: InAppContentBlock, index: Int, count: Int) {
        // nothing to do
    }

    override fun onMessagesChanged(count: Int, messages: List<InAppContentBlock>) {
        // nothing to do
    }

    override fun onNoMessageFound(placeholderId: String) {
        // nothing to do
    }

    override fun onError(placeholderId: String, contentBlock: InAppContentBlock?, errorMessage: String) {
        // nothing to do
    }

    override fun onCloseClicked(placeholderId: String, contentBlock: InAppContentBlock) {
        // nothing to do
    }

    override fun onActionClicked(
        placeholderId: String,
        contentBlock: InAppContentBlock,
        action: InAppContentBlockAction
    ) {
        // nothing to do
    }

    override fun onHeightUpdate(placeholderId: String, height: Int) {
        // nothing to do
    }
}
