package com.exponea.sdk.manager

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.appcompat.widget.AppCompatDrawableManager
import androidx.test.core.app.ApplicationProvider
import com.exponea.sdk.Exponea
import com.exponea.sdk.R
import com.exponea.sdk.manager.TrackingConsentManager.MODE.CONSIDER_CONSENT
import com.exponea.sdk.mockkConstructorFix
import com.exponea.sdk.models.Constants
import com.exponea.sdk.models.CustomerIds
import com.exponea.sdk.models.DateFilter
import com.exponea.sdk.models.EventType
import com.exponea.sdk.models.ExponeaConfiguration
import com.exponea.sdk.models.ExportedEvent
import com.exponea.sdk.models.FetchError
import com.exponea.sdk.models.FlushMode
import com.exponea.sdk.models.InAppMessage
import com.exponea.sdk.models.InAppMessageButton
import com.exponea.sdk.models.InAppMessageCallback
import com.exponea.sdk.models.InAppMessageDisplayState
import com.exponea.sdk.models.InAppMessageFrequency
import com.exponea.sdk.models.InAppMessagePayloadButton
import com.exponea.sdk.models.InAppMessageTest
import com.exponea.sdk.models.InAppMessageType
import com.exponea.sdk.models.ProjectConfig
import com.exponea.sdk.models.Result
import com.exponea.sdk.models.eventfilter.EventFilter
import com.exponea.sdk.models.eventfilter.EventPropertyFilter
import com.exponea.sdk.models.eventfilter.StringConstraint
import com.exponea.sdk.repository.CustomerIdsRepository
import com.exponea.sdk.repository.DrawableCache
import com.exponea.sdk.repository.EventRepository
import com.exponea.sdk.repository.FontCache
import com.exponea.sdk.repository.InAppMessageDisplayStateRepository
import com.exponea.sdk.repository.InAppMessagesCache
import com.exponea.sdk.repository.VolatileInAppMessagesETagStore
import com.exponea.sdk.services.ExponeaContextProvider
import com.exponea.sdk.services.IntegrationConfigFactory
import com.exponea.sdk.telemetry.TelemetryManager
import com.exponea.sdk.telemetry.upload.SentryTelemetryUpload
import com.exponea.sdk.testutil.MockFile
import com.exponea.sdk.testutil.runInSingleThread
import com.exponea.sdk.testutil.waitForIt
import com.exponea.sdk.util.ExponeaGson
import com.exponea.sdk.util.currentTimeSeconds
import com.exponea.sdk.util.runOnBackgroundThread
import com.exponea.sdk.view.InAppMessagePresenter
import io.mockk.Runs
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import io.mockk.spyk
import io.mockk.unmockkConstructor
import io.mockk.verify
import io.mockk.verifySequence
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.hamcrest.CoreMatchers.equalTo
import org.hamcrest.CoreMatchers.nullValue
import org.hamcrest.MatcherAssert.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
internal class InAppMessageManagerImplTest {
    private lateinit var fetchManager: FetchManager
    private lateinit var customerIdsRepository: CustomerIdsRepository
    private lateinit var inAppMessageDisplayStateRepository: InAppMessageDisplayStateRepository
    private lateinit var messagesCache: InAppMessagesCache
    private lateinit var drawableCache: DrawableCache
    private lateinit var fontCache: FontCache
    private lateinit var presenter: InAppMessagePresenter
    private lateinit var manager: InAppMessageManagerImpl
    private lateinit var mockActivity: Activity
    private lateinit var trackingConsentManager: TrackingConsentManager
    private lateinit var projectFactory: IntegrationConfigFactory

    @Before
    fun disableTelemetry() {
        mockkConstructorFix(SentryTelemetryUpload::class) {
            every { anyConstructed<SentryTelemetryUpload>().sendSentryEnvelope(any(), any()) }
        }
        every { anyConstructed<SentryTelemetryUpload>().sendSentryEnvelope(any(), any()) } answers {
            secondArg<(kotlin.Result<Unit>) -> Unit>().invoke(kotlin.Result.success(Unit))
        }
    }

    @Before
    fun before() {
        Exponea.telemetry = null
        ExponeaContextProvider.applicationIsForeground = true
        fetchManager = mockk()
        messagesCache = mockk()
        var messageCacheTimestamp = 0L
        every { messagesCache.set(any()) } answers {
            messageCacheTimestamp = System.currentTimeMillis()
            every { messagesCache.getTimestamp() } returns messageCacheTimestamp
        }
        every { messagesCache.getTimestamp() } returns messageCacheTimestamp
        every { messagesCache.get() } returns arrayListOf()
        drawableCache = mockk()
        every { drawableCache.has(any()) } returns false
        every { drawableCache.preload(any(), any()) } answers {
            lastArg<((Boolean) -> Unit)?>()?.invoke(true)
        }
        every { drawableCache.clear() } just Runs
        fontCache = mockk()
        every { fontCache.has(any()) } returns false
        every { fontCache.preload(any(), any()) } answers {
            lastArg<((Boolean) -> Unit)?>()?.invoke(true)
        }
        every { fontCache.clear() } just Runs
        customerIdsRepository = mockk()
        every { customerIdsRepository.get() } returns CustomerIds(cookie = "mock-cookie")
        inAppMessageDisplayStateRepository = mockk()
        every { inAppMessageDisplayStateRepository.get(any()) } returns InAppMessageDisplayState(null, null)
        every { inAppMessageDisplayStateRepository.setDisplayed(any(), any()) } just Runs
        every { inAppMessageDisplayStateRepository.setInteracted(any(), any()) } just Runs
        presenter = mockk()
        every { presenter.show(any(), any(), any(), any(), any(), any(), any(), any()) } returns mockk()
        every { presenter.isPresenting() } returns false
        every { presenter.context } returns ApplicationProvider.getApplicationContext()
        trackingConsentManager = mockk()
        every { trackingConsentManager.trackInAppMessageError(any(), any(), any()) } just Runs
        every { trackingConsentManager.trackInAppMessageClose(any(), any(), any(), any()) } just Runs
        every { trackingConsentManager.trackInAppMessageClick(any(), any(), any(), any()) } just Runs
        every { trackingConsentManager.trackInAppMessageShown(any(), any()) } just Runs
        val configuration = ExponeaConfiguration(integrationConfig = ProjectConfig(projectToken = "mock-token"))
        projectFactory = IntegrationConfigFactory(configuration)
        manager = InAppMessageManagerImpl(
            customerIdsRepository,
            messagesCache,
            fetchManager,
            inAppMessageDisplayStateRepository,
            drawableCache,
            fontCache,
            presenter,
            trackingConsentManager,
            projectFactory,
            VolatileInAppMessagesETagStore()
        )
        mockActivity = Robolectric.buildActivity(Activity::class.java, Intent()).get()
        Exponea.inAppMessageActionCallback = Constants.InApps.defaultInAppMessageDelegate
    }

    @After
    fun after() {
        runCatching { unmockkConstructor(SentryTelemetryUpload::class) }
        runCatching { unmockkConstructor(TelemetryManager::class) }
        Exponea.telemetry = null
        Exponea.isStopped = false
    }

    @Test
    fun `should gracefully fail to preload with fetch error`() {
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            arg<(Result<FetchError>) -> Unit>(6).invoke(Result(false, FetchError(null, "error")))
        }
        waitForIt {
            manager.reload { result ->
                it.assertTrue(result.isFailure)
                verify(exactly = 0) { messagesCache.set(any()) }
                it()
            }
        }
    }

    @Test
    fun `should preload messages`() {
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            arg<(Result<List<InAppMessage>>) -> Unit>(5).invoke(
                Result(true, arrayListOf(InAppMessageTest.buildInAppMessageWithRichstyle()))
            )
        }
        every { drawableCache.preload(any(), any()) } answers {
            secondArg<((Boolean) -> Unit)?>()?.invoke(true)
        }

        waitForIt {
            manager.reload { result ->
                it.assertTrue(result.isSuccess)
                verify(exactly = 1) {
                    messagesCache.set(arrayListOf(InAppMessageTest.buildInAppMessageWithRichstyle()))
                }
                it()
            }
        }
    }

    @Test
    fun `should remove expired messages from cache and skip their resources`() = runInSingleThread { idleThreads ->
        val expired = InAppMessageTest.buildInAppMessageWithRichstyle(
            id = "expired",
            imageUrl = "expired_image",
            dateFilter = DateFilter(true, null, (currentTimeSeconds() - 1).toInt())
        )
        val valid = InAppMessageTest.buildInAppMessageWithRichstyle(id = "valid", imageUrl = "valid_image")
        every {
            fetchManager.fetchInAppMessages(any<ProjectConfig>(), any(), any(), any(), any(), any(), any())
        } answers {
            arg<(Result<List<InAppMessage>>) -> Unit>(5).invoke(Result(true, arrayListOf(expired, valid)))
        }

        manager.reload()
        idleThreads()

        verify(exactly = 1) { messagesCache.set(listOf(valid)) }
        verify(exactly = 1) {
            drawableCache.preload(match { it.contains("valid_image") && !it.contains("expired_image") }, any())
        }
    }

    @Test
    fun `should retain frequency blocked messages without preloading resources`() = runInSingleThread { idleThreads ->
        val onlyOnce = InAppMessageTest.buildInAppMessageWithRichstyle(
            id = "only-once", frequency = InAppMessageFrequency.ONLY_ONCE.value, imageUrl = "only_once_image"
        )
        val oncePerVisit = InAppMessageTest.buildInAppMessageWithRichstyle(
            id = "once-per-visit", frequency = InAppMessageFrequency.ONCE_PER_VISIT.value, imageUrl = "visit_image"
        )
        val untilInteracted = InAppMessageTest.buildInAppMessageWithRichstyle(
            id = "until-interacted",
            frequency = InAppMessageFrequency.UNTIL_VISITOR_INTERACTS.value,
            imageUrl = "interacted_image"
        )
        val eligible = InAppMessageTest.buildInAppMessageWithRichstyle(
            id = "eligible", frequency = InAppMessageFrequency.ALWAYS.value, imageUrl = "eligible_image"
        )
        val now = Date()
        manager.sessionStarted(now)
        every { inAppMessageDisplayStateRepository.get(onlyOnce) } returns InAppMessageDisplayState(now, null)
        every { inAppMessageDisplayStateRepository.get(oncePerVisit) } returns InAppMessageDisplayState(now, null)
        every { inAppMessageDisplayStateRepository.get(untilInteracted) } returns InAppMessageDisplayState(null, now)
        every { inAppMessageDisplayStateRepository.get(eligible) } returns InAppMessageDisplayState(null, null)
        every {
            fetchManager.fetchInAppMessages(any<ProjectConfig>(), any(), any(), any(), any(), any(), any())
        } answers {
            arg<(Result<List<InAppMessage>>) -> Unit>(5).invoke(
                Result(true, arrayListOf(onlyOnce, oncePerVisit, untilInteracted, eligible))
            )
        }

        manager.reload()
        idleThreads()

        verify(exactly = 1) { messagesCache.set(listOf(onlyOnce, oncePerVisit, untilInteracted, eligible)) }
        verify(exactly = 1) {
            drawableCache.preload(match {
                it.contains("eligible_image") &&
                    !it.contains("only_once_image") &&
                    !it.contains("visit_image") &&
                    !it.contains("interacted_image")
            }, any())
        }
    }

    @Test
    fun `should reconsider once per visit messages for preload in new session`() = runInSingleThread { idleThreads ->
        val message = InAppMessageTest.buildInAppMessageWithRichstyle(
            frequency = InAppMessageFrequency.ONCE_PER_VISIT.value,
            imageUrl = "visit_image"
        )
        val displayed = Date()
        every { inAppMessageDisplayStateRepository.get(message) } returns InAppMessageDisplayState(displayed, null)
        every {
            fetchManager.fetchInAppMessages(any<ProjectConfig>(), any(), any(), any(), any(), any(), any())
        } answers {
            arg<(Result<List<InAppMessage>>) -> Unit>(5).invoke(Result(true, arrayListOf(message)))
        }

        manager.sessionStarted(displayed)
        manager.reload()
        idleThreads()
        verify(exactly = 1) { drawableCache.preload(emptyList(), any()) }

        manager.sessionStarted(Date(displayed.time + 1))
        manager.reload()
        idleThreads()
        verify(exactly = 1) { drawableCache.preload(listOf("visit_image"), any()) }
    }

    @Test
    fun `should prune expired cached messages after a 304 response`() = runInSingleThread { idleThreads ->
        val expired = InAppMessageTest.buildInAppMessageWithRichstyle(
            id = "expired",
            dateFilter = DateFilter(true, null, (currentTimeSeconds() - 1).toInt())
        )
        val valid = InAppMessageTest.buildInAppMessageWithRichstyle(id = "valid")
        val etag = "\"in-app-etag\""
        every { messagesCache.get() } returns listOf(expired, valid)
        every { messagesCache.getTimestamp() } returns 1L
        every {
            fetchManager.fetchInAppMessages(any<ProjectConfig>(), any(), any(), any(), any(), any(), any())
        } answers {
            if (arg<String?>(2) == null) {
                // 304 is accepted only for ETag that was stored with cached messages
                arg<((String?) -> Unit)>(4).invoke(etag)
                arg<(Result<ArrayList<InAppMessage>>) -> Unit>(5).invoke(Result(true, arrayListOf()))
            } else {
                arg<() -> Unit>(3).invoke()
            }
        }

        manager.reload()
        idleThreads()
        verify(exactly = 0) { messagesCache.set(listOf(valid)) }

        manager.reload()
        idleThreads()

        verify(exactly = 1) { messagesCache.set(listOf(valid)) }
    }

    @Test
    fun `should send stored etag and use cached messages for 304 response`() {
        val etag = "\"in-app-etag\""
        val messages = arrayListOf(InAppMessageTest.buildInAppMessageWithRichstyle())
        var requestCount = 0
        every { messagesCache.get() } returns messages
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            val currentRequest = requestCount++
            if (currentRequest == 0) {
                assertNull(arg<String?>(2))
                arg<((String?) -> Unit)>(4).invoke(etag)
                arg<(Result<ArrayList<InAppMessage>>) -> Unit>(5).invoke(Result(true, messages))
            } else {
                assertEquals(etag, arg<String?>(2))
                arg<() -> Unit>(3).invoke()
            }
        }

        waitForIt { done ->
            manager.reload { firstResult ->
                assertTrue(firstResult.isSuccess)
                manager.reload { secondResult ->
                    assertTrue(secondResult.isSuccess)
                    done()
                }
            }
        }

        assertEquals(2, requestCount)
        verify(exactly = 2) { messagesCache.set(messages) }
    }

    /**
     * Fetch manager answers as server with ETag support (same order of callbacks as FetchManagerImpl),
     * messages cache keeps what was set and customer is identified by `registered` ID.
     */
    private inner class EtagServerScenario {
        val serverEtags = hashMapOf<String, String?>("A" to "\"etag-A\"", "B" to "\"etag-B\"")
        var sendEtagHeaderWithNotModified = true
        /** ETag that server sends with next 304 response for customer instead of validated one */
        val renewedEtags = hashMapOf<String, String>()
        /** Count of next requests that are answered with ETag header and failure */
        var failingResponses = 0
        var currentCustomer = "A"
        var cachedMessages: List<InAppMessage>? = null
        /** Customer and ETag of every request */
        val requests = mutableListOf<Pair<String, String?>>()
        /** Runs when request is received, before server answers it */
        var onRequest: ((customer: String, sentEtag: String?) -> Unit)? = null

        init {
            every { messagesCache.set(any()) } answers { cachedMessages = firstArg() }
            every { messagesCache.get() } answers { cachedMessages ?: emptyList() }
            every { messagesCache.getTimestamp() } answers { if (cachedMessages == null) 0L else 1L }
            every { customerIdsRepository.get() } answers {
                CustomerIds(cookie = "mock-cookie").withId("registered", currentCustomer)
            }
            every {
                fetchManager.fetchInAppMessages(any<ProjectConfig>(), any(), any(), any(), any(), any(), any())
            } answers {
                val customer = arg<CustomerIds>(1).toHashMap()["registered"]!!
                val sentEtag = arg<String?>(2)
                requests.add(customer to sentEtag)
                onRequest?.invoke(customer, sentEtag)
                val serverEtag = serverEtags[customer]
                if (failingResponses > 0) {
                    failingResponses--
                    arg<((String?) -> Unit)>(4).invoke(serverEtag)
                    arg<(Result<FetchError>) -> Unit>(6).invoke(Result(false, FetchError(null, "error")))
                } else if (sentEtag != null && sentEtag == serverEtag) {
                    val renewedEtag = renewedEtags.remove(customer)?.also { serverEtags[customer] = it }
                    if (sendEtagHeaderWithNotModified) {
                        arg<((String?) -> Unit)>(4).invoke(renewedEtag ?: serverEtag)
                    }
                    arg<() -> Unit>(3).invoke()
                } else {
                    arg<((String?) -> Unit)>(4).invoke(serverEtag)
                    val message = InAppMessageTest.buildInAppMessageWithRichstyle(id = "message-$customer")
                    arg<(Result<ArrayList<InAppMessage>>) -> Unit>(5).invoke(Result(true, arrayListOf(message)))
                }
            }
        }

        fun reloadAs(customer: String): kotlin.Result<Unit>? {
            currentCustomer = customer
            var result: kotlin.Result<Unit>? = null
            manager.reload { result = it }
            return result
        }

        fun cachedMessageIds() = cachedMessages?.map { it.id }
    }

    @Test
    fun `should not use cached messages of another customer for 304 response`() {
        val scenario = EtagServerScenario()
        assertThat(scenario.reloadAs("A")?.isSuccess, equalTo(true))
        assertThat(scenario.reloadAs("B")?.isSuccess, equalTo(true))
        assertThat(scenario.cachedMessageIds(), equalTo(listOf("message-B")))

        assertThat(scenario.reloadAs("A")?.isSuccess, equalTo(true))

        assertThat(scenario.requests, equalTo(listOf<Pair<String, String?>>("A" to null, "B" to null, "A" to null)))
        assertThat(scenario.cachedMessageIds(), equalTo(listOf("message-A")))
    }

    @Test
    fun `should not keep etag of response ignored for changed customer`() {
        val scenario = EtagServerScenario()
        assertThat(scenario.reloadAs("B")?.isSuccess, equalTo(true))
        // customer is changed while fetch for A is running
        scenario.onRequest = { _, _ -> scenario.currentCustomer = "B" }
        assertThat(scenario.reloadAs("A")?.isFailure, equalTo(true))
        scenario.onRequest = null
        assertThat(scenario.cachedMessageIds(), equalTo(listOf("message-B")))

        assertThat(scenario.reloadAs("A")?.isSuccess, equalTo(true))

        assertThat(scenario.requests, equalTo(listOf<Pair<String, String?>>("B" to null, "A" to null, "A" to null)))
        assertThat(scenario.cachedMessageIds(), equalTo(listOf("message-A")))
    }

    @Test
    fun `should not use 304 response if cache was written for another customer meanwhile`() {
        val scenario = EtagServerScenario()
        assertThat(scenario.reloadAs("A")?.isSuccess, equalTo(true))
        // customer B is identified and loaded while revalidation for A is running, then customer is A again
        scenario.onRequest = { _, _ ->
            scenario.onRequest = null
            assertThat(scenario.reloadAs("B")?.isSuccess, equalTo(true))
            scenario.currentCustomer = "A"
        }

        assertThat(scenario.reloadAs("A")?.isSuccess, equalTo(true))

        assertThat(
            scenario.requests,
            equalTo(listOf<Pair<String, String?>>("A" to null, "A" to "\"etag-A\"", "B" to null, "A" to null))
        )
        assertThat(scenario.cachedMessageIds(), equalTo(listOf("message-A")))
    }

    @Test
    fun `should keep stored etag for 304 response without etag header`() {
        val scenario = EtagServerScenario()
        scenario.sendEtagHeaderWithNotModified = false

        repeat(3) { assertThat(scenario.reloadAs("A")?.isSuccess, equalTo(true)) }

        assertThat(
            scenario.requests,
            equalTo(listOf<Pair<String, String?>>("A" to null, "A" to "\"etag-A\"", "A" to "\"etag-A\""))
        )
        assertThat(scenario.cachedMessageIds(), equalTo(listOf("message-A")))
    }

    @Test
    fun `should remove stored etag for response without etag header`() {
        val scenario = EtagServerScenario()
        assertThat(scenario.reloadAs("A")?.isSuccess, equalTo(true))
        scenario.serverEtags["A"] = null

        repeat(2) { assertThat(scenario.reloadAs("A")?.isSuccess, equalTo(true)) }

        assertThat(
            scenario.requests,
            equalTo(listOf<Pair<String, String?>>("A" to null, "A" to "\"etag-A\"", "A" to null))
        )
    }

    @Test
    fun `should store changed etag of 304 response`() {
        val scenario = EtagServerScenario()
        assertThat(scenario.reloadAs("A")?.isSuccess, equalTo(true))
        scenario.renewedEtags["A"] = "\"etag-A2\""

        repeat(2) { assertThat(scenario.reloadAs("A")?.isSuccess, equalTo(true)) }

        assertThat(
            scenario.requests,
            equalTo(listOf<Pair<String, String?>>("A" to null, "A" to "\"etag-A\"", "A" to "\"etag-A2\""))
        )
        assertThat(scenario.cachedMessageIds(), equalTo(listOf("message-A")))
    }

    @Test
    fun `should not store etag of failed response`() {
        val scenario = EtagServerScenario()
        scenario.failingResponses = 1

        // first reload succeeds by retry of failed request
        repeat(2) { assertThat(scenario.reloadAs("A")?.isSuccess, equalTo(true)) }

        assertThat(
            scenario.requests,
            equalTo(listOf<Pair<String, String?>>("A" to null, "A" to null, "A" to "\"etag-A\""))
        )
        assertThat(scenario.cachedMessageIds(), equalTo(listOf("message-A")))
    }

    @Test
    fun `should not preload messages if SDK is stopped`() {
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            arg<(Result<List<InAppMessage>>) -> Unit>(5).invoke(
                Result(true, arrayListOf(InAppMessageTest.buildInAppMessageWithRichstyle()))
            )
        }
        every { drawableCache.preload(any(), any()) } answers {
            secondArg<((Boolean) -> Unit)?>()?.invoke(true)
        }
        waitForIt {
            Exponea.isStopped = true
            manager.reload { result ->
                it.assertFalse(result.isSuccess)
                verify(exactly = 0) {
                    messagesCache.set(arrayListOf(InAppMessageTest.buildInAppMessageWithRichstyle()))
                }
                it()
            }
        }
    }

    @Test
    fun `should ignore preloaded messages if SDK is stopped`() {
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            Exponea.isStopped = true
            arg<(Result<List<InAppMessage>>) -> Unit>(5).invoke(
                Result(true, arrayListOf(InAppMessageTest.buildInAppMessageWithRichstyle()))
            )
        }
        every { drawableCache.preload(any(), any()) } answers {
            secondArg<((Boolean) -> Unit)?>()?.invoke(true)
        }
        waitForIt {
            manager.reload { result ->
                it.assertFalse(result.isSuccess)
                verify(exactly = 0) {
                    messagesCache.set(arrayListOf(InAppMessageTest.buildInAppMessageWithRichstyle()))
                }
                it()
            }
        }
    }

    @Test
    fun `should always preload messages on first event`() {
        val eventManager = getEventManager()
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            arg<(Result<List<InAppMessage>>) -> Unit>(5).invoke(Result(true, arrayListOf()))
        }
        messagesCache.set(arrayListOf())

        eventManager.track("test-event", Date().time.toDouble(), hashMapOf("prop" to "value"), EventType.TRACK_EVENT)
        verify(exactly = 1) {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        }
    }

    @Test
    fun `should not preload messages on first event while in background`() {
        ExponeaContextProvider.applicationIsForeground = false
        val eventManager = getEventManager()
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            arg<(Result<List<InAppMessage>>) -> Unit>(5).invoke(Result(true, arrayListOf()))
        }
        messagesCache.set(arrayListOf())

        eventManager.track("test-event", Date().time.toDouble(), hashMapOf("prop" to "value"), EventType.TRACK_EVENT)
        verify(exactly = 0) {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        }
    }

    @Test
    fun `should not preload messages for identifyCustomer while in background`() {
        ExponeaContextProvider.applicationIsForeground = false
        val eventManager = getEventManager()
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            arg<(Result<List<InAppMessage>>) -> Unit>(5).invoke(Result(true, arrayListOf()))
        }
        messagesCache.set(arrayListOf())

        eventManager.track(
            type = EventType.TRACK_CUSTOMER
        )
        verify(exactly = 0) {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        }
    }

    @Test
    fun `should not preload messages on push events and session-end`() {
        val eventManager = getEventManager()
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            arg<(Result<List<InAppMessage>>) -> Unit>(5).invoke(Result(true, arrayListOf()))
        }
        messagesCache.set(arrayListOf())

        eventManager.track("delivered", currentTimeSeconds(), hashMapOf("prop" to "value"), EventType.PUSH_DELIVERED)
        eventManager.track("click", currentTimeSeconds(), hashMapOf("prop" to "value"), EventType.PUSH_OPENED)
        eventManager.track("sessionEnd", currentTimeSeconds(), hashMapOf("prop" to "value"), EventType.SESSION_END)
        verify(exactly = 0) {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        }
    }

    private fun getEventManager(): EventManager {
        every { customerIdsRepository.get() } returns CustomerIds(cookie = "mock-cookie")
        val eventRepo = mockk<EventRepository>()
        every { eventRepo.add(any()) } just Runs
        val flushManager = mockk<FlushManager>()
        every { flushManager.flushData(any()) } just Runs
        val eventManager = EventManagerImpl(
            ExponeaConfiguration(integrationConfig = ProjectConfig(projectToken = "mock-token")),
            eventRepo,
            customerIdsRepository,
            flushManager,
            projectFactory,
            onEventCreated = { event, type ->
                manager.onEventCreated(event, type)
            },
            deviceIdProvider = { DeviceIdManager.getDeviceId(context = ApplicationProvider.getApplicationContext()) }
        )
        return eventManager
    }

    @Test
    fun `should preload only once when tracking from more threads`() {
        val eventManager = getEventManager()
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            arg<(Result<List<InAppMessage>>) -> Unit>(5).invoke(Result(true, arrayListOf()))
        }

        val numberOfThreads = 5
        val latch = CountDownLatch(numberOfThreads)

        for (i in 0 until numberOfThreads) {
            runOnBackgroundThread {
                eventManager.track(
                    "test-event",
                    currentTimeSeconds(),
                    hashMapOf("prop" to "value"),
                    EventType.TRACK_EVENT
                )
                latch.countDown()
            }
        }
        latch.await(20, TimeUnit.SECONDS)
        verify(exactly = 1) {
            fetchManager.fetchInAppMessages(any<ProjectConfig>(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `should always track trigger events regardless on in app message preload state`() {
        Exponea.flushMode = FlushMode.MANUAL
        val customerIdsRepo = mockk<CustomerIdsRepository>()
        every { customerIdsRepo.get() } returns CustomerIds(cookie = "mock-cookie")
        val eventRepo = mockk<EventRepository>()
        val flushManager = mockk<FlushManager>()
        every { flushManager.flushData(any()) } just Runs
        val eventManager = EventManagerImpl(
            ExponeaConfiguration(integrationConfig = ProjectConfig(projectToken = "mock-token")),
            eventRepo,
            customerIdsRepo,
            flushManager,
            projectFactory,
            onEventCreated = { event, type ->
                manager.onEventCreated(event, type)
            },
            deviceIdProvider = { DeviceIdManager.getDeviceId(context = ApplicationProvider.getApplicationContext()) }
        )
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            arg<(Result<List<InAppMessage>>) -> Unit>(5).invoke(Result(true, arrayListOf()))
        }

        val addedEvents: java.util.ArrayList<ExportedEvent> = arrayListOf()
        every { eventRepo.add(capture(addedEvents)) } just Runs

        val numberOfThreads = 5
        val latch = CountDownLatch(numberOfThreads)

        for (i in 0 until numberOfThreads) {
            runOnBackgroundThread {
                eventManager.track("test-event-$i", 123.0, hashMapOf("prop" to "value"), EventType.TRACK_EVENT)
                latch.countDown()
            }
        }
        latch.await(20, TimeUnit.SECONDS)
        assertEquals(
            numberOfThreads,
            addedEvents.size
        )
    }

    @Test
    fun `should preload messages only once`() = runInSingleThread { idleThreads ->
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            arg<(Result<List<InAppMessage>>) -> Unit>(5).invoke(Result(true, arrayListOf()))
        }
        manager.inAppShowingTriggered(
            EventType.SESSION_START,
            "session_start",
            hashMapOf(),
            currentTimeSeconds(),
            customerIdsRepository.get().toHashMap()
        )
        idleThreads()
        verify(exactly = 1) {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        }
        manager.inAppShowingTriggered(
            EventType.SESSION_START,
            "session_start",
            hashMapOf(),
            currentTimeSeconds(),
            customerIdsRepository.get().toHashMap()
        )
        idleThreads()
        verify(exactly = 1) {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        }
        manager.inAppShowingTriggered(
            EventType.SESSION_START,
            "session_start",
            hashMapOf(),
            currentTimeSeconds(),
            customerIdsRepository.get().toHashMap()
        )
        idleThreads()
        verify(exactly = 1) {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        }
    }

    @Test
    fun `should refresh messages only after expiration`() = runInSingleThread { idleThreads ->
        val eventManager = getEventManager()
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            arg<(Result<List<InAppMessage>>) -> Unit>(5).invoke(Result(true, arrayListOf()))
        }
        every { messagesCache.get() } returns arrayListOf()

        eventManager.track("test-event", currentTimeSeconds(), hashMapOf("prop" to "value"), EventType.SESSION_START)
        idleThreads()
        verify(exactly = 1) {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        }
        eventManager.track("test-event", currentTimeSeconds(), hashMapOf("prop" to "value"), EventType.SESSION_START)
        idleThreads()
        verify(exactly = 1) {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        }
        val expiredTimestamp = currentTimeSeconds() + InAppMessageManagerImpl.REFRESH_CACHE_AFTER / 1000.0 * 2
        eventManager.track("test-event", expiredTimestamp, hashMapOf("prop" to "value"), EventType.SESSION_START)
        idleThreads()
        verify(exactly = 2) {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        }
    }

    @Test
    fun `should get null if no messages available`() {
        every { messagesCache.get() } returns arrayListOf()
        assertNull(manager.findMessagesByFilter("testEvent", hashMapOf(), null).firstOrNull())
    }

    @Test
    fun `should get message if both message and bitmap available`() {
        every { messagesCache.get() } returns arrayListOf(
            InAppMessageTest.buildInAppMessageWithRichstyle(),
            InAppMessageTest.buildInAppMessageWithRichstyle()
        )
        every { drawableCache.has(any()) } returns true
        assertEquals(
            InAppMessageTest.buildInAppMessageWithRichstyle(),
            manager.findMessagesByFilter("session_start", hashMapOf(), null).firstOrNull()
        )
    }

    @Test
    fun `should get message if bitmap is blank`() {
        every { messagesCache.get() } returns arrayListOf(
            InAppMessageTest.buildInAppMessageWithRichstyle(imageUrl = "")
        )
        assertEquals(
            InAppMessageTest.buildInAppMessageWithRichstyle(imageUrl = ""),
            manager.findMessagesByFilter("session_start", hashMapOf(), null).firstOrNull()
        )
    }

    @Test
    fun `should get message if fonts are blank`() {
        every { messagesCache.get() } returns arrayListOf(
            InAppMessageTest.buildInAppMessageWithRichstyle(
                titleFontUrl = "",
                bodyFontUrl = "",
                buttonFontUrl = ""
            )
        )
        assertEquals(
            InAppMessageTest.buildInAppMessageWithRichstyle(
                titleFontUrl = "",
                bodyFontUrl = "",
                buttonFontUrl = ""
            ),
            manager.findMessagesByFilter("session_start", hashMapOf(), null).firstOrNull()
        )
    }

    @Test
    fun `should apply date filter`() {
        every { drawableCache.has(any()) } returns true
        val setupStoredEvent = { dateFilter: DateFilter ->
            every {
                messagesCache.get()
            } returns arrayListOf(InAppMessageTest.buildInAppMessageWithRichstyle(dateFilter = dateFilter))
        }

        val currentTime = (System.currentTimeMillis() / 1000).toInt()

        setupStoredEvent(DateFilter(true, null, null))
        assertNotNull(manager.findMessagesByFilter("session_start", hashMapOf(), null).firstOrNull())

        setupStoredEvent(DateFilter(true, null, currentTime - 100))
        assertNull(manager.findMessagesByFilter("session_start", hashMapOf(), null).firstOrNull())

        setupStoredEvent(DateFilter(true, null, currentTime + 100))
        assertNotNull(manager.findMessagesByFilter("session_start", hashMapOf(), null).firstOrNull())

        setupStoredEvent(DateFilter(true, currentTime + 100, null))
        assertNull(manager.findMessagesByFilter("session_start", hashMapOf(), null).firstOrNull())

        setupStoredEvent(DateFilter(true, currentTime - 100, null))
        assertNotNull(manager.findMessagesByFilter("session_start", hashMapOf(), null).firstOrNull())

        setupStoredEvent(DateFilter(true, currentTime - 100, currentTime + 100))
        assertNotNull(manager.findMessagesByFilter("session_start", hashMapOf(), null).firstOrNull())

        setupStoredEvent(DateFilter(true, currentTime + 100, currentTime + 100))
        assertNull(manager.findMessagesByFilter("session_start", hashMapOf(), null).firstOrNull())

        setupStoredEvent(DateFilter(false, currentTime + 100, currentTime + 100))
        assertNotNull(manager.findMessagesByFilter("session_start", hashMapOf(), null).firstOrNull())
    }

    @Test
    fun `should apply event filter`() {
        every { drawableCache.has(any()) } returns true
        val setupStoredEvent = { trigger: EventFilter ->
            every { messagesCache.get() } returns arrayListOf(
                InAppMessageTest.buildInAppMessageWithRichstyle(trigger = trigger)
            )
        }

        setupStoredEvent(EventFilter(eventType = "", filter = arrayListOf()))
        assertNull(manager.findMessagesByFilter("session_start", hashMapOf(), null).firstOrNull())

        setupStoredEvent(EventFilter(eventType = "session_start", filter = arrayListOf()))
        assertNotNull(manager.findMessagesByFilter("session_start", hashMapOf(), null).firstOrNull())

        setupStoredEvent(EventFilter(eventType = "payment", filter = arrayListOf()))
        assertNull(manager.findMessagesByFilter("session_start", hashMapOf(), null).firstOrNull())

        setupStoredEvent(
            EventFilter(
                eventType = "payment",
                filter = arrayListOf(
                    EventPropertyFilter.property("property", StringConstraint.startsWith("val"))
                )
            )
        )
        assertNull(manager.findMessagesByFilter("payment", hashMapOf(), null).firstOrNull())
        assertNull(manager.findMessagesByFilter("payment", hashMapOf("property" to "something"), null).firstOrNull())
        assertNotNull(manager.findMessagesByFilter("payment", hashMapOf("property" to "value"), null).firstOrNull())
    }

    @Test
    fun `should filter by priority`() {
        every { drawableCache.has(any()) } returns true
        every { messagesCache.get() } returns arrayListOf(
            InAppMessageTest.buildInAppMessageWithRichstyle(id = "1"),
            InAppMessageTest.buildInAppMessageWithRichstyle(id = "2"),
            InAppMessageTest.buildInAppMessageWithRichstyle(id = "3")
        )
        assertEquals(
            manager.findMessagesByFilter("session_start", hashMapOf(), null),
            arrayListOf(
                InAppMessageTest.buildInAppMessageWithRichstyle(id = "1"),
                InAppMessageTest.buildInAppMessageWithRichstyle(id = "2"),
                InAppMessageTest.buildInAppMessageWithRichstyle(id = "3")
            )
        )
        every { messagesCache.get() } returns arrayListOf(
            InAppMessageTest.buildInAppMessageWithRichstyle(id = "1", priority = 0),
            InAppMessageTest.buildInAppMessageWithRichstyle(id = "2"),
            InAppMessageTest.buildInAppMessageWithRichstyle(id = "3", priority = -1)
        )
        assertEquals(
            arrayListOf(
                InAppMessageTest.buildInAppMessageWithRichstyle(id = "1", priority = 0),
                InAppMessageTest.buildInAppMessageWithRichstyle(id = "2")
            ),
            manager.findMessagesByFilter("session_start", hashMapOf(), null)
        )
        every { messagesCache.get() } returns arrayListOf(
            InAppMessageTest.buildInAppMessageWithRichstyle(id = "1", priority = 2),
            InAppMessageTest.buildInAppMessageWithRichstyle(id = "2", priority = 2),
            InAppMessageTest.buildInAppMessageWithRichstyle(id = "3", priority = 1)
        )
        assertEquals(
            manager.findMessagesByFilter("session_start", hashMapOf(), null),
            arrayListOf(
                InAppMessageTest.buildInAppMessageWithRichstyle(id = "1", priority = 2),
                InAppMessageTest.buildInAppMessageWithRichstyle(id = "2", priority = 2)
            )
        )
    }

    @Test
    fun `should apply 'always' frequency filter`() {
        every { messagesCache.get() } returns arrayListOf(
            InAppMessageTest.buildInAppMessageWithRichstyle(frequency = InAppMessageFrequency.ALWAYS.value)
        )
        every { drawableCache.has(any()) } returns true

        assertNotNull(manager.findMessagesByFilter("session_start", hashMapOf(), null).firstOrNull())
        assertNotNull(manager.findMessagesByFilter("session_start", hashMapOf(), null).firstOrNull())
    }

    @Test
    fun `should apply 'only_once' frequency filter`() {
        every { messagesCache.get() } returns arrayListOf(
            InAppMessageTest.buildInAppMessageWithRichstyle(frequency = InAppMessageFrequency.ONLY_ONCE.value)
        )
        every { drawableCache.has(any()) } returns true
        assertNotNull(manager.findMessagesByFilter("session_start", hashMapOf(), null).firstOrNull())
        every { inAppMessageDisplayStateRepository.get(any()) } returns InAppMessageDisplayState(Date(1000), null)
        assertNull(manager.findMessagesByFilter("session_start", hashMapOf(), null).firstOrNull())
    }

    @Test
    fun `should apply 'until_visitor_interacts' frequency filter`() {
        every { messagesCache.get() } returns arrayListOf(
            InAppMessageTest.buildInAppMessageWithRichstyle(
                frequency = InAppMessageFrequency.UNTIL_VISITOR_INTERACTS.value
            )
        )
        every { drawableCache.has(any()) } returns true
        assertNotNull(manager.findMessagesByFilter("session_start", hashMapOf(), null).firstOrNull())
        every { inAppMessageDisplayStateRepository.get(any()) } returns InAppMessageDisplayState(Date(1000), null)
        assertNotNull(manager.findMessagesByFilter("session_start", hashMapOf(), null).firstOrNull())
        every { inAppMessageDisplayStateRepository.get(any()) } returns InAppMessageDisplayState(Date(1000), Date(1000))
        assertNull(manager.findMessagesByFilter("session_start", hashMapOf(), null).firstOrNull())
    }

    @Test
    fun `should apply 'once_per_visit' frequency filter`() {
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            arg<(Result<List<InAppMessage>>) -> Unit>(5).invoke(Result(true, arrayListOf()))
        }
        every { messagesCache.get() } returns arrayListOf(
            InAppMessageTest.buildInAppMessageWithRichstyle(frequency = InAppMessageFrequency.ONCE_PER_VISIT.value)
        )
        every { drawableCache.has(any()) } returns true
        manager.sessionStarted(Date(1000))
        every { inAppMessageDisplayStateRepository.get(any()) } returns InAppMessageDisplayState(Date(1500), null)
        assertNull(manager.findMessagesByFilter("session_start", hashMapOf(), null).firstOrNull())
        manager.sessionStarted(Date(2000))
        assertNotNull(manager.findMessagesByFilter("session_start", hashMapOf(), null).firstOrNull())
    }

    @Test
    fun `should set message displayed and interacted`() = runInSingleThread { idleThreads ->
        val customerIds = customerIdsRepository.get().toHashMap()
        every { messagesCache.get() } returns arrayListOf(InAppMessageTest.buildInAppMessageWithRichstyle())
        every { drawableCache.has(any()) } returns true
        every { drawableCache.getFile(any()) } returns MockFile()
        every { drawableCache.getDrawable(any<String>()) } returns AppCompatDrawableManager.get().getDrawable(
            ApplicationProvider.getApplicationContext(),
            R.drawable.in_app_message_close_button
        )
        every { drawableCache.getDrawable(any<Int>()) } returns AppCompatDrawableManager.get().getDrawable(
            ApplicationProvider.getApplicationContext(),
            R.drawable.in_app_message_close_button
        )
        every { fontCache.has(any()) } returns true
        every { fontCache.getFontFile(any()) } returns MockFile()
        every { fontCache.getTypeface(any()) } returns null
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            arg<(Result<ArrayList<InAppMessage>>) -> Unit>(5).invoke(Result(true, arrayListOf()))
        }
        val actionCallbackSlot = slot<(Activity, InAppMessagePayloadButton) -> Unit>()
        val dismissedCallbackSlot = slot<(Activity, Boolean, InAppMessagePayloadButton?) -> Unit>()
        val errorCallbackSlot = slot<(String) -> Unit>()
        every {
            presenter.show(
                any(), any(), any(), any(), any(),
                capture(actionCallbackSlot), capture(dismissedCallbackSlot),
                capture(errorCallbackSlot)
            )
        } returns mockk()

        waitForIt { manager.reload { it() } }
        runBlocking {
            manager.inAppShowingTriggered(
                EventType.SESSION_START,
                "session_start",
                hashMapOf(),
                currentTimeSeconds(),
                customerIds
            )
        }
        Robolectric.flushForegroundThreadScheduler()

        verify(exactly = 1) { inAppMessageDisplayStateRepository.setDisplayed(any(), any()) }
        actionCallbackSlot.captured.invoke(
            mockActivity,
            InAppMessageTest.buildInAppMessageWithRichstyle().payload!!.buttons!![0]
        )
        verify(exactly = 1) { inAppMessageDisplayStateRepository.setInteracted(any(), any()) }
    }

    @Test
    fun `should track dialog lifecycle`() {
        val inAppMessage = InAppMessageTest.buildInAppMessageWithRichstyle()
        every { messagesCache.get() } returns arrayListOf(inAppMessage)
        every { drawableCache.has(any()) } returns true
        every { drawableCache.getFile(any()) } returns MockFile()
        every { drawableCache.getDrawable(any<String>()) } returns AppCompatDrawableManager.get().getDrawable(
            ApplicationProvider.getApplicationContext(),
            R.drawable.in_app_message_close_button
        )
        every { drawableCache.getDrawable(any<Int>()) } returns AppCompatDrawableManager.get().getDrawable(
            ApplicationProvider.getApplicationContext(),
            R.drawable.in_app_message_close_button
        )
        every { fontCache.has(any()) } returns true
        every { fontCache.getFontFile(any()) } returns MockFile()
        every { fontCache.getTypeface(any()) } returns null
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            arg<(Result<ArrayList<InAppMessage>>) -> Unit>(5)
                .invoke(Result(true, arrayListOf(inAppMessage)))
        }
        val showInvoked = CountDownLatch(1)
        val actionCallbackSlot = slot<(Activity, InAppMessagePayloadButton) -> Unit>()
        val dismissedCallbackSlot = slot<(Activity, Boolean, InAppMessagePayloadButton?) -> Unit>()
        val errorCallbackSlot = slot<(String) -> Unit>()
        val spykManager = spyk(manager)
        every {
            presenter.show(
                any(), any(), any(), any(), any(),
                capture(actionCallbackSlot), capture(dismissedCallbackSlot), capture(errorCallbackSlot)
            )
        } answers {
            showInvoked.countDown()
            mockk()
        }
        waitForIt { spykManager.reload { it() } }
        registerPendingRequest("session_start", spykManager)
        spykManager.pickAndShowMessage()
        assertTrue(showInvoked.await(2, TimeUnit.SECONDS))
        Robolectric.flushForegroundThreadScheduler()
        val button = inAppMessage.payload!!.buttons!![0]
        val cancelButton = inAppMessage.payload!!.buttons!![1]
        actionCallbackSlot.captured.invoke(mockActivity, button)
        verify(exactly = 1) {
            trackingConsentManager.trackInAppMessageClick(
                inAppMessage,
                "Action",
                "https://someaddress.com",
                CONSIDER_CONSENT
            )
        }
        verify(exactly = 1) {
            spykManager.processInAppMessageAction(mockActivity, button)
        }
        // dismiss by non-interaction (system)
        dismissedCallbackSlot.captured.invoke(mockActivity, false, null)
        verify(exactly = 1) {
            trackingConsentManager.trackInAppMessageClose(
                inAppMessage, null, false, CONSIDER_CONSENT
            )
        }
        // dismiss by interaction with default close button/gesture
        dismissedCallbackSlot.captured.invoke(mockActivity, true, null)
        verify(exactly = 1) {
            trackingConsentManager.trackInAppMessageClose(
                inAppMessage, null, true, CONSIDER_CONSENT
            )
        }
        // dismiss by interaction with cancel button
        dismissedCallbackSlot.captured.invoke(mockActivity, true, cancelButton)
        assertEquals("Cancel", cancelButton.text)
        verify(exactly = 1) {
            trackingConsentManager.trackInAppMessageClose(
                inAppMessage, "Cancel", true, CONSIDER_CONSENT
            )
        }
    }

    @Test
    fun `should open deeplink once button is clicked`() = runInSingleThread { idleThreads ->
        val customerIds = customerIdsRepository.get().toHashMap()
        every { messagesCache.get() } returns arrayListOf(InAppMessageTest.buildInAppMessageWithRichstyle())
        every { drawableCache.has(any()) } returns true
        every { drawableCache.getFile(any()) } returns MockFile()
        every { drawableCache.getDrawable(any<String>()) } returns AppCompatDrawableManager.get().getDrawable(
            ApplicationProvider.getApplicationContext(),
            R.drawable.in_app_message_close_button
        )
        every { drawableCache.getDrawable(any<Int>()) } returns AppCompatDrawableManager.get().getDrawable(
            ApplicationProvider.getApplicationContext(),
            R.drawable.in_app_message_close_button
        )
        every { fontCache.has(any()) } returns true
        every { fontCache.getFontFile(any()) } returns MockFile()
        every { fontCache.getTypeface(any()) } returns null
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            arg<(Result<ArrayList<InAppMessage>>) -> Unit>(5).invoke(Result(true, arrayListOf()))
        }
        val actionCallbackSlot = slot<(Activity, InAppMessagePayloadButton) -> Unit>()
        val errorCallbackSlot = slot<(String) -> Unit>()
        every {
            presenter.show(
                any(), any(), any(), any(), any(),
                capture(actionCallbackSlot), any(), capture(errorCallbackSlot)
            )
        } returns mockk()
        waitForIt { manager.reload { it() } }
        runBlocking {
            manager.inAppShowingTriggered(
                EventType.SESSION_START,
                "session_start",
                hashMapOf(),
                currentTimeSeconds(),
                customerIds
            )
        }
        Robolectric.flushForegroundThreadScheduler()

        val button = InAppMessageTest.buildInAppMessageWithRichstyle().payload!!.buttons!![0]
        assertNull(shadowOf(mockActivity).nextStartedActivityForResult)
        assertTrue(actionCallbackSlot.isCaptured)
        actionCallbackSlot.captured.invoke(mockActivity, button)
        assertEquals(
            button.link,
            shadowOf(mockActivity).nextStartedActivityForResult.intent.data?.toString()
        )
    }

    @Test
    fun `delegate should create event data`() {
        val eventManager = mockk<EventManager>()
        val eventTypeSlot = slot<String>()
        val propertiesSlot = slot<HashMap<String, Any>>()
        val typeSlot = slot<EventType>()
        every {
            eventManager.processTrack(capture(eventTypeSlot), any(), capture(propertiesSlot), capture(typeSlot), any())
        } just Runs

        val delegate = EventManagerInAppMessageTrackingDelegate(
            ApplicationProvider.getApplicationContext(),
            eventManager
        )
        delegate.track(InAppMessageTest.buildInAppMessageWithRichstyle(), "mock-action", false, true)
        assertEquals(Constants.EventTypes.banner, eventTypeSlot.captured)
        assertEquals(EventType.BANNER, typeSlot.captured)
        assertEquals("5dd86f44511946ea55132f29", propertiesSlot.captured["banner_id"])

        assertEquals("Test serving in-app message", propertiesSlot.captured["banner_name"])
        assertEquals("mock-action", propertiesSlot.captured["action"])
        assertEquals(false, propertiesSlot.captured["interaction"])
        assertEquals(0, propertiesSlot.captured["variant_id"])
        assertEquals("Variant A", propertiesSlot.captured["variant_name"])
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should preload pending message image first and show it`() = runInSingleThread { idleThreads ->
        val customerIds = customerIdsRepository.get().toHashMap()
        val activeEventType = Constants.EventTypes.sessionEnd
        val pendingMessage = InAppMessageTest.buildInAppMessageWithRichstyle(
            trigger = EventFilter(activeEventType, arrayListOf()),
            imageUrl = "pending_image_url"
        )
        val otherMessage1 = InAppMessageTest.buildInAppMessageWithRichstyle(
            trigger = EventFilter("other_event", arrayListOf()),
            imageUrl = "other_image_url_1"
        )
        val otherMessage2 = InAppMessageTest.buildInAppMessageWithRichstyle(
            trigger = EventFilter("other_event", arrayListOf()),
            imageUrl = "other_image_url_2"
        )
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            arg<(Result<List<InAppMessage>>) -> Unit>(5).invoke(
                Result(true, arrayListOf(pendingMessage, otherMessage1, otherMessage2))
            )
        }
        every { drawableCache.preload(any(), any()) } answers { secondArg<((Boolean) -> Unit)?>()?.invoke(true) }
        every { messagesCache.get() } returns arrayListOf(pendingMessage, otherMessage1, otherMessage2)
        every { drawableCache.getFile(any()) } returns MockFile()
        every { drawableCache.has(any()) } answers { firstArg<String>() == "pending_image_url" }
        every { drawableCache.getDrawable(any<String>()) } returns AppCompatDrawableManager.get().getDrawable(
            ApplicationProvider.getApplicationContext(),
            R.drawable.in_app_message_close_button
        )
        every { drawableCache.getDrawable(any<Int>()) } returns AppCompatDrawableManager.get().getDrawable(
            ApplicationProvider.getApplicationContext(),
            R.drawable.in_app_message_close_button
        )
        every { fontCache.has(any()) } returns true
        every { fontCache.getFontFile(any()) } returns MockFile()
        every { fontCache.getTypeface(any()) } returns null

        manager.inAppShowingTriggered(
            EventType.SESSION_END,
            activeEventType,
            hashMapOf(),
            currentTimeSeconds(),
            customerIds
        )

        waitForIt { manager.reload { _ -> it() } }

        verifySequence {
            presenter.isPresenting()
            messagesCache.get()
            messagesCache.get()
            drawableCache.preload(arrayListOf("pending_image_url"), any())
            drawableCache.preload(arrayListOf(), any())
            drawableCache.getDrawable(any<String>())
            drawableCache.getDrawable(any<String>())
            presenter.show(InAppMessageType.MODAL, pendingMessage.payload, any(), any(), any(), any(), any(), any())
            presenter.context
            messagesCache.set(arrayListOf(pendingMessage, otherMessage1, otherMessage2))
            drawableCache.preload(arrayListOf("pending_image_url", "other_image_url_1", "other_image_url_2"), any())
        }
        confirmVerified(messagesCache, drawableCache, presenter)
    }

    @Test
    fun `should not preload or show message for stale customer identity`() = runInSingleThread { idleThreads ->
        val message = InAppMessageTest.buildInAppMessageWithRichstyle(imageUrl = "image_url")
        val errorsReported = countingErrorCallback()

        manager.preloadAndShow(
            message,
            InAppMessageShowRequest("event", emptyMap(), 0.0, 0, hashMapOf("registered" to "customer"))
        )
        idleThreads()

        verify(exactly = 1) {
            trackingConsentManager.trackInAppMessageError(
                message,
                "Another customer login while resource load",
                CONSIDER_CONSENT
            )
        }
        verify(exactly = 0) { drawableCache.preload(any(), any()) }
        verify(exactly = 0) { fontCache.preload(any(), any()) }
        verify(exactly = 0) { presenter.show(any(), any(), any(), any(), any(), any(), any(), any()) }
        assertThat(errorsReported(), equalTo(1))
    }

    @Test
    fun `should not show message when customer identity changes during preload`() = runInSingleThread { idleThreads ->
        var currentCustomerIds = CustomerIds(cookie = "mock-cookie")
        every { customerIdsRepository.get() } answers { currentCustomerIds }
        val message = InAppMessageTest.buildInAppMessageWithRichstyle(imageUrl = "image_url")
        val imagePreloadCallback = slot<(Boolean) -> Unit>()
        val fontPreloadCallback = slot<(Boolean) -> Unit>()
        every { drawableCache.preload(any(), capture(imagePreloadCallback)) } just Runs
        every { fontCache.preload(any(), capture(fontPreloadCallback)) } just Runs
        val errorsReported = countingErrorCallback()

        manager.preloadAndShow(
            message,
            InAppMessageShowRequest("event", emptyMap(), 0.0, 0, currentCustomerIds.toHashMap())
        )
        idleThreads()
        currentCustomerIds = CustomerIds(cookie = "new-cookie")
        imagePreloadCallback.captured.invoke(true)
        fontPreloadCallback.captured.invoke(true)
        idleThreads()

        verify(exactly = 1) { drawableCache.preload(any(), any()) }
        verify(exactly = 1) { fontCache.preload(any(), any()) }
        verify(exactly = 1) {
            trackingConsentManager.trackInAppMessageError(
                message,
                "Another customer login while resource load",
                CONSIDER_CONSENT
            )
        }
        verify(exactly = 0) { presenter.show(any(), any(), any(), any(), any(), any(), any(), any()) }
        assertThat(errorsReported(), equalTo(1))
    }

    /** Installs an [InAppMessageCallback] counting reported errors, returns the counter. */
    private fun countingErrorCallback(): () -> Int {
        var errorsReported = 0
        Exponea.inAppMessageActionCallback = object : InAppMessageCallback {
            override var overrideDefaultBehavior = false
            override var trackActions = true
            override fun inAppMessageShown(message: InAppMessage, context: Context) {}
            override fun inAppMessageError(message: InAppMessage?, errorMessage: String, context: Context) {
                errorsReported++
            }
            override fun inAppMessageClickAction(message: InAppMessage, button: InAppMessageButton, context: Context) {}
            override fun inAppMessageCloseAction(
                message: InAppMessage,
                button: InAppMessageButton?,
                interaction: Boolean,
                context: Context
            ) {}
        }
        return { errorsReported }
    }

    /** Parses [message] as the bundle catalog delivers it, without content, variant and consent fields. */
    private fun catalogEntry(message: InAppMessage): InAppMessage {
        val json = ExponeaGson.instance.toJsonTree(message).asJsonObject
        listOf(
            "message_type", "payload", "payload_html", "is_html", "is_rich_text",
            "variant_id", "variant_name", "has_tracking_consent", "consent_category_tracking"
        ).forEach(json::remove)
        return ExponeaGson.instance.fromJson(json, InAppMessage::class.java)
    }

    private fun mockCachedResources() {
        every { drawableCache.has(any()) } returns true
        every { drawableCache.getFile(any()) } returns MockFile()
        every { drawableCache.getDrawable(any<String>()) } returns AppCompatDrawableManager.get().getDrawable(
            ApplicationProvider.getApplicationContext(),
            R.drawable.in_app_message_close_button
        )
        every { drawableCache.getDrawable(any<Int>()) } returns AppCompatDrawableManager.get().getDrawable(
            ApplicationProvider.getApplicationContext(),
            R.drawable.in_app_message_close_button
        )
        every { fontCache.has(any()) } returns true
        every { fontCache.getFontFile(any()) } returns MockFile()
        every { fontCache.getTypeface(any()) } returns null
    }

    private fun mockPayloadFetch(payloads: Map<String, InAppMessage?>) {
        mockCachedResources()
        every {
            fetchManager.fetchInAppMessagePayload(any<ProjectConfig>(), any(), any(), any(), any())
        } answers {
            arg<(Result<InAppMessage?>) -> Unit>(3).invoke(Result(true, payloads[thirdArg<String>()]))
        }
    }

    @Test
    fun `should fetch payload of selected catalog entry and show merged message`() = runInSingleThread { idleThreads ->
        val full = InAppMessageTest.buildInAppMessageWithRichstyle(frequency = InAppMessageFrequency.ALWAYS.value)
            .copy(
                variantId = 7,
                variantName = "Variant B",
                rawHasTrackingConsent = false,
                consentCategoryTracking = "payload-category"
            )
        val summary = catalogEntry(full)
        assertThat(summary.consentCategoryTracking, nullValue())
        assertThat(summary.rawHasTrackingConsent, nullValue())
        mockPayloadFetch(mapOf(full.id to full))
        val origin = InAppMessageShowRequest(
            "session_start", emptyMap(), 0.0, System.currentTimeMillis(), customerIdsRepository.get().toHashMap()
        )

        manager.preloadAndShow(summary, origin)
        idleThreads()
        // second show uses the cached payload
        manager.preloadAndShow(summary, origin)
        idleThreads()

        verify(exactly = 1) {
            fetchManager.fetchInAppMessagePayload(any<ProjectConfig>(), any(), full.id, any(), any())
        }
        verify(exactly = 2) {
            presenter.show(InAppMessageType.MODAL, full.payload, any(), null, any(), any(), any(), any())
        }
        verify(exactly = 2) {
            trackingConsentManager.trackInAppMessageShown(
                match {
                    it.variantId == 7 &&
                        it.variantName == "Variant B" &&
                        it.rawHasTrackingConsent == false &&
                        it.consentCategoryTracking == "payload-category" &&
                        it.payload == full.payload &&
                        it.rawMessageType == full.rawMessageType &&
                        it.isRichText == full.isRichText
                },
                CONSIDER_CONSENT
            )
        }
    }

    @Test
    fun `should merge html payload of catalog entry`() = runInSingleThread { idleThreads ->
        val full = InAppMessageTest.buildInAppMessageWithRichstyle(
            type = InAppMessageType.FREEFORM,
            frequency = InAppMessageFrequency.ALWAYS.value
        )
        mockPayloadFetch(mapOf(full.id to full))

        manager.preloadAndShow(catalogEntry(full), freshShowRequest())
        idleThreads()

        verify(exactly = 1) {
            trackingConsentManager.trackInAppMessageShown(
                match { it.isHtml == true && it.payloadHtml == full.payloadHtml },
                CONSIDER_CONSENT
            )
        }
    }

    @Test
    fun `should keep selection fields of catalog entry when merging payload`() = runInSingleThread { idleThreads ->
        // The entry was selected by its catalog fields (trigger, priority, timeout), so the shown message
        // keeps them; only render fields (type, payload, variant, consent) come from the payload
        val full = InAppMessageTest.buildInAppMessageWithRichstyle(
            frequency = InAppMessageFrequency.ALWAYS.value,
            priority = 1,
            timeout = 99
        )
        val summary = catalogEntry(full.copy(priority = 7, timeout = 11))
        mockPayloadFetch(mapOf(full.id to full))
        val shown = slot<InAppMessage>()
        every { trackingConsentManager.trackInAppMessageShown(capture(shown), any()) } just Runs
        manager.preloadAndShow(summary, freshShowRequest())
        idleThreads()
        verify(exactly = 1) {
            presenter.show(InAppMessageType.MODAL, full.payload, any(), null, 11L, any(), any(), any())
        }
        assertThat(shown.captured.priority, equalTo(7))
        assertThat(shown.captured.timeout, equalTo(11L))
        assertThat(shown.captured.trigger, equalTo(summary.trigger))
        assertThat(shown.captured.payload, equalTo(full.payload))
    }

    @Test
    fun `should not fetch payload for message that already carries content`() = runInSingleThread { idleThreads ->
        // Offline mode and the full-fetch fallback deliver messages with content, they are shown from the
        // cache without the payload endpoint; otherwise offline mode could never show anything
        val full = InAppMessageTest.buildInAppMessageWithRichstyle(frequency = InAppMessageFrequency.ALWAYS.value)
        mockPayloadFetch(mapOf(full.id to full))
        manager.preloadAndShow(full, freshShowRequest())
        idleThreads()
        verify(exactly = 0) { fetchManager.fetchInAppMessagePayload(any<ProjectConfig>(), any(), any(), any(), any()) }
        verify(exactly = 1) {
            presenter.show(InAppMessageType.MODAL, full.payload, any(), null, any(), any(), any(), any())
        }
    }

    private fun freshShowRequest() = InAppMessageShowRequest(
        "session_start", emptyMap(), 0.0, System.currentTimeMillis(), customerIdsRepository.get().toHashMap()
    )

    private fun holdPayloadFetches(): MutableList<(Result<InAppMessage?>) -> Unit> {
        mockCachedResources()
        val pending = mutableListOf<(Result<InAppMessage?>) -> Unit>()
        every {
            fetchManager.fetchInAppMessagePayload(any<ProjectConfig>(), any(), any(), any(), any())
        } answers {
            pending.add(arg(3))
        }
        return pending
    }

    @Test
    fun `should show nothing when payload fetch fails`() = runInSingleThread { idleThreads ->
        val full = InAppMessageTest.buildInAppMessageWithRichstyle(frequency = InAppMessageFrequency.ALWAYS.value)
        mockCachedResources()
        every {
            fetchManager.fetchInAppMessagePayload(any<ProjectConfig>(), any(), any(), any(), any())
        } answers {
            arg<(Result<FetchError>) -> Unit>(4).invoke(Result(false, FetchError(null, "Server error", 500)))
        }
        val errorsReported = countingErrorCallback()

        manager.preloadAndShow(catalogEntry(full), freshShowRequest())
        idleThreads()

        verify(exactly = 0) { presenter.show(any(), any(), any(), any(), any(), any(), any(), any()) }
        verify(exactly = 0) { trackingConsentManager.trackInAppMessageShown(any(), any()) }
        verify(exactly = 0) { trackingConsentManager.trackInAppMessageError(any(), any(), any()) }
        assertThat(errorsReported(), equalTo(0))
        // A failed load does not block the next one
        manager.preloadAndShow(catalogEntry(full), freshShowRequest())
        idleThreads()
        verify(exactly = 2) { fetchManager.fetchInAppMessagePayload(any<ProjectConfig>(), any(), any(), any(), any()) }
    }

    @Test
    fun `should drop payload loaded after customer changed`() = runInSingleThread { idleThreads ->
        var currentCustomerIds = CustomerIds(cookie = "mock-cookie")
        every { customerIdsRepository.get() } answers { currentCustomerIds }
        val full = InAppMessageTest.buildInAppMessageWithRichstyle(frequency = InAppMessageFrequency.ALWAYS.value)
        val pending = holdPayloadFetches()
        val errorsReported = countingErrorCallback()

        manager.preloadAndShow(catalogEntry(full), freshShowRequest())
        idleThreads()
        currentCustomerIds = CustomerIds(cookie = "new-cookie")
        pending.single().invoke(Result(true, full))
        idleThreads()

        verify(exactly = 0) { presenter.show(any(), any(), any(), any(), any(), any(), any(), any()) }
        verify(exactly = 0) { trackingConsentManager.trackInAppMessageError(any(), any(), any()) }
        assertThat(errorsReported(), equalTo(0))
    }

    @Test
    fun `should drop payload loaded after app went to background`() = runInSingleThread { idleThreads ->
        val full = InAppMessageTest.buildInAppMessageWithRichstyle(frequency = InAppMessageFrequency.ALWAYS.value)
        val pending = holdPayloadFetches()

        manager.preloadAndShow(catalogEntry(full), freshShowRequest())
        idleThreads()
        ExponeaContextProvider.applicationIsForeground = false
        pending.single().invoke(Result(true, full))
        idleThreads()

        verify(exactly = 0) { presenter.show(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `should not track or report unmerged catalog entry for stale customer`() = runInSingleThread { idleThreads ->
        val full = InAppMessageTest.buildInAppMessageWithRichstyle(frequency = InAppMessageFrequency.ALWAYS.value)
        mockPayloadFetch(mapOf(full.id to full))
        val errorsReported = countingErrorCallback()

        manager.preloadAndShow(
            catalogEntry(full),
            InAppMessageShowRequest(
                "event", emptyMap(), 0.0, System.currentTimeMillis(), hashMapOf("registered" to "x")
            )
        )
        idleThreads()

        verify(exactly = 0) { fetchManager.fetchInAppMessagePayload(any<ProjectConfig>(), any(), any(), any(), any()) }
        verify(exactly = 0) { trackingConsentManager.trackInAppMessageError(any(), any(), any()) }
        assertThat(errorsReported(), equalTo(0))
    }

    @Test
    fun `should track control group response without presenting`() = runInSingleThread { idleThreads ->
        val full = InAppMessageTest.buildInAppMessageWithRichstyle(frequency = InAppMessageFrequency.ALWAYS.value)
        val controlGroup = full.copy(payload = null, payloadHtml = null, variantId = -1, variantName = "Control group")
        mockPayloadFetch(mapOf(full.id to controlGroup))

        manager.preloadAndShow(catalogEntry(full), freshShowRequest())
        idleThreads()

        verify(exactly = 0) { presenter.show(any(), any(), any(), any(), any(), any(), any(), any()) }
        verify(exactly = 1) {
            trackingConsentManager.trackInAppMessageShown(
                match { it.variantId == -1 && it.variantName == "Control group" },
                CONSIDER_CONSENT
            )
        }
    }

    @Test
    fun `should not show message from payload cache when frequency forbids it`() = runInSingleThread { idleThreads ->
        val full = InAppMessageTest.buildInAppMessageWithRichstyle(frequency = InAppMessageFrequency.ONLY_ONCE.value)
        mockPayloadFetch(mapOf(full.id to full))

        manager.preloadAndShow(catalogEntry(full), freshShowRequest())
        idleThreads()
        every { inAppMessageDisplayStateRepository.get(any()) } returns InAppMessageDisplayState(Date(), null)
        manager.preloadAndShow(catalogEntry(full), freshShowRequest())
        idleThreads()

        verify(exactly = 1) { fetchManager.fetchInAppMessagePayload(any<ProjectConfig>(), any(), any(), any(), any()) }
        verify(exactly = 1) { presenter.show(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `should not show message whose payload loaded too late`() = runInSingleThread { idleThreads ->
        val full = InAppMessageTest.buildInAppMessageWithRichstyle(frequency = InAppMessageFrequency.ALWAYS.value)
        mockPayloadFetch(mapOf(full.id to full))
        val oldRequest = InAppMessageShowRequest(
            "session_start",
            emptyMap(),
            0.0,
            System.currentTimeMillis() - InAppMessageManagerImpl.MAX_PAYLOAD_SHOW_DELAY - 1,
            customerIdsRepository.get().toHashMap()
        )

        manager.preloadAndShow(catalogEntry(full), oldRequest)
        idleThreads()

        verify(exactly = 1) { fetchManager.fetchInAppMessagePayload(any<ProjectConfig>(), any(), any(), any(), any()) }
        verify(exactly = 0) { presenter.show(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `should skip another payload load while one is running`() = runInSingleThread { idleThreads ->
        val first = InAppMessageTest.buildInAppMessageWithRichstyle(id = "first")
        val second = InAppMessageTest.buildInAppMessageWithRichstyle(id = "second")
        val pending = holdPayloadFetches()

        manager.preloadAndShow(catalogEntry(first), freshShowRequest())
        manager.preloadAndShow(catalogEntry(second), freshShowRequest())
        idleThreads()

        assertThat(pending.size, equalTo(1))
        verifyPayloadFetchCount("second", 0)
        pending.single().invoke(Result(true, first))
        idleThreads()
        manager.preloadAndShow(catalogEntry(second), freshShowRequest())
        idleThreads()
        verifyPayloadFetchCount("second", 1)
    }

    @Test
    fun `should load payload again after clear while previous load was running`() = runInSingleThread { idleThreads ->
        val message = InAppMessageTest.buildInAppMessageWithRichstyle(id = "first")
        every { messagesCache.clear() } returns true
        every { inAppMessageDisplayStateRepository.clear() } just Runs
        // The first request never completes, as when reading its response fails
        val pending = holdPayloadFetches()

        manager.preloadAndShow(catalogEntry(message), freshShowRequest())
        idleThreads()
        manager.clear()
        manager.preloadAndShow(catalogEntry(message), freshShowRequest())
        idleThreads()

        assertThat(pending.size, equalTo(2))
        verifyPayloadFetchCount("first", 2)
    }

    @Test
    fun `should load payload again when payload request cannot be started`() = runInSingleThread { idleThreads ->
        val message = InAppMessageTest.buildInAppMessageWithRichstyle(id = "first")
        every {
            fetchManager.fetchInAppMessagePayload(any<ProjectConfig>(), any(), any(), any(), any())
        } throws IllegalStateException("no client")

        manager.preloadAndShow(catalogEntry(message), freshShowRequest())
        idleThreads()
        manager.preloadAndShow(catalogEntry(message), freshShowRequest())
        idleThreads()

        // The failed start does not leave the load running, the second show request tries again
        verifyPayloadFetchCount("first", 2)
    }

    @Test
    fun `should keep loading guard when load cleared earlier completes`() = runInSingleThread { idleThreads ->
        val first = InAppMessageTest.buildInAppMessageWithRichstyle(
            id = "first",
            frequency = InAppMessageFrequency.ALWAYS.value
        )
        val second = InAppMessageTest.buildInAppMessageWithRichstyle(id = "second")
        val third = InAppMessageTest.buildInAppMessageWithRichstyle(id = "third")
        every { messagesCache.clear() } returns true
        every { inAppMessageDisplayStateRepository.clear() } just Runs
        val pending = holdPayloadFetches()

        manager.preloadAndShow(catalogEntry(first), freshShowRequest())
        idleThreads()
        manager.clear()
        manager.preloadAndShow(catalogEntry(second), freshShowRequest())
        idleThreads()
        // The load dropped by clear completes while the load of "second" is still running
        pending[0].invoke(Result(true, first))
        idleThreads()
        manager.preloadAndShow(catalogEntry(third), freshShowRequest())
        idleThreads()

        // "third" waits for "second", the stale completion must not release its guard
        verifyPayloadFetchCount("third", 0)
        // The stale content is neither shown nor cached
        verify(exactly = 0) { presenter.show(any(), any(), any(), any(), any(), any(), any(), any()) }
        pending[1].invoke(Result(true, second))
        idleThreads()
        // Content of "first" was not cached from the stale load, it is requested again
        manager.preloadAndShow(catalogEntry(first), freshShowRequest())
        idleThreads()
        verifyPayloadFetchCount("first", 2)
    }

    private fun verifyPayloadFetchCount(messageId: String, count: Int) {
        verify(exactly = count) {
            fetchManager.fetchInAppMessagePayload(any<ProjectConfig>(), any(), messageId, any(), any())
        }
    }

    @Test
    fun `should forget ineligible messages and payloads after reload and clear`() = runInSingleThread { idleThreads ->
        val message = InAppMessageTest.buildInAppMessageWithRichstyle(frequency = InAppMessageFrequency.ALWAYS.value)
        val entry = catalogEntry(message)
        every { messagesCache.get() } returns listOf(entry)
        every { messagesCache.clear() } returns true
        every { inAppMessageDisplayStateRepository.clear() } just Runs
        every {
            fetchManager.fetchInAppMessages(any<ProjectConfig>(), any(), any(), any(), any(), any(), any())
        } answers {
            arg<(Result<ArrayList<InAppMessage>>) -> Unit>(5).invoke(Result(true, arrayListOf(entry)))
        }
        var payload: InAppMessage? = null
        mockCachedResources()
        every {
            fetchManager.fetchInAppMessagePayload(any<ProjectConfig>(), any(), any(), any(), any())
        } answers {
            arg<(Result<InAppMessage?>) -> Unit>(3).invoke(Result(true, payload))
        }

        manager.preloadAndShow(entry, freshShowRequest())
        idleThreads()
        assertThat(manager.findMessagesByFilter("session_start", emptyMap(), null).isEmpty(), equalTo(true))

        waitForIt { done -> manager.reload { done() } }
        idleThreads()
        assertThat(manager.findMessagesByFilter("session_start", emptyMap(), null), equalTo(listOf(entry)))
        payload = message
        manager.preloadAndShow(entry, freshShowRequest())
        idleThreads()
        manager.clear()
        manager.preloadAndShow(entry, freshShowRequest())
        idleThreads()

        // ineligible, after reload, after clear (payload cache dropped)
        verify(exactly = 3) { fetchManager.fetchInAppMessagePayload(any<ProjectConfig>(), any(), any(), any(), any()) }
    }

    @Test
    fun `should load messages with content when offline mode is enabled`() = runInSingleThread { idleThreads ->
        val offlineManager = InAppMessageManagerImpl(
            customerIdsRepository,
            messagesCache,
            fetchManager,
            inAppMessageDisplayStateRepository,
            drawableCache,
            fontCache,
            presenter,
            trackingConsentManager,
            projectFactory,
            VolatileInAppMessagesETagStore(),
            offlineEnabled = true
        )
        every {
            fetchManager.fetchInAppMessages(any<ProjectConfig>(), any(), any(), any(), any(), any(), any(), false)
        } answers {
            arg<(Result<ArrayList<InAppMessage>>) -> Unit>(5).invoke(Result(true, arrayListOf()))
        }

        waitForIt { done -> offlineManager.reload { done() } }
        idleThreads()

        verify(exactly = 1) {
            fetchManager.fetchInAppMessages(any<ProjectConfig>(), any(), any(), any(), any(), any(), any(), false)
        }
        verify(exactly = 0) {
            fetchManager.fetchInAppMessages(any<ProjectConfig>(), any(), any(), any(), any(), any(), any(), true)
        }
    }

    @Test
    fun `should show next candidate when customer is not eligible`() = runInSingleThread { idleThreads ->
        val high = InAppMessageTest.buildInAppMessageWithRichstyle(
            id = "high", priority = 2, frequency = InAppMessageFrequency.ALWAYS.value
        )
        val low = InAppMessageTest.buildInAppMessageWithRichstyle(
            id = "low", priority = 1, frequency = InAppMessageFrequency.ALWAYS.value
        )
        every { messagesCache.get() } returns listOf(catalogEntry(high), catalogEntry(low))
        mockPayloadFetch(mapOf("high" to null, "low" to low))
        val origin = InAppMessageShowRequest(
            "session_start", emptyMap(), 0.0, System.currentTimeMillis(), customerIdsRepository.get().toHashMap()
        )

        manager.preloadAndShow(catalogEntry(high), origin)
        idleThreads()

        verify(exactly = 1) { fetchManager.fetchInAppMessagePayload(any<ProjectConfig>(), any(), "high", any(), any()) }
        verify(exactly = 1) { fetchManager.fetchInAppMessagePayload(any<ProjectConfig>(), any(), "low", any(), any()) }
        verify(exactly = 1) { presenter.show(any(), low.payload, any(), any(), any(), any(), any(), any()) }
        verify(exactly = 0) { trackingConsentManager.trackInAppMessageError(any(), any(), any()) }
    }

    @Test
    fun `should delay in-app message presenting`() = runInSingleThread { idleThreads ->
        val customerIds = customerIdsRepository.get().toHashMap()
        val message = InAppMessageTest.buildInAppMessageWithRichstyle(delay = 1234)
        every { messagesCache.get() } returns arrayListOf(message)
        every { drawableCache.has(any()) } returns true
        every { drawableCache.getFile(any()) } returns MockFile()
        every { drawableCache.getDrawable(any<String>()) } returns AppCompatDrawableManager.get().getDrawable(
            ApplicationProvider.getApplicationContext(),
            R.drawable.in_app_message_close_button
        )
        every { drawableCache.getDrawable(any<Int>()) } returns AppCompatDrawableManager.get().getDrawable(
            ApplicationProvider.getApplicationContext(),
            R.drawable.in_app_message_close_button
        )
        every { fontCache.has(any()) } returns true
        every { fontCache.getFontFile(any()) } returns MockFile()
        every { fontCache.getTypeface(any()) } returns null
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            arg<(Result<ArrayList<InAppMessage>>) -> Unit>(5).invoke(Result(true, arrayListOf()))
        }
        every { presenter.show(any(), any(), any(), any(), any(), any(), any(), any()) } returns mockk()

        waitForIt { manager.reload { it() } }
        runBlocking {
            manager.inAppShowingTriggered(
                EventType.SESSION_START,
                "session_start",
                hashMapOf(),
                currentTimeSeconds(),
                customerIds
            )
        }
        Robolectric.getForegroundThreadScheduler().advanceBy(1233, TimeUnit.MILLISECONDS)
        verify(exactly = 0) {
            presenter.show(InAppMessageType.MODAL, message.payload, any(), any(), any(), any(), any(), any())
        }
        Robolectric.getForegroundThreadScheduler().advanceBy(1, TimeUnit.MILLISECONDS)
        verify(exactly = 1) {
            presenter.show(InAppMessageType.MODAL, message.payload, any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `should pass timeout to in-app message presenter`() {
        val customerIds = customerIdsRepository.get().toHashMap()
        val message = InAppMessageTest.buildInAppMessageWithRichstyle(timeout = 1234)
        every { messagesCache.get() } returns arrayListOf(message)
        every { drawableCache.has(any()) } returns true
        every { drawableCache.getFile(any()) } returns MockFile()
        every { drawableCache.getDrawable(any<String>()) } returns AppCompatDrawableManager.get().getDrawable(
            ApplicationProvider.getApplicationContext(),
            R.drawable.in_app_message_close_button
        )
        every { drawableCache.getDrawable(any<Int>()) } returns AppCompatDrawableManager.get().getDrawable(
            ApplicationProvider.getApplicationContext(),
            R.drawable.in_app_message_close_button
        )
        every { fontCache.has(any()) } returns true
        every { fontCache.getFontFile(any()) } returns MockFile()
        every { fontCache.getTypeface(any()) } returns null
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            arg<(Result<ArrayList<InAppMessage>>) -> Unit>(5).invoke(Result(true, arrayListOf()))
        }
        val showCalled = CountDownLatch(1)
        every {
            presenter.show(any(), any(), any(), any(), any(), any(), any(), any())
        } answers {
            showCalled.countDown()
            mockk()
        }

        waitForIt { manager.reload { it() } }
        manager.inAppShowingTriggered(
            EventType.SESSION_START,
            "session_start",
            hashMapOf(),
            currentTimeSeconds(),
            customerIds
        )
        assertTrue(showCalled.await(10, TimeUnit.SECONDS))
        verify {
            presenter.show(InAppMessageType.MODAL, message.payload, any(), any(), 1234, any(), any(), any())
        }
    }

    private fun registerPendingRequest(
        eventType: String,
        managerInstance: InAppMessageManagerImpl = manager,
        customerIds: HashMap<String, String?> = customerIdsRepository.get().toHashMap()
    ) {
        managerInstance.pendingShowRequests = arrayListOf(
            InAppMessageShowRequest(
                eventType,
                hashMapOf(),
                currentTimeSeconds(),
                System.currentTimeMillis(),
                customerIds
            )
        )
    }

    @Test
    fun `should track control group message without showing it`() = runInSingleThread { idleThreads ->
        val customerIds = customerIdsRepository.get().toHashMap()
        val message = InAppMessageTest.getInAppMessageForControlGroup(
            variantId = -1,
            variantName = "Control group",
            timeout = 1234
        )
        every { messagesCache.get() } returns arrayListOf(message)
        every { drawableCache.has(any()) } returns true
        every { drawableCache.getFile(any()) } returns MockFile()
        every { fontCache.has(any()) } returns true
        every { fontCache.getFontFile(any()) } returns MockFile()
        every { fontCache.getTypeface(any()) } returns null
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            arg<(Result<ArrayList<InAppMessage>>) -> Unit>(5).invoke(Result(true, arrayListOf()))
        }
        every { presenter.show(any(), any(), any(), any(), any(), any(), any(), any()) } returns mockk()
        waitForIt { manager.reload { it() } }
        runBlocking {
            manager.inAppShowingTriggered(
                EventType.SESSION_START,
                "session_start",
                hashMapOf(),
                currentTimeSeconds(),
                customerIds
            )
        }
        Robolectric.flushForegroundThreadScheduler()
        verify(exactly = 1) { trackingConsentManager.trackInAppMessageShown(message, CONSIDER_CONSENT) }
        verify(exactly = 0) { presenter.show(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should track and perform all actions if its enabled in callback`() = runInSingleThread { idleThreads ->
        val customerIds = customerIdsRepository.get().toHashMap()
        every { messagesCache.get() } returns arrayListOf(InAppMessageTest.buildInAppMessageWithRichstyle())
        every { drawableCache.has(any()) } returns true
        every { drawableCache.getFile(any()) } returns MockFile()
        every { drawableCache.getDrawable(any<String>()) } returns AppCompatDrawableManager.get().getDrawable(
            ApplicationProvider.getApplicationContext(),
            R.drawable.in_app_message_close_button
        )
        every { drawableCache.getDrawable(any<Int>()) } returns AppCompatDrawableManager.get().getDrawable(
            ApplicationProvider.getApplicationContext(),
            R.drawable.in_app_message_close_button
        )
        every { fontCache.has(any()) } returns true
        every { fontCache.getFontFile(any()) } returns MockFile()
        every { fontCache.getTypeface(any()) } returns null
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            arg<(Result<ArrayList<InAppMessage>>) -> Unit>(5).invoke(Result(true, arrayListOf()))
        }
        val spykCallback: InAppMessageCallback = spyk(object : InAppMessageCallback {
            override var overrideDefaultBehavior = false
            override var trackActions = true
            override fun inAppMessageShown(message: InAppMessage, context: Context) {}
            override fun inAppMessageError(message: InAppMessage?, errorMessage: String, context: Context) {}
            override fun inAppMessageClickAction(message: InAppMessage, button: InAppMessageButton, context: Context) {}
            override fun inAppMessageCloseAction(
                message: InAppMessage,
                button: InAppMessageButton?,
                interaction: Boolean,
                context: Context
            ) {
            }
        })
        Exponea.inAppMessageActionCallback = spykCallback

        val actionCallbackSlot = slot<(Activity, InAppMessagePayloadButton) -> Unit>()
        val dismissedCallbackSlot = slot<(Activity, Boolean, InAppMessagePayloadButton?) -> Unit>()
        val errorCallbackSlot = slot<(String) -> Unit>()
        val spykManager = spyk(manager)

        every {
            presenter.show(
                any(), any(), any(), any(), any(),
                capture(actionCallbackSlot), capture(dismissedCallbackSlot), capture(errorCallbackSlot)
            )
        } returns mockk()

        waitForIt { spykManager.reload { it() } }
        runBlocking {
            spykManager.inAppShowingTriggered(
                EventType.SESSION_START,
                "session_start",
                hashMapOf(),
                currentTimeSeconds(),
                customerIds
            )
        }

        Robolectric.flushForegroundThreadScheduler()

        verify(exactly = 1) {
            trackingConsentManager.trackInAppMessageShown(
                InAppMessageTest.buildInAppMessageWithRichstyle(),
                CONSIDER_CONSENT
            )
        }
        val button = InAppMessageTest.buildInAppMessageWithRichstyle().payload!!.buttons!![0]
        actionCallbackSlot.captured.invoke(mockActivity, button)
        verify(exactly = 1) {
            trackingConsentManager.trackInAppMessageClick(
                InAppMessageTest.buildInAppMessageWithRichstyle(),
                "Action",
                "https://someaddress.com",
                CONSIDER_CONSENT
            )
        }
        verify(exactly = 1) {
            spykCallback.inAppMessageClickAction(
                InAppMessageTest.buildInAppMessageWithRichstyle(),
                InAppMessageButton(button.text, button.link),
                mockActivity
            )
        }
        verify(exactly = 1) {
            spykManager.processInAppMessageAction(mockActivity, button)
        }
        dismissedCallbackSlot.captured.invoke(mockActivity, false, null)
        verify(exactly = 1) {
            spykCallback.inAppMessageCloseAction(
                InAppMessageTest.buildInAppMessageWithRichstyle(),
                null,
                false,
                mockActivity
            )
        }
        verify(exactly = 1) {
            trackingConsentManager.trackInAppMessageClose(
                InAppMessageTest.buildInAppMessageWithRichstyle(),
                null,
                false,
                CONSIDER_CONSENT
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should not track and perform any actions if its disabled in callback`() = runInSingleThread { idleThreads ->
        val customerIds = customerIdsRepository.get().toHashMap()
        every { messagesCache.get() } returns arrayListOf(InAppMessageTest.buildInAppMessageWithRichstyle())
        every { drawableCache.has(any()) } returns true
        every { drawableCache.getFile(any()) } returns MockFile()
        every { drawableCache.getDrawable(any<String>()) } returns AppCompatDrawableManager.get().getDrawable(
            ApplicationProvider.getApplicationContext(),
            R.drawable.in_app_message_close_button
        )
        every { drawableCache.getDrawable(any<Int>()) } returns AppCompatDrawableManager.get().getDrawable(
            ApplicationProvider.getApplicationContext(),
            R.drawable.in_app_message_close_button
        )
        every { fontCache.has(any()) } returns true
        every { fontCache.getFontFile(any()) } returns MockFile()
        every { fontCache.getTypeface(any()) } returns null
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            arg<(Result<ArrayList<InAppMessage>>) -> Unit>(5).invoke(Result(true, arrayListOf()))
        }
        val spykCallback: InAppMessageCallback = spyk(object : InAppMessageCallback {
            override var overrideDefaultBehavior = true
            override var trackActions = false
            override fun inAppMessageShown(message: InAppMessage, context: Context) {}
            override fun inAppMessageError(message: InAppMessage?, errorMessage: String, context: Context) {}
            override fun inAppMessageClickAction(message: InAppMessage, button: InAppMessageButton, context: Context) {}
            override fun inAppMessageCloseAction(
                message: InAppMessage,
                button: InAppMessageButton?,
                interaction: Boolean,
                context: Context
            ) {
            }
        })
        Exponea.inAppMessageActionCallback = spykCallback

        val actionCallbackSlot = slot<(Activity, InAppMessagePayloadButton) -> Unit>()
        val dismissedCallbackSlot = slot<(Activity, Boolean, InAppMessagePayloadButton?) -> Unit>()
        val errorCallbackSlot = slot<(String) -> Unit>()
        val spykManager = spyk(manager)

        every {
            presenter.show(
                any(), any(), any(), any(), any(),
                capture(actionCallbackSlot), capture(dismissedCallbackSlot), capture(errorCallbackSlot)
            )
        } returns mockk()

        waitForIt { spykManager.reload { it() } }
        runBlocking {
            spykManager.inAppShowingTriggered(
                EventType.SESSION_START,
                "session_start",
                hashMapOf(),
                currentTimeSeconds(),
                customerIds
            )
        }

        Robolectric.flushForegroundThreadScheduler()

        verify(exactly = 1) {
            trackingConsentManager.trackInAppMessageShown(
                InAppMessageTest.buildInAppMessageWithRichstyle(),
                CONSIDER_CONSENT
            )
        }
        val button = InAppMessageTest.buildInAppMessageWithRichstyle().payload!!.buttons!![0]
        actionCallbackSlot.captured.invoke(mockActivity, button)
        verify(exactly = 0) {
            trackingConsentManager.trackInAppMessageClick(any(), any(), any(), any())
        }
        verify(exactly = 1) {
            spykCallback.inAppMessageClickAction(
                InAppMessageTest.buildInAppMessageWithRichstyle(),
                InAppMessageButton(button.text, button.link),
                mockActivity
            )
        }
        verify(exactly = 0) {
            spykManager.processInAppMessageAction(any(), any())
        }
        dismissedCallbackSlot.captured.invoke(mockActivity, false, null)
        verify(exactly = 1) {
            spykCallback.inAppMessageCloseAction(
                InAppMessageTest.buildInAppMessageWithRichstyle(),
                null,
                false,
                mockActivity
            )
        }
        verify(exactly = 0) {
            trackingConsentManager.trackInAppMessageClose(any(), any(), any(), any())
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should track action when track is called in callback`() = runInSingleThread { idleThreads ->
        val customerIds = customerIdsRepository.get().toHashMap()
        every { messagesCache.get() } returns arrayListOf(InAppMessageTest.buildInAppMessageWithRichstyle())
        every { drawableCache.has(any()) } returns true
        every { drawableCache.getFile(any()) } returns MockFile()
        every { drawableCache.getDrawable(any<String>()) } returns AppCompatDrawableManager.get().getDrawable(
            ApplicationProvider.getApplicationContext(),
            R.drawable.in_app_message_close_button
        )
        every { drawableCache.getDrawable(any<Int>()) } returns AppCompatDrawableManager.get().getDrawable(
            ApplicationProvider.getApplicationContext(),
            R.drawable.in_app_message_close_button
        )
        every { fontCache.has(any()) } returns true
        every { fontCache.getFontFile(any()) } returns MockFile()
        every { fontCache.getTypeface(any()) } returns null
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            arg<(Result<ArrayList<InAppMessage>>) -> Unit>(5).invoke(Result(true, arrayListOf()))
        }
        val spykCallback: InAppMessageCallback = spyk(object : InAppMessageCallback {
            override var overrideDefaultBehavior = true
            override var trackActions = false
            override fun inAppMessageShown(message: InAppMessage, context: Context) {}
            override fun inAppMessageError(message: InAppMessage?, errorMessage: String, context: Context) {}
            override fun inAppMessageClickAction(message: InAppMessage, button: InAppMessageButton, context: Context) {
                trackingConsentManager.trackInAppMessageClick(message, button.text, button.url, CONSIDER_CONSENT)
            }

            override fun inAppMessageCloseAction(
                message: InAppMessage,
                button: InAppMessageButton?,
                interaction: Boolean,
                context: Context
            ) {
                trackingConsentManager.trackInAppMessageClose(message, button?.text, interaction, CONSIDER_CONSENT)
            }
        })
        Exponea.inAppMessageActionCallback = spykCallback

        val actionCallbackSlot = slot<(Activity, InAppMessagePayloadButton) -> Unit>()
        val dismissedCallbackSlot = slot<(Activity, Boolean, InAppMessagePayloadButton?) -> Unit>()
        val errorCallbackSlot = slot<(String) -> Unit>()
        val spykManager = spyk(manager)

        every {
            presenter.show(
                any(), any(), any(), any(), any(),
                capture(actionCallbackSlot), capture(dismissedCallbackSlot), capture(errorCallbackSlot)
            )
        } returns mockk()

        waitForIt { spykManager.reload { it() } }
        runBlocking {
            spykManager.inAppShowingTriggered(
                EventType.SESSION_START,
                "session_start",
                hashMapOf(),
                currentTimeSeconds(),
                customerIds
            )
        }

        Robolectric.flushForegroundThreadScheduler()

        verify(exactly = 1) {
            trackingConsentManager.trackInAppMessageShown(
                InAppMessageTest.buildInAppMessageWithRichstyle(),
                CONSIDER_CONSENT
            )
        }
        val button = InAppMessageTest.buildInAppMessageWithRichstyle().payload!!.buttons!![0]
        actionCallbackSlot.captured.invoke(mockActivity, button)
        verify(exactly = 1) {
            trackingConsentManager.trackInAppMessageClick(
                InAppMessageTest.buildInAppMessageWithRichstyle(),
                "Action",
                "https://someaddress.com",
                CONSIDER_CONSENT
            )
        }
    }

    @Test
    fun `should clear pendingShowRequests on identifyCustomer for MANUAL flushMode`() {
        val customerIds = customerIdsRepository.get().toHashMap()
        Exponea.flushMode = FlushMode.MANUAL
        // track event for future to prevent messages reload
        val distantFutureSeconds = (System.currentTimeMillis() / 1000.0) + TimeUnit.HOURS.toSeconds(1)
        manager.pendingShowRequests += InAppMessageShowRequest(
            "mock-type",
            mapOf("mock-prop" to "mock-val"),
            distantFutureSeconds,
            System.currentTimeMillis(),
            customerIds
        )
        val eventManager = getEventManager()
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            arg<(Result<List<InAppMessage>>) -> Unit>(5).invoke(Result(true, arrayListOf()))
        }
        messagesCache.set(arrayListOf())
        // use null eventType to skip message showing
        eventManager.track(null, Date().time.toDouble(), hashMapOf("prop" to "value"), EventType.TRACK_CUSTOMER)
        assertEquals(0, manager.pendingShowRequests.size)
    }

    @Test
    fun `should clear pendingShowRequests on identifyCustomer for IMMEDIATE flushMode`() {
        val customerIds = customerIdsRepository.get().toHashMap()
        Exponea.flushMode = FlushMode.IMMEDIATE
        // track event for future to prevent messages reload
        val distantFutureSeconds = (System.currentTimeMillis() / 1000.0) + TimeUnit.HOURS.toSeconds(1)
        manager.pendingShowRequests += InAppMessageShowRequest(
            "mock-type",
            mapOf("mock-prop" to "mock-val"),
            distantFutureSeconds,
            System.currentTimeMillis(),
            customerIds
        )
        val eventManager = getEventManager()
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            arg<(Result<List<InAppMessage>>) -> Unit>(5).invoke(Result(true, arrayListOf()))
        }
        messagesCache.set(arrayListOf())
        // use null eventType to skip message showing
        eventManager.track(null, Date().time.toDouble(), hashMapOf("prop" to "value"), EventType.TRACK_CUSTOMER)
        assertTrue(manager.pendingShowRequests.isEmpty())
    }

    @Test
    fun `should not clear pendingShowRequests on track event for MANUAL flushMode`() {
        val customerIds = customerIdsRepository.get().toHashMap()
        Exponea.flushMode = FlushMode.MANUAL
        // track event for future to prevent messages reload
        val distantFutureSeconds = (System.currentTimeMillis() / 1000.0) + TimeUnit.HOURS.toSeconds(1)
        manager.pendingShowRequests += InAppMessageShowRequest(
            "mock-type",
            mapOf("mock-prop" to "mock-val"),
            distantFutureSeconds,
            System.currentTimeMillis(),
            customerIds
        )
        val eventManager = getEventManager()
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            arg<(Result<List<InAppMessage>>) -> Unit>(5).invoke(Result(true, arrayListOf()))
        }
        // simulate loading, to invoke STOP ReloadMode
        manager.preloadStarted()
        messagesCache.set(arrayListOf())
        // trigger
        eventManager.track(null, Date().time.toDouble(), hashMapOf("prop" to "value"), EventType.SESSION_START)
        assertEquals(1, manager.pendingShowRequests.size)
    }

    @Test
    fun `should not clear pendingShowRequests on track event for IMMEDIATE flushMode`() {
        val customerIds = customerIdsRepository.get().toHashMap()
        Exponea.flushMode = FlushMode.IMMEDIATE
        // track event for future to prevent messages reload
        val distantFutureSeconds = (System.currentTimeMillis() / 1000.0) + TimeUnit.HOURS.toSeconds(1)
        manager.pendingShowRequests += InAppMessageShowRequest(
            "mock-type",
            mapOf("mock-prop" to "mock-val"),
            distantFutureSeconds,
            System.currentTimeMillis(),
            customerIds
        )
        val eventManager = getEventManager()
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            arg<(Result<List<InAppMessage>>) -> Unit>(5).invoke(Result(true, arrayListOf()))
        }
        // simulate loading, to invoke STOP ReloadMode
        manager.preloadStarted()
        messagesCache.set(arrayListOf())
        // trigger
        eventManager.track(null, Date().time.toDouble(), hashMapOf("prop" to "value"), EventType.SESSION_START)
        assertEquals(1, manager.pendingShowRequests.size)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should register pending request with trigger immediately`() = runInSingleThread { idleThreads ->
        val customerIds = customerIdsRepository.get().toHashMap()
        val activeEventType = Constants.EventTypes.sessionStart
        val pendingMessage = InAppMessageTest.buildInAppMessageWithRichstyle(
            trigger = EventFilter(activeEventType, arrayListOf()),
            imageUrl = "pending_image_url"
        )
        val otherMessage1 = InAppMessageTest.buildInAppMessageWithRichstyle(
            trigger = EventFilter("other_event", arrayListOf()),
            imageUrl = "other_image_url_1"
        )
        val otherMessage2 = InAppMessageTest.buildInAppMessageWithRichstyle(
            trigger = EventFilter("other_event", arrayListOf()),
            imageUrl = "other_image_url_2"
        )
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            arg<(Result<List<InAppMessage>>) -> Unit>(5).invoke(
                Result(true, arrayListOf(pendingMessage, otherMessage1, otherMessage2))
            )
        }
        every { drawableCache.preload(any(), any()) } answers { secondArg<((Boolean) -> Unit)?>()?.invoke(true) }
        every { messagesCache.get() } returns arrayListOf(pendingMessage, otherMessage1, otherMessage2)
        every { drawableCache.getFile(any()) } returns MockFile()
        every { drawableCache.has(any()) } answers { firstArg<String>() == "pending_image_url" }
        every { fontCache.has(any()) } returns true
        every { fontCache.getFontFile(any()) } returns MockFile()
        every { fontCache.getTypeface(any()) } returns null

        // simulate loading, to invoke STOP ReloadMode
        manager.preloadStarted()
        messagesCache.set(arrayListOf(pendingMessage, otherMessage1, otherMessage2))
        // trigger
        manager.inAppShowingTriggered(
            EventType.SESSION_START,
            activeEventType,
            hashMapOf(),
            currentTimeSeconds(),
            customerIds
        )
        assertEquals(1, manager.pendingShowRequests.size)
        assertNotNull(manager.pendingShowRequests.firstOrNull())
        assertEquals(activeEventType, manager.pendingShowRequests.first().eventType)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should register single pending request for multiple same triggers`() {
        val customerIds = customerIdsRepository.get().toHashMap()
        val activeEventType = Constants.EventTypes.sessionEnd
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            arg<(Result<List<InAppMessage>>) -> Unit>(5).invoke(
                Result(true, arrayListOf())
            )
        }
        every { drawableCache.preload(any(), any()) } answers { secondArg<((Boolean) -> Unit)?>()?.invoke(true) }
        every { messagesCache.get() } returns arrayListOf()
        every { drawableCache.getFile(any()) } returns MockFile()
        every { drawableCache.has(any()) } answers { firstArg<String>() == "pending_image_url" }
        every { fontCache.has(any()) } returns true
        every { fontCache.getFontFile(any()) } returns MockFile()
        every { fontCache.getTypeface(any()) } returns null

        for (i in 0..10) {
            manager.registerPendingShowRequest(
                activeEventType,
                hashMapOf(),
                currentTimeSeconds(),
                customerIds
            )
        }
        assertEquals(1, manager.pendingShowRequests.size)
        assertNotNull(manager.pendingShowRequests.firstOrNull())
        assertEquals(activeEventType, manager.pendingShowRequests.first().eventType)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should register pending request by latest event timestamp`() {
        val customerIds = customerIdsRepository.get().toHashMap()
        val activeEventType = Constants.EventTypes.sessionEnd
        val pendingMessage = InAppMessageTest.buildInAppMessageWithRichstyle(
            trigger = EventFilter(activeEventType, arrayListOf()),
            imageUrl = "pending_image_url"
        )
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            arg<(Result<List<InAppMessage>>) -> Unit>(5).invoke(
                Result(true, arrayListOf(pendingMessage))
            )
        }
        every { drawableCache.preload(any(), any()) } answers { secondArg<((Boolean) -> Unit)?>()?.invoke(true) }
        every { messagesCache.get() } returns arrayListOf(pendingMessage)
        every { drawableCache.getFile(any()) } returns MockFile()
        every { drawableCache.has(any()) } answers { firstArg<String>() == "pending_image_url" }
        every { fontCache.has(any()) } returns true
        every { fontCache.getFontFile(any()) } returns MockFile()
        every { fontCache.getTypeface(any()) } returns null

        val latestEventTimestamp = currentTimeSeconds()
        for (i in 0..10) {
            manager.registerPendingShowRequest(
                activeEventType,
                hashMapOf(),
                latestEventTimestamp - (i * 1000),
                customerIds
            )
        }
        assertEquals(1, manager.pendingShowRequests.size)
        assertNotNull(manager.pendingShowRequests.firstOrNull())
        assertEquals(activeEventType, manager.pendingShowRequests.first().eventType)
        assertEquals(latestEventTimestamp, manager.pendingShowRequests.first().eventTimestamp)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should pick no message if another is shown`() {
        val activeEventType = Constants.EventTypes.sessionEnd
        val pendingMessage = InAppMessageTest.buildInAppMessageWithRichstyle(
            trigger = EventFilter(activeEventType, arrayListOf()),
            imageUrl = "pending_image_url"
        )
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            arg<(Result<List<InAppMessage>>) -> Unit>(5).invoke(
                Result(true, arrayListOf(pendingMessage))
            )
        }
        every { drawableCache.preload(any(), any()) } answers { secondArg<((Boolean) -> Unit)?>()?.invoke(true) }
        every { messagesCache.get() } returns arrayListOf(pendingMessage)
        every { drawableCache.getFile(any()) } returns MockFile()
        every { drawableCache.has(any()) } answers { firstArg<String>() == "pending_image_url" }
        every { fontCache.has(any()) } returns true
        every { fontCache.getFontFile(any()) } returns MockFile()
        every { fontCache.getTypeface(any()) } returns null
        registerPendingRequest(activeEventType)
        every { presenter.isPresenting() } returns true
        val pickedMessage = manager.pickPendingMessage()
        assertNull(pickedMessage)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should pick no message if customer IDs not matched`() {
        val activeEventType = Constants.EventTypes.sessionEnd
        val pendingMessage = InAppMessageTest.buildInAppMessageWithRichstyle(
            trigger = EventFilter(activeEventType, arrayListOf()),
            imageUrl = "pending_image_url"
        )
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            arg<(Result<List<InAppMessage>>) -> Unit>(5).invoke(
                Result(true, arrayListOf(pendingMessage))
            )
        }
        every { drawableCache.preload(any(), any()) } answers { secondArg<((Boolean) -> Unit)?>()?.invoke(true) }
        every { messagesCache.get() } returns arrayListOf(pendingMessage)
        every { drawableCache.getFile(any()) } returns MockFile()
        every { drawableCache.has(any()) } answers { firstArg<String>() == "pending_image_url" }
        every { fontCache.has(any()) } returns true
        every { fontCache.getFontFile(any()) } returns MockFile()
        every { fontCache.getTypeface(any()) } returns null
        val customerIds = hashMapOf<String, String?>(
            "cookie" to "123456",
            "registed" to "john@doe.com"
        )
        registerPendingRequest(activeEventType, customerIds = customerIds)
        every { presenter.isPresenting() } returns false
        val pickedMessage = manager.pickPendingMessage()
        assertNull(pickedMessage)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should pick no message if filter not matched`() {
        val activeEventType = Constants.EventTypes.sessionEnd
        val pendingMessage = InAppMessageTest.buildInAppMessageWithRichstyle(
            trigger = EventFilter("not_active_event_type", arrayListOf()),
            imageUrl = "pending_image_url"
        )
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            arg<(Result<List<InAppMessage>>) -> Unit>(5).invoke(
                Result(true, arrayListOf(pendingMessage))
            )
        }
        every { drawableCache.preload(any(), any()) } answers { secondArg<((Boolean) -> Unit)?>()?.invoke(true) }
        every { messagesCache.get() } returns arrayListOf(pendingMessage)
        every { drawableCache.getFile(any()) } returns MockFile()
        every { drawableCache.has(any()) } answers { firstArg<String>() == "pending_image_url" }
        every { fontCache.has(any()) } returns true
        every { fontCache.getFontFile(any()) } returns MockFile()
        every { fontCache.getTypeface(any()) } returns null
        registerPendingRequest(activeEventType)
        every { presenter.isPresenting() } returns false
        val pickedMessage = manager.pickPendingMessage()
        assertNull(pickedMessage)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should pick message with top priority`() {
        val activeEventType = Constants.EventTypes.sessionEnd
        val pendingMessageTopPrio = InAppMessageTest.buildInAppMessageWithRichstyle(
            trigger = EventFilter(activeEventType, arrayListOf()),
            imageUrl = "pending_image_url",
            priority = 100,
            id = "12345"
        )
        val pendingMessageSecond = InAppMessageTest.buildInAppMessageWithRichstyle(
            trigger = EventFilter(activeEventType, arrayListOf()),
            imageUrl = "pending_image_url",
            priority = 10,
            id = "67890"
        )
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            arg<(Result<List<InAppMessage>>) -> Unit>(5).invoke(
                Result(true, arrayListOf(pendingMessageTopPrio, pendingMessageSecond))
            )
        }
        every { drawableCache.preload(any(), any()) } answers { secondArg<((Boolean) -> Unit)?>()?.invoke(true) }
        every { messagesCache.get() } returns arrayListOf(pendingMessageTopPrio, pendingMessageSecond)
        every { drawableCache.getFile(any()) } returns MockFile()
        every { drawableCache.has(any()) } answers { firstArg<String>() == "pending_image_url" }
        every { fontCache.has(any()) } returns true
        every { fontCache.getFontFile(any()) } returns MockFile()
        every { fontCache.getTypeface(any()) } returns null
        registerPendingRequest(activeEventType)
        every { presenter.isPresenting() } returns false
        val pickedMessage = manager.pickPendingMessage()
        assertNotNull(pickedMessage)
        assertEquals(pendingMessageTopPrio.id, pickedMessage.second.id)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should pick random message with same priority`() {
        val activeEventType = Constants.EventTypes.sessionEnd
        val pendingMessage1 = InAppMessageTest.buildInAppMessageWithRichstyle(
            trigger = EventFilter(activeEventType, arrayListOf()),
            imageUrl = "pending_image_url",
            priority = 100,
            id = "12345"
        )
        val pendingMessage2 = InAppMessageTest.buildInAppMessageWithRichstyle(
            trigger = EventFilter(activeEventType, arrayListOf()),
            imageUrl = "pending_image_url",
            priority = 100,
            id = "67890"
        )
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            arg<(Result<List<InAppMessage>>) -> Unit>(5).invoke(
                Result(true, arrayListOf(pendingMessage1, pendingMessage2))
            )
        }
        every { drawableCache.preload(any(), any()) } answers { secondArg<((Boolean) -> Unit)?>()?.invoke(true) }
        every { messagesCache.get() } returns arrayListOf(pendingMessage1, pendingMessage2)
        every { drawableCache.getFile(any()) } returns MockFile()
        every { drawableCache.has(any()) } answers { firstArg<String>() == "pending_image_url" }
        every { fontCache.has(any()) } returns true
        every { fontCache.getFontFile(any()) } returns MockFile()
        every { fontCache.getTypeface(any()) } returns null
        registerPendingRequest(activeEventType)
        every { presenter.isPresenting() } returns false
        val pickedMessage = manager.pickPendingMessage()
        assertNotNull(pickedMessage)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should pick random message with null priority`() {
        val activeEventType = Constants.EventTypes.sessionEnd
        val pendingMessage1 = InAppMessageTest.buildInAppMessageWithRichstyle(
            trigger = EventFilter(activeEventType, arrayListOf()),
            imageUrl = "pending_image_url",
            priority = null,
            id = "12345"
        )
        val pendingMessage2 = InAppMessageTest.buildInAppMessageWithRichstyle(
            trigger = EventFilter(activeEventType, arrayListOf()),
            imageUrl = "pending_image_url",
            priority = null,
            id = "67890"
        )
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            arg<(Result<List<InAppMessage>>) -> Unit>(5).invoke(
                Result(true, arrayListOf(pendingMessage1, pendingMessage2))
            )
        }
        every { drawableCache.preload(any(), any()) } answers { secondArg<((Boolean) -> Unit)?>()?.invoke(true) }
        every { messagesCache.get() } returns arrayListOf(pendingMessage1, pendingMessage2)
        every { drawableCache.getFile(any()) } returns MockFile()
        every { drawableCache.has(any()) } answers { firstArg<String>() == "pending_image_url" }
        every { fontCache.has(any()) } returns true
        every { fontCache.getFontFile(any()) } returns MockFile()
        every { fontCache.getTypeface(any()) } returns null
        registerPendingRequest(activeEventType)
        every { presenter.isPresenting() } returns false
        val pickedMessage = manager.pickPendingMessage()
        assertNotNull(pickedMessage)
    }

    @Test
    fun `should track telemetry on message shown`() {
        mockkConstructorFix(TelemetryManager::class)
        val telemetryTelemetryEventSlot = slot<com.exponea.sdk.telemetry.model.TelemetryEvent>()
        val telemetryPropertiesSlot = slot<MutableMap<String, String>>()
        every {
            anyConstructed<TelemetryManager>().reportEvent(
                capture(telemetryTelemetryEventSlot),
                capture(telemetryPropertiesSlot)
            )
        } just Runs
        Exponea.telemetry = TelemetryManager(ApplicationProvider.getApplicationContext())
        val inAppMessage = InAppMessageTest.buildInAppMessageWithRichstyle()
        every { messagesCache.get() } returns arrayListOf(inAppMessage)
        every { drawableCache.has(any()) } returns true
        every { drawableCache.getFile(any()) } returns MockFile()
        every { drawableCache.getDrawable(any<String>()) } returns AppCompatDrawableManager.get().getDrawable(
            ApplicationProvider.getApplicationContext(),
            R.drawable.in_app_message_close_button
        )
        every { drawableCache.getDrawable(any<Int>()) } returns AppCompatDrawableManager.get().getDrawable(
            ApplicationProvider.getApplicationContext(),
            R.drawable.in_app_message_close_button
        )
        every { fontCache.has(any()) } returns true
        every { fontCache.getFontFile(any()) } returns MockFile()
        every { fontCache.getTypeface(any()) } returns null
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            arg<(Result<ArrayList<InAppMessage>>) -> Unit>(5)
                .invoke(Result(true, arrayListOf(inAppMessage)))
        }
        val presentCalled = CountDownLatch(1)
        val spykManager = spyk(manager)
        every {
            presenter.show(any(), any(), any(), any(), any(), any(), any(), any())
        } answers {
            presentCalled.countDown()
            mockk()
        }
        waitForIt { spykManager.reload { it() } }
        registerPendingRequest("session_start", spykManager)
        spykManager.pickAndShowMessage()
        assertTrue(presentCalled.await(10, TimeUnit.SECONDS))
        verify(exactly = 1) {
            trackingConsentManager.trackInAppMessageShown(inAppMessage, CONSIDER_CONSENT)
        }
        assertTrue(telemetryTelemetryEventSlot.isCaptured)
        val capturedEventType = telemetryTelemetryEventSlot.captured
        assertNotNull(capturedEventType)
        assertEquals(com.exponea.sdk.telemetry.model.TelemetryEvent.IN_APP_MESSAGE_SHOWN, capturedEventType)
        assertTrue(telemetryPropertiesSlot.isCaptured)
        val capturedProps = telemetryPropertiesSlot.captured
        assertNotNull(capturedProps)
        assertEquals("modal", capturedProps["type"])
    }

    @Test
    fun `should handle concurrent registration and picking without losing requests`() {
        val sessionEndEventType = Constants.EventTypes.sessionEnd
        val sessionStartEventType = Constants.EventTypes.sessionStart
        val customerIds = customerIdsRepository.get().toHashMap()

        val sessionEndMessage = InAppMessageTest.buildInAppMessageWithRichstyle(
            trigger = EventFilter(sessionEndEventType, arrayListOf()),
            imageUrl = "session_end_image_url",
            id = "session_end_msg",
            priority = 0
        )
        val sessionStartMessage = InAppMessageTest.buildInAppMessageWithRichstyle(
            trigger = EventFilter(sessionStartEventType, arrayListOf()),
            imageUrl = "session_start_image_url",
            id = "session_start_msg",
            priority = 100
        )

        every { messagesCache.get() } returns arrayListOf(sessionEndMessage, sessionStartMessage)
        every { drawableCache.has(any()) } returns true
        every { drawableCache.preload(any(), any()) } answers { secondArg<((Boolean) -> Unit)?>()?.invoke(true) }
        every { fontCache.has(any()) } returns true
        every { presenter.isPresenting() } returns false

        val iterations = 50
        var lostRequestsCount = 0

        // With proper synchronization, session_start should either:
        // 1. Be picked by pickPendingMessage (if registered before pick reads the list)
        // 2. Remain in pending requests (if registered after pick clears)
        // It should NEVER be lost (registered but neither picked nor pending)
        repeat(iterations) {
            manager.pendingShowRequests = arrayListOf()

            manager.registerPendingShowRequest(
                sessionEndEventType,
                hashMapOf(),
                currentTimeSeconds(),
                customerIds
            )

            val barrier = CountDownLatch(2)
            val allDone = CountDownLatch(2)
            val pickedEventType = java.util.concurrent.atomic.AtomicReference<String?>(null)

            val registerThread = Thread {
                barrier.countDown()
                barrier.await(1, TimeUnit.SECONDS)
                manager.registerPendingShowRequest(
                    sessionStartEventType,
                    hashMapOf(),
                    currentTimeSeconds(),
                    customerIds
                )
                allDone.countDown()
            }

            val pickThread = Thread {
                barrier.countDown()
                barrier.await(1, TimeUnit.SECONDS)
                val picked = manager.pickPendingMessage()
                pickedEventType.set(picked?.first?.eventType)
                allDone.countDown()
            }

            registerThread.start()
            pickThread.start()

            allDone.await(5, TimeUnit.SECONDS)
            registerThread.join(1000)
            pickThread.join(1000)

            val sessionStartWasPicked = pickedEventType.get() == sessionStartEventType
            val sessionStartIsPending = manager.pendingShowRequests.any {
                it.eventType == sessionStartEventType
            }

            if (!sessionStartWasPicked && !sessionStartIsPending) lostRequestsCount++
        }

        assertEquals(
            0,
            lostRequestsCount,
            "Expected no lost requests with proper synchronization, but $lostRequestsCount " +
                    "requests were lost out of $iterations iterations."
        )
    }

    @Test
    fun `should track telemetry on messages fetch`() {
        mockkConstructorFix(TelemetryManager::class)
        val telemetryTelemetryEventSlot = slot<com.exponea.sdk.telemetry.model.TelemetryEvent>()
        val telemetryPropertiesSlot = slot<MutableMap<String, String>>()
        every {
            anyConstructed<TelemetryManager>().reportEvent(
                capture(telemetryTelemetryEventSlot),
                capture(telemetryPropertiesSlot)
            )
        } just Runs
        Exponea.telemetry = TelemetryManager(ApplicationProvider.getApplicationContext())
        val inAppMessage = InAppMessageTest.buildInAppMessageWithRichstyle()
        every { messagesCache.get() } returns arrayListOf(inAppMessage)
        every { drawableCache.has(any()) } returns true
        every { drawableCache.getFile(any()) } returns MockFile()
        every { drawableCache.getDrawable(any<String>()) } returns AppCompatDrawableManager.get().getDrawable(
            ApplicationProvider.getApplicationContext(),
            R.drawable.in_app_message_close_button
        )
        every { drawableCache.getDrawable(any<Int>()) } returns AppCompatDrawableManager.get().getDrawable(
            ApplicationProvider.getApplicationContext(),
            R.drawable.in_app_message_close_button
        )
        every { fontCache.has(any()) } returns true
        every { fontCache.getFontFile(any()) } returns MockFile()
        every { fontCache.getTypeface(any()) } returns null
        every {
            fetchManager.fetchInAppMessages(
                any<ProjectConfig>(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        } answers {
            arg<(Result<ArrayList<InAppMessage>>) -> Unit>(5)
                .invoke(Result(true, arrayListOf(inAppMessage)))
        }
        val presentCalled = CountDownLatch(1)
        val spykManager = spyk(manager)
        every {
            presenter.show(any(), any(), any(), any(), any(), any(), any(), any())
        } answers {
            presentCalled.countDown()
            mockk()
        }
        waitForIt { spykManager.reload { it() } }
        assertTrue(telemetryTelemetryEventSlot.isCaptured)
        val capturedEventType = telemetryTelemetryEventSlot.captured
        assertNotNull(capturedEventType)
        assertEquals(com.exponea.sdk.telemetry.model.TelemetryEvent.IN_APP_MESSAGE_FETCH, capturedEventType)
        assertTrue(telemetryPropertiesSlot.isCaptured)
        val capturedProps = telemetryPropertiesSlot.captured
        assertNotNull(capturedProps)
        assertEquals("1", capturedProps["count"])
        assertTrue(capturedProps["data"]!!.isNotEmpty())
    }

    /** Holds every catalog fetch open; returns the onSuccess callbacks in call order. */
    private fun holdCatalogFetches(): MutableList<(Result<ArrayList<InAppMessage>>) -> Unit> {
        val pending = mutableListOf<(Result<ArrayList<InAppMessage>>) -> Unit>()
        every {
            fetchManager.fetchInAppMessages(any<ProjectConfig>(), any(), any(), any(), any(), any(), any())
        } answers {
            pending.add(arg(5))
        }
        return pending
    }

    private fun verifyCatalogFetchCount(count: Int) {
        verify(exactly = count) {
            fetchManager.fetchInAppMessages(any<ProjectConfig>(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `should join running reload instead of fetching again`() {
        val pending = holdCatalogFetches()
        val results = mutableListOf<kotlin.Result<Unit>>()
        manager.reload { results.add(it) }
        manager.reload { results.add(it) }
        manager.reload(null)
        verifyCatalogFetchCount(1)
        assertThat(results.isEmpty(), equalTo(true))
        pending.single().invoke(Result(true, arrayListOf()))
        assertThat(results.size, equalTo(2))
        assertThat(results.all { it.isSuccess }, equalTo(true))
    }

    @Test
    fun `should fetch again after running reload finished`() {
        val pending = holdCatalogFetches()
        manager.reload(null)
        pending.removeAt(0).invoke(Result(true, arrayListOf()))
        manager.reload(null)
        verifyCatalogFetchCount(2)
    }

    @Test
    fun `should not join running reload of another customer`() {
        holdCatalogFetches()
        manager.reload(hashMapOf("cookie" to "first"))
        manager.reload(hashMapOf("cookie" to "second"))
        verifyCatalogFetchCount(2)
    }

    @Test
    fun `should complete reload once after all retries failed`() {
        every {
            fetchManager.fetchInAppMessages(any<ProjectConfig>(), any(), any(), any(), any(), any(), any())
        } answers {
            arg<(Result<FetchError>) -> Unit>(6).invoke(Result(false, FetchError(null, "error")))
        }
        val results = mutableListOf<kotlin.Result<Unit>>()
        manager.reload { results.add(it) }
        assertThat(results.size, equalTo(1))
        assertThat(results.single().isFailure, equalTo(true))
        // Retries belong to the finished reload, the next call starts a new one
        manager.reload { results.add(it) }
        assertThat(results.size, equalTo(2))
        verifyCatalogFetchCount(2 * (InAppMessageManagerImpl.MAX_RETRY_COUNT + 1))
    }

    @Test
    fun `should not join reload started before clear`() {
        holdCatalogFetches()
        every { messagesCache.clear() } returns true
        every { inAppMessageDisplayStateRepository.clear() } just Runs
        manager.reload(null)
        manager.clear()
        manager.reload(null)
        verifyCatalogFetchCount(2)
    }

    @Test
    fun `should complete reload when processing fetched messages fails`() {
        val pending = holdCatalogFetches()
        every { messagesCache.set(any()) } throws IllegalStateException("cache write failed")
        val results = mutableListOf<kotlin.Result<Unit>>()
        manager.reload { results.add(it) }
        manager.reload { results.add(it) }

        pending.single().invoke(Result(true, arrayListOf()))

        assertThat(results.size, equalTo(2))
        assertThat(results.all { it.isFailure }, equalTo(true))
        // The failed reload is finished, the next one fetches instead of joining it
        manager.reload(null)
        verifyCatalogFetchCount(2)
    }
}
