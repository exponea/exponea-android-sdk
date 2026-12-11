package com.exponea.sdk.manager

import android.os.Build
import com.exponea.sdk.models.ProjectConfig
import com.exponea.sdk.network.ExponeaService
import com.exponea.sdk.network.ExponeaServiceImpl
import com.exponea.sdk.testutil.ExponeaMockServer
import com.exponea.sdk.testutil.OkHttpTestNetworkHandler
import com.exponea.sdk.testutil.waitForIt
import com.exponea.sdk.util.ExponeaGson
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.hamcrest.CoreMatchers.equalTo
import org.hamcrest.CoreMatchers.instanceOf
import org.hamcrest.CoreMatchers.notNullValue
import org.hamcrest.CoreMatchers.nullValue
import org.hamcrest.MatcherAssert.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P])
@LooperMode(LooperMode.Mode.LEGACY)
internal class MobileBundleLoaderImplTest {
    private lateinit var server: MockWebServer
    private lateinit var loader: MobileBundleLoaderImpl
    private var fakeNow = 1_000_000L

    private val bundleBody = """{"success":true,"data":[],"in_app_messages":[]}"""

    @Before
    fun before() {
        server = ExponeaMockServer.createServer()
        loader = MobileBundleLoaderImpl(
            ExponeaServiceImpl(ExponeaGson.instance, OkHttpTestNetworkHandler()),
            ExponeaGson.instance,
            currentTimeMillis = { fakeNow }
        )
    }

    @After
    fun after() {
        server.shutdown()
    }

    private fun dispatch(handler: (RecordedRequest) -> MockResponse) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = handler(request)
        }
    }

    private fun projectConfig(token: String = "mock-project-token") =
        ProjectConfig(server.url("/").toString(), token, "mock-auth")

    private fun load(token: String = "mock-project-token"): MobileBundleResult {
        var result: MobileBundleResult? = null
        waitForIt { done ->
            loader.load(projectConfig(token)) {
                result = it
                done()
            }
        }
        return result!!
    }

    private fun requests(): List<RecordedRequest> =
        (0 until server.requestCount).mapNotNull { server.takeRequest(1, TimeUnit.SECONDS) }

    @Test
    fun `should share one request between concurrent loads`() {
        dispatch { MockResponse().setResponseCode(200).setBodyDelay(200, TimeUnit.MILLISECONDS).setBody(bundleBody) }
        val latch = CountDownLatch(3)
        val results = mutableListOf<MobileBundleResult>()
        repeat(3) {
            loader.load(projectConfig()) {
                synchronized(results) { results.add(it) }
                latch.countDown()
            }
        }
        assertThat(latch.await(5, TimeUnit.SECONDS), equalTo(true))
        assertThat(server.requestCount, equalTo(1))
        assertThat(results.map { (it as MobileBundleResult.Loaded).body }, equalTo(List(3) { bundleBody }))
    }

    @Test
    fun `should reuse bundle within memo window and fetch again after it`() {
        dispatch { MockResponse().setResponseCode(200).setBody(bundleBody) }
        assertThat(load(), instanceOf(MobileBundleResult.Loaded::class.java))
        fakeNow += BUNDLE_MEMO_TTL_MILLIS - 1
        assertThat((load() as MobileBundleResult.Loaded).body, equalTo(bundleBody))
        assertThat(server.requestCount, equalTo(1))
        fakeNow += 1
        assertThat(load(), instanceOf(MobileBundleResult.Loaded::class.java))
        assertThat(server.requestCount, equalTo(2))
    }

    @Test
    fun `should deliver failure to all joined callers and not memoize it`() {
        dispatch { MockResponse().setResponseCode(500).setBodyDelay(200, TimeUnit.MILLISECONDS) }
        val latch = CountDownLatch(2)
        val results = mutableListOf<MobileBundleResult>()
        repeat(2) {
            loader.load(projectConfig()) {
                synchronized(results) { results.add(it) }
                latch.countDown()
            }
        }
        assertThat(latch.await(5, TimeUnit.SECONDS), equalTo(true))
        assertThat(results.map { (it as MobileBundleResult.HttpError).code }, equalTo(listOf(500, 500)))
        assertThat(server.requestCount, equalTo(1))
        dispatch { MockResponse().setResponseCode(200).setBody(bundleBody) }
        assertThat(load(), instanceOf(MobileBundleResult.Loaded::class.java))
        assertThat(server.requestCount, equalTo(2))
    }

    @Test
    fun `should not memoize bundle that server marks unsuccessful`() {
        dispatch { MockResponse().setResponseCode(200).setBody("""{"success":false}""") }
        assertThat((load() as MobileBundleResult.Loaded).body, equalTo("""{"success":false}"""))
        load()
        assertThat(server.requestCount, equalTo(2))
    }

    @Test
    fun `should fetch bundle again after clear`() {
        dispatch { MockResponse().setResponseCode(200).setHeader("ETag", "\"e1\"").setBody(bundleBody) }
        load()
        loader.clear()
        load()
        val requests = requests()
        assertThat(requests.size, equalTo(2))
        // Clearing drops the ETag too
        assertThat(requests[1].getHeader("If-None-Match"), nullValue())
    }

    @Test
    fun `should keep separate bundles per project token`() {
        dispatch { MockResponse().setResponseCode(200).setBody(bundleBody) }
        load("token-a")
        load("token-b")
        val requests = requests()
        assertThat(requests.size, equalTo(2))
        assertThat(requests[0].path!!.contains("/token-a/"), equalTo(true))
        assertThat(requests[1].path!!.contains("/token-b/"), equalTo(true))
    }

    @Test
    fun `should revalidate expired bundle with etag and reuse body on 304`() {
        dispatch { request ->
            if (request.getHeader("If-None-Match") == "\"e1\"") {
                MockResponse().setResponseCode(304).setHeader("ETag", "\"e1\"")
            } else {
                MockResponse().setResponseCode(200).setHeader("ETag", "\"e1\"").setBody(bundleBody)
            }
        }
        load()
        fakeNow += BUNDLE_MEMO_TTL_MILLIS
        assertThat((load() as MobileBundleResult.Loaded).body, equalTo(bundleBody))
        // 304 refreshed the memo window
        load()
        val requests = requests()
        assertThat(requests.size, equalTo(2))
        assertThat(requests[0].getHeader("If-None-Match"), nullValue())
        assertThat(requests[1].getHeader("If-None-Match"), equalTo("\"e1\""))
    }

    @Test
    fun `should refetch without etag when 304 arrives after clear`() {
        val revalidationReceived = CountDownLatch(1)
        val releaseRevalidation = CountDownLatch(1)
        dispatch { request ->
            if (request.getHeader("If-None-Match") != null) {
                revalidationReceived.countDown()
                releaseRevalidation.await(5, TimeUnit.SECONDS)
                MockResponse().setResponseCode(304)
            } else {
                MockResponse().setResponseCode(200).setHeader("ETag", "\"e1\"").setBody(bundleBody)
            }
        }
        load()
        fakeNow += BUNDLE_MEMO_TTL_MILLIS
        var result: MobileBundleResult? = null
        waitForIt { done ->
            loader.load(projectConfig()) {
                result = it
                done()
            }
            assertThat(revalidationReceived.await(5, TimeUnit.SECONDS), equalTo(true))
            loader.clear()
            releaseRevalidation.countDown()
        }
        assertThat((result as MobileBundleResult.Loaded).body, equalTo(bundleBody))
        val requests = requests()
        assertThat(requests.size, equalTo(3))
        assertThat(requests[1].getHeader("If-None-Match"), notNullValue())
        assertThat(requests[2].getHeader("If-None-Match"), nullValue())
    }

    @Test
    fun `should report network error to caller`() {
        dispatch { MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) }
        assertThat(load(), instanceOf(MobileBundleResult.NetworkError::class.java))
    }

    @Test
    fun `should complete callers when bundle body is cut off and fetch again`() {
        dispatch { MockResponse().setBody(bundleBody).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY) }
        assertThat(load(), instanceOf(MobileBundleResult.NetworkError::class.java))
        dispatch { MockResponse().setResponseCode(200).setBody(bundleBody) }
        assertThat(load(), instanceOf(MobileBundleResult.Loaded::class.java))
        assertThat(server.requestCount, equalTo(2))
    }

    @Test
    fun `should complete callers when request cannot be started`() {
        val api = mockk<ExponeaService>()
        every { api.fetchMobileBundle(any<ProjectConfig>(), any()) } throws IllegalStateException("no client")
        loader = MobileBundleLoaderImpl(api, ExponeaGson.instance, currentTimeMillis = { fakeNow })
        assertThat(load(), instanceOf(MobileBundleResult.NetworkError::class.java))
        // The failed request is not left running, the next load tries again
        assertThat(load(), instanceOf(MobileBundleResult.NetworkError::class.java))
        verify(exactly = 2) { api.fetchMobileBundle(any<ProjectConfig>(), any()) }
    }
}
