package com.exponea.sdk.manager

import android.os.Build
import com.exponea.sdk.models.CustomerIds
import com.exponea.sdk.models.CustomerRecommendationOptions
import com.exponea.sdk.models.FetchError
import com.exponea.sdk.models.InAppMessage
import com.exponea.sdk.models.ProjectConfig
import com.exponea.sdk.models.SegmentTest
import com.exponea.sdk.models.SegmentationCategories
import com.exponea.sdk.network.ExponeaService
import com.exponea.sdk.network.ExponeaServiceImpl
import com.exponea.sdk.testutil.ExponeaMockServer
import com.exponea.sdk.testutil.ExponeaSDKTest
import com.exponea.sdk.testutil.OkHttpTestNetworkHandler
import com.exponea.sdk.testutil.mocks.ExponeaMockService
import com.exponea.sdk.testutil.waitForIt
import com.exponea.sdk.util.ExponeaGson
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.hamcrest.CoreMatchers.containsString
import org.hamcrest.CoreMatchers.equalTo
import org.hamcrest.CoreMatchers.instanceOf
import org.hamcrest.CoreMatchers.not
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
internal class FetchManagerTest : ExponeaSDKTest() {
    override val stubAppInboxFetch = false

    private lateinit var server: MockWebServer

    @Before
    fun before() {
        server = ExponeaMockServer.createServer()
    }

    @After
    fun after() {
        server.shutdown()
    }

    val consentsResponse = """
    {
      "results": [
        {
          "id": "other",
          "legitimate_interest": false,
          "sources": {
            "crm": true,
            "import": true,
            "list_unsubscribe": true,
            "page": true,
            "private_api": true,
            "public_api": false,
            "scenario": true
          },
          "translations": {
            "": {
              "description": null,
              "name": "Other"
            }
          }
        }
      ],
      "success": true
    }
    """

    val recommendationsResponse = """
        {
          "results": [
            {
              "success": true,
              "value": [
                {
                  "description": "an awesome book",
                  "engine_name": "random",
                  "image": "no image available",
                  "item_id": "1",
                  "name": "book",
                  "price": 19.99,
                  "product_id": "1",
                  "recommendation_id": "5dd6af3d147f518cb457c63c",
                  "recommendation_variant_id": null
                },
                {
                  "description": "super awesome off-brand phone",
                  "engine_name": "random",
                  "image": "just google one",
                  "item_id": "3",
                  "name": "mobile phone",
                  "price": 499.99,
                  "product_id": "3",
                  "recommendation_id": "5dd6af3d147f518cb457c63c",
                  "recommendation_variant_id": "mock id"
                }
              ]
            }
          ],
          "success": true
        }
        """

    fun getResponse(response: String?): ResponseBody? {
        return response?.toResponseBody("application/json".toMediaType())
    }

    @Test
    fun `should call onSuccess when server returns valid non-empty data for consents`() {
        waitForIt {
            FetchManagerImpl(
                ExponeaMockService(true, getResponse(consentsResponse)),
                ExponeaGson.instance
            ).fetchConsents(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                onSuccess = { result ->
                    it.assertEquals(1, result.results.size)
                    it.assertEquals(false, result.results[0].legitimateInterest)
                    it()
                },
                onFailure = { _ -> it.fail("This should not happen") }
            )
        }
    }

    @Test
    fun `should call onFailure when server returns invalid json for consents`() {
        waitForIt {
            FetchManagerImpl(ExponeaMockService(true, getResponse("{{{{")), ExponeaGson.instance).fetchConsents(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                onSuccess = { _ -> it.fail("This should not happen") },
                onFailure = { _ -> it() }
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onFailure when server returns empty json for consents`() {
        waitForIt {
            FetchManagerImpl(ExponeaMockService(true, getResponse("{}")), ExponeaGson.instance).fetchConsents(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                onSuccess = { _ -> it.fail("This should not happen") },
                onFailure = { _ -> it() }
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onFailure when server returns false state for consents`() {
        waitForIt {
            FetchManagerImpl(
                ExponeaMockService(true, getResponse("{success: false, results:[]}")),
                ExponeaGson.instance
            ).fetchConsents(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                onSuccess = { _ -> it.fail("This should not happen") },
                onFailure = { _ -> it() }
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onFailure when server returns empty data json for consents`() {
        waitForIt {
            FetchManagerImpl(
                ExponeaMockService(true, getResponse("{success: true, results:[]}")),
                ExponeaGson.instance
            ).fetchConsents(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                onSuccess = { _ -> it.fail("This should not happen") },
                onFailure = { _ -> it() }
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onFailure when server returns raw-empty for consents`() {
        waitForIt {
            FetchManagerImpl(ExponeaMockService(true, getResponse("")), ExponeaGson.instance).fetchConsents(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                onSuccess = { _ -> it.fail("This should not happen") },
                onFailure = { _ -> it() }
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onFailure when server returns null for consents`() {
        waitForIt {
            FetchManagerImpl(ExponeaMockService(true, getResponse(null)), ExponeaGson.instance).fetchConsents(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                onSuccess = { _ -> it.fail("This should not happen") },
                onFailure = { _ -> it() }
            )
        }
    }

    @Test
    fun `should call onFailure when server returns error code for consents`() {
        waitForIt {
            FetchManagerImpl(
                ExponeaMockService(false, getResponse(consentsResponse)),
                ExponeaGson.instance
            ).fetchConsents(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                onSuccess = { _ -> it.fail("This should not happen") },
                onFailure = { _ -> it() }
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onSuccess when server returns empty data json InApps`() {
        waitForIt {
            FetchManagerImpl(
                ExponeaMockService(true, getResponse("{success:true, results:[]}")),
                ExponeaGson.instance
            ).fetchInAppMessages(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                CustomerIds(hashMapOf("user" to "test")),
                onSuccess = { _ -> it() },
                onFailure = { _ -> it.fail("This should not happen") }
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onSuccess when server returns null data json InApps`() {
        waitForIt {
            FetchManagerImpl(
                ExponeaMockService(true, getResponse("{success:true}")),
                ExponeaGson.instance
            ).fetchInAppMessages(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                CustomerIds(hashMapOf("user" to "test")),
                onSuccess = { _ -> it() },
                onFailure = { _ -> it.fail("This should not happen") }
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onFailure when server returns false state InApps`() {
        waitForIt {
            val emptyResponseInstance = ExponeaMockService(true, getResponse("{success:false}"))
            val fetchManagerImpl = FetchManagerImpl(emptyResponseInstance, ExponeaGson.instance)
            fetchManagerImpl.fetchInAppMessages(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                CustomerIds(hashMapOf("user" to "test")),
                onSuccess = { _ -> it.fail("This should not happen") },
                onFailure = { _ -> it() }
            )
        }
    }

    @Test
    fun `should call onFailure when server returns raw-empty InApps`() {
        waitForIt {
            FetchManagerImpl(
                ExponeaMockService(true, getResponse("")),
                ExponeaGson.instance
            ).fetchInAppMessages(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                CustomerIds(hashMapOf("user" to "test")),
                onSuccess = { _ -> it.fail("This should not happen") },
                onFailure = { _ -> it() }
            )
        }
    }

    @Test
    fun `should call onFailure when server returns invalid json InApps`() {
        waitForIt {
            FetchManagerImpl(
                ExponeaMockService(true, getResponse("{{{")),
                ExponeaGson.instance
            ).fetchInAppMessages(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                CustomerIds(hashMapOf("user" to "test")),
                onSuccess = { _ -> it.fail("This should not happen") },
                onFailure = { _ -> it() }
            )
        }
    }

    @Test
    fun `should call onFailure when server returns null InApps`() {
        waitForIt {
            FetchManagerImpl(
                ExponeaMockService(true, getResponse(null)),
                ExponeaGson.instance
            ).fetchInAppMessages(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                CustomerIds(hashMapOf("user" to "test")),
                onSuccess = { _ -> it.fail("This should not happen") },
                onFailure = { _ -> it() }
            )
        }
    }

    @Test
    fun `should call onFailure when server returns error InApps`() {
        waitForIt {
            FetchManagerImpl(
                ExponeaMockService(false, getResponse("{}")),
                ExponeaGson.instance
            ).fetchInAppMessages(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                CustomerIds(hashMapOf("user" to "test")),
                onSuccess = { _ -> it.fail("This should not happen") },
                onFailure = { _ -> it() }
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onSuccess when server returns null data AppInbox`() {
        waitForIt {
            val emptyResponseInstance = ExponeaMockService(true, getResponse(
                "{\"success\":true,\"sync_token\":\"CqIBDA...dxWvPKg\"}"
            ))
            val fetchManagerImpl = FetchManagerImpl(emptyResponseInstance, ExponeaGson.instance)
            fetchManagerImpl.fetchAppInbox(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                CustomerIds(hashMapOf("user" to "test")),
                syncToken = "mock-sync-token",
                applicationId = "default-application",
                onSuccess = { _ -> it() }
            ) { _ -> it.fail("This should not happen") }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onSuccess when server returns empty data AppInbox`() {
        waitForIt {
            val emptyResponseInstance = ExponeaMockService(true, getResponse(
                "{\"success\":true,\"sync_token\":\"CqIBDA...dxWvPKg\", data:[]}"
            ))
            val fetchManagerImpl = FetchManagerImpl(emptyResponseInstance, ExponeaGson.instance)
            fetchManagerImpl.fetchAppInbox(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                CustomerIds(hashMapOf("user" to "test")),
                syncToken = "mock-sync-token",
                applicationId = "default-application",
                onSuccess = { _ -> it() }
            ) { _ -> it.fail("This should not happen") }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onFailure when server returns false state AppInbox`() {
        waitForIt {
            val emptyResponseInstance = ExponeaMockService(true, getResponse("{success:false}"))
            val fetchManagerImpl = FetchManagerImpl(emptyResponseInstance, ExponeaGson.instance)
            fetchManagerImpl.fetchAppInbox(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                CustomerIds(hashMapOf("user" to "test")),
                syncToken = "mock-sync-token",
                applicationId = "default-application",
                onSuccess = { _ -> it.fail("This should not happen") }
            ) { _ -> it() }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onFailure when server returns invalid json AppInbox`() {
        waitForIt {
            val emptyResponseInstance = ExponeaMockService(true, getResponse("{{{"))
            val fetchManagerImpl = FetchManagerImpl(emptyResponseInstance, ExponeaGson.instance)
            fetchManagerImpl.fetchAppInbox(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                CustomerIds(hashMapOf("user" to "test")),
                syncToken = "mock-sync-token",
                applicationId = "default-application",
                onSuccess = { _ -> it.fail("This should not happen") }
            ) { _ -> it() }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onFailure when server returns raw-empty json AppInbox`() {
        waitForIt {
            val emptyResponseInstance = ExponeaMockService(true, getResponse(""))
            val fetchManagerImpl = FetchManagerImpl(emptyResponseInstance, ExponeaGson.instance)
            fetchManagerImpl.fetchAppInbox(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                CustomerIds(hashMapOf("user" to "test")),
                syncToken = "mock-sync-token",
                applicationId = "default-application",
                onSuccess = { _ -> it.fail("This should not happen") }
            ) { _ -> it() }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onFailure when server returns null AppInbox`() {
        waitForIt {
            val emptyResponseInstance = ExponeaMockService(true, getResponse(null))
            val fetchManagerImpl = FetchManagerImpl(emptyResponseInstance, ExponeaGson.instance)
            fetchManagerImpl.fetchAppInbox(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                CustomerIds(hashMapOf("user" to "test")),
                syncToken = "mock-sync-token",
                applicationId = "default-application",
                onSuccess = { _ -> it.fail("This should not happen") }
            ) { _ -> it() }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onFailure when server returns error AppInbox`() {
        waitForIt {
            val emptyResponseInstance = ExponeaMockService(false, getResponse("{}"))
            val fetchManagerImpl = FetchManagerImpl(emptyResponseInstance, ExponeaGson.instance)
            fetchManagerImpl.fetchAppInbox(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                CustomerIds(hashMapOf("user" to "test")),
                syncToken = "mock-sync-token",
                applicationId = "default-application",
                onSuccess = { _ -> it.fail("This should not happen") }
            ) { error ->
                it.assertEquals(400, error.results.httpCode)
                it()
            }
        }
    }

    @Test
    fun `should call onSuccess when server returns valid non-empty data for recommendations`() {
        waitForIt {
            FetchManagerImpl(
                ExponeaMockService(true, getResponse(recommendationsResponse)),
                ExponeaGson.instance
            ).fetchRecommendation(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                customerIds = hashMapOf("cookie" to "mock-cookie"),
                options = CustomerRecommendationOptions(id = "mock-id", fillWithRandom = true),
                onSuccess = { result ->
                    it.assertEquals(2, result.results.size)
                    it.assertEquals("5dd6af3d147f518cb457c63c", result.results[0].recommendationId)
                    it()
                },
                onFailure = { _ -> it.fail("This should not happen") }
            )
        }
    }

    @Test
    fun `should call onFailure when server returns invalid json for recommendations`() {
        waitForIt {
            FetchManagerImpl(
                ExponeaMockService(true, getResponse("{{{{")),
                ExponeaGson.instance
            ).fetchRecommendation(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                customerIds = hashMapOf("cookie" to "mock-cookie"),
                options = CustomerRecommendationOptions(id = "mock-id", fillWithRandom = true),
                onSuccess = { _ -> it.fail("This should not happen") },
                onFailure = { _ -> it() }
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onFailure when server returns empty json for recommendations`() {
        waitForIt {
            FetchManagerImpl(
                ExponeaMockService(true, getResponse("{}")),
                ExponeaGson.instance
            ).fetchRecommendation(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                customerIds = hashMapOf("cookie" to "mock-cookie"),
                options = CustomerRecommendationOptions(id = "mock-id", fillWithRandom = true),
                onSuccess = { _ -> it.fail("This should not happen") },
                onFailure = { _ -> it() }
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onFailure when server returns false state for recommendations`() {
        waitForIt {
            FetchManagerImpl(
                ExponeaMockService(true, getResponse("{success: false, results:[]}")),
                ExponeaGson.instance
            ).fetchRecommendation(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                customerIds = hashMapOf("cookie" to "mock-cookie"),
                options = CustomerRecommendationOptions(id = "mock-id", fillWithRandom = true),
                onSuccess = { _ -> it.fail("This should not happen") },
                onFailure = { _ -> it() }
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onFailure when server returns empty data json for recommendations`() {
        waitForIt {
            FetchManagerImpl(
                ExponeaMockService(true, getResponse("{success: true, results:[]}")),
                ExponeaGson.instance
            ).fetchRecommendation(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                customerIds = hashMapOf("cookie" to "mock-cookie"),
                options = CustomerRecommendationOptions(id = "mock-id", fillWithRandom = true),
                onSuccess = { _ -> it.fail("This should not happen") },
                onFailure = { _ -> it() }
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onFailure when server returns raw-empty for recommendations`() {
        waitForIt {
            FetchManagerImpl(
                ExponeaMockService(true, getResponse("")),
                ExponeaGson.instance
            ).fetchRecommendation(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                customerIds = hashMapOf("cookie" to "mock-cookie"),
                options = CustomerRecommendationOptions(id = "mock-id", fillWithRandom = true),
                onSuccess = { _ -> it.fail("This should not happen") },
                onFailure = { _ -> it() }
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onFailure when server returns null for recommendations`() {
        waitForIt {
            FetchManagerImpl(
                ExponeaMockService(true, getResponse(null)),
                ExponeaGson.instance
            ).fetchRecommendation(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                customerIds = hashMapOf("cookie" to "mock-cookie"),
                options = CustomerRecommendationOptions(id = "mock-id", fillWithRandom = true),
                onSuccess = { _ -> it.fail("This should not happen") },
                onFailure = { _ -> it() }
            )
        }
    }

    @Test
    fun `should call onFailure when server returns error code for recommendations`() {
        waitForIt {
            FetchManagerImpl(
                ExponeaMockService(false, getResponse(recommendationsResponse)),
                ExponeaGson.instance
            ).fetchRecommendation(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                customerIds = hashMapOf("cookie" to "mock-cookie"),
                options = CustomerRecommendationOptions(id = "mock-id", fillWithRandom = true),
                onSuccess = { _ -> it.fail("This should not happen") },
                onFailure = { _ -> it() }
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onSuccess when server returns success state MarkAsRead AppInbox action`() {
        waitForIt {
            FetchManagerImpl(
                ExponeaMockService(true, getResponse("{success: true}")),
                ExponeaGson.instance
            ).markAppInboxAsRead(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                CustomerIds(hashMapOf("user" to "test")),
                "mock-sync-token",
                listOf("1"),
                onSuccess = { _ -> it() }
            ) { _ -> it.fail("This should not happen") }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onFailure when server returns failure state MarkAsRead AppInbox action`() {
        waitForIt {
            FetchManagerImpl(
                ExponeaMockService(true, getResponse("{success: false}")),
                ExponeaGson.instance
            ).markAppInboxAsRead(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                CustomerIds(hashMapOf("user" to "test")),
                "mock-sync-token",
                listOf("1"),
                onSuccess = { _ -> it.fail("This should not happen") }
            ) { _ -> it() }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onFailure when server returns invalid json MarkAsRead AppInbox action`() {
        waitForIt {
            FetchManagerImpl(
                ExponeaMockService(true, getResponse("{{{")),
                ExponeaGson.instance
            ).markAppInboxAsRead(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                CustomerIds(hashMapOf("user" to "test")),
                "mock-sync-token",
                listOf("1"),
                onSuccess = { _ -> it.fail("This should not happen") }
            ) { _ -> it() }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onFailure when server returns empty json MarkAsRead AppInbox action`() {
        waitForIt {
            FetchManagerImpl(
                ExponeaMockService(true, getResponse("{}")),
                ExponeaGson.instance
            ).markAppInboxAsRead(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                CustomerIds(hashMapOf("user" to "test")),
                "mock-sync-token",
                listOf("1"),
                onSuccess = { _ -> it.fail("This should not happen") }
            ) { _ -> it() }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onFailure when server returns raw-empty response MarkAsRead AppInbox action`() {
        waitForIt {
            FetchManagerImpl(
                ExponeaMockService(true, getResponse("")),
                ExponeaGson.instance
            ).markAppInboxAsRead(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                CustomerIds(hashMapOf("user" to "test")),
                "mock-sync-token",
                listOf("1"),
                onSuccess = { _ -> it.fail("This should not happen") }
            ) { _ -> it() }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onFailure when server returns null response MarkAsRead AppInbox action`() {
        waitForIt {
            FetchManagerImpl(
                ExponeaMockService(true, getResponse(null)),
                ExponeaGson.instance
            ).markAppInboxAsRead(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                CustomerIds(hashMapOf("user" to "test")),
                "mock-sync-token",
                listOf("1"),
                onSuccess = { _ -> it.fail("This should not happen") }
            ) { _ -> it() }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onSuccess when server returns null data Static-InAppContentBlock`() {
        waitForIt {
            val emptyResponseInstance = ExponeaMockService(true, getResponse(
                "{\"success\":true}"
            ))
            val fetchManagerImpl = FetchManagerImpl(emptyResponseInstance, ExponeaGson.instance)
            fetchManagerImpl.fetchStaticInAppContentBlocks(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                onSuccess = { _ -> it() },
                onFailure = { _ -> it.fail("This should not happen") }
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onSuccess when server returns empty data Static-InAppContentBlock`() {
        waitForIt {
            val emptyResponseInstance = ExponeaMockService(true, getResponse(
                "{\"success\":true, data:[]}"
            ))
            val fetchManagerImpl = FetchManagerImpl(emptyResponseInstance, ExponeaGson.instance)
            fetchManagerImpl.fetchStaticInAppContentBlocks(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                onSuccess = { _ -> it() },
                onFailure = { _ -> it.fail("This should not happen") }
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onFailure when server returns false state Static-InAppContentBlock`() {
        waitForIt {
            val emptyResponseInstance = ExponeaMockService(true, getResponse("{success:false}"))
            val fetchManagerImpl = FetchManagerImpl(emptyResponseInstance, ExponeaGson.instance)
            fetchManagerImpl.fetchStaticInAppContentBlocks(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                onSuccess = { _ -> it.fail("This should not happen") },
                onFailure = { _ -> it() }
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onFailure when server returns invalid json Static-InAppContentBlock`() {
        waitForIt {
            val emptyResponseInstance = ExponeaMockService(true, getResponse("{{{"))
            val fetchManagerImpl = FetchManagerImpl(emptyResponseInstance, ExponeaGson.instance)
            fetchManagerImpl.fetchStaticInAppContentBlocks(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                onSuccess = { _ -> it.fail("This should not happen") },
                onFailure = { _ -> it() }
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onFailure when server returns raw-empty json Static-InAppContentBlock`() {
        waitForIt {
            val emptyResponseInstance = ExponeaMockService(true, getResponse(""))
            val fetchManagerImpl = FetchManagerImpl(emptyResponseInstance, ExponeaGson.instance)
            fetchManagerImpl.fetchStaticInAppContentBlocks(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                onSuccess = { _ -> it.fail("This should not happen") },
                onFailure = { _ -> it() }
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onFailure when server returns null Static-InAppContentBlock`() {
        waitForIt {
            val emptyResponseInstance = ExponeaMockService(true, getResponse(null))
            val fetchManagerImpl = FetchManagerImpl(emptyResponseInstance, ExponeaGson.instance)
            fetchManagerImpl.fetchStaticInAppContentBlocks(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                onSuccess = { _ -> it.fail("This should not happen") },
                onFailure = { _ -> it() }
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onFailure when server returns error Static-InAppContentBlock`() {
        waitForIt {
            val emptyResponseInstance = ExponeaMockService(false, getResponse("{}"))
            val fetchManagerImpl = FetchManagerImpl(emptyResponseInstance, ExponeaGson.instance)
            fetchManagerImpl.fetchStaticInAppContentBlocks(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                onSuccess = { _ -> it.fail("This should not happen") },
                onFailure = { _ -> it() }
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onSuccess when server returns null data Personalized-InAppContentBlock`() {
        waitForIt {
            val emptyResponseInstance = ExponeaMockService(true, getResponse(
                "{\"success\":true}"
            ))
            val fetchManagerImpl = FetchManagerImpl(emptyResponseInstance, ExponeaGson.instance)
            fetchManagerImpl.fetchPersonalizedContentBlocks(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                customerIds = CustomerIds(hashMapOf("user" to "test")),
                contentBlockIds = listOf("1"),
                onSuccess = { _ -> it() },
                onFailure = { _ -> it.fail("This should not happen") }
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onSuccess when server returns empty data Personalized-InAppContentBlock`() {
        waitForIt {
            val emptyResponseInstance = ExponeaMockService(true, getResponse(
                "{\"success\":true, data:[]}"
            ))
            val fetchManagerImpl = FetchManagerImpl(emptyResponseInstance, ExponeaGson.instance)
            fetchManagerImpl.fetchPersonalizedContentBlocks(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                customerIds = CustomerIds(hashMapOf("user" to "test")),
                contentBlockIds = listOf("1"),
                onSuccess = { _ -> it() },
                onFailure = { _ -> it.fail("This should not happen") }
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onFailure when server returns false state Personalized-InAppContentBlock`() {
        waitForIt {
            val emptyResponseInstance = ExponeaMockService(true, getResponse("{success:false}"))
            val fetchManagerImpl = FetchManagerImpl(emptyResponseInstance, ExponeaGson.instance)
            fetchManagerImpl.fetchPersonalizedContentBlocks(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                customerIds = CustomerIds(hashMapOf("user" to "test")),
                contentBlockIds = listOf("1"),
                onSuccess = { _ -> it.fail("This should not happen") },
                onFailure = { _ -> it() }
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onFailure when server returns invalid json Personalized-InAppContentBlock`() {
        waitForIt {
            val emptyResponseInstance = ExponeaMockService(true, getResponse("{{{"))
            val fetchManagerImpl = FetchManagerImpl(emptyResponseInstance, ExponeaGson.instance)
            fetchManagerImpl.fetchPersonalizedContentBlocks(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                customerIds = CustomerIds(hashMapOf("user" to "test")),
                contentBlockIds = listOf("1"),
                onSuccess = { _ -> it.fail("This should not happen") },
                onFailure = { _ -> it() }
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onFailure when server returns raw-empty json Personalized-InAppContentBlock`() {
        waitForIt {
            val emptyResponseInstance = ExponeaMockService(true, getResponse(""))
            val fetchManagerImpl = FetchManagerImpl(emptyResponseInstance, ExponeaGson.instance)
            fetchManagerImpl.fetchPersonalizedContentBlocks(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                customerIds = CustomerIds(hashMapOf("user" to "test")),
                contentBlockIds = listOf("1"),
                onSuccess = { _ -> it.fail("This should not happen") },
                onFailure = { _ -> it() }
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onFailure when server returns null Personalized-InAppContentBlock`() {
        waitForIt {
            val emptyResponseInstance = ExponeaMockService(true, getResponse(null))
            val fetchManagerImpl = FetchManagerImpl(emptyResponseInstance, ExponeaGson.instance)
            fetchManagerImpl.fetchPersonalizedContentBlocks(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                customerIds = CustomerIds(hashMapOf("user" to "test")),
                contentBlockIds = listOf("1"),
                onSuccess = { _ -> it.fail("This should not happen") },
                onFailure = { _ -> it() }
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onFailure when server returns error Personalized-InAppContentBlock`() {
        waitForIt {
            val emptyResponseInstance = ExponeaMockService(false, getResponse("{}"))
            val fetchManagerImpl = FetchManagerImpl(emptyResponseInstance, ExponeaGson.instance)
            fetchManagerImpl.fetchPersonalizedContentBlocks(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                customerIds = CustomerIds(hashMapOf("user" to "test")),
                contentBlockIds = listOf("1"),
                onSuccess = { _ -> it.fail("This should not happen") },
                onFailure = { _ -> it() }
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onSuccess with empty data for empty message IDs request Personalized-InAppContentBlock`() {
        waitForIt {
            val emptyResponseInstance = ExponeaMockService(true, getResponse(
                "{\"success\":true, data:[]}"
            ))
            val fetchManagerImpl = FetchManagerImpl(emptyResponseInstance, ExponeaGson.instance)
            fetchManagerImpl.fetchPersonalizedContentBlocks(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                customerIds = CustomerIds(hashMapOf("user" to "test")),
                contentBlockIds = emptyList(),
                onSuccess = { _ -> it() },
                onFailure = { _ -> it.fail("This should not happen") }
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onSuccess when server returns null data for Segments`() {
        waitForIt {
            val emptyResponseInstance = ExponeaMockService(true, getResponse(
                "{}"
            ))
            val fetchManagerImpl = FetchManagerImpl(emptyResponseInstance, ExponeaGson.instance)
            fetchManagerImpl.fetchSegments(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                CustomerIds(hashMapOf("user" to "test")).apply {
                    cookie = "mock-cookie"
                },
                onSuccess = { _ -> it() },
                onFailure = { _ -> it.fail("This should not happen") }
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onSuccess when server returns empty data for Segments`() {
        waitForIt {
            val emptyResponseInstance = ExponeaMockService(true, getResponse(
                "{\"discovery\":[]}"
            ))
            val fetchManagerImpl = FetchManagerImpl(emptyResponseInstance, ExponeaGson.instance)
            fetchManagerImpl.fetchSegments(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                CustomerIds(hashMapOf("user" to "test")).apply {
                    cookie = "mock-cookie"
                },
                onSuccess = { _ -> it() },
                onFailure = { _ -> it.fail("This should not happen") }
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onSuccess when server returns some data for Segments`() {
        var parsedSegmentations = SegmentationCategories()
        waitForIt {
            val emptyResponseInstance = ExponeaMockService(true, getResponse(SegmentTest.SEGMENTATIONS_JSON))
            val fetchManagerImpl = FetchManagerImpl(emptyResponseInstance, ExponeaGson.instance)
            fetchManagerImpl.fetchSegments(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                CustomerIds(hashMapOf("user" to "test")).apply {
                    cookie = "mock-cookie"
                },
                onSuccess = { response ->
                    parsedSegmentations = response.results
                    it()
                },
                onFailure = { response -> it.fail("This should not happen: ${response.results.message}") }
            )
        }
        assertTrue(parsedSegmentations.isNotEmpty())
        assertEquals(3, parsedSegmentations.size)
        val discoverySegments = parsedSegmentations["discovery"]
        assertNotNull(discoverySegments)
        assertEquals(2, discoverySegments.size)
        assertEquals("val1", discoverySegments[0]["prop1"])
        assertEquals("2", discoverySegments[0]["prop2"])
        assertEquals("true", discoverySegments[0]["prop3"])
        assertEquals("valA", discoverySegments[1]["prop1"])
        assertEquals("two", discoverySegments[1]["prop2"])
        assertEquals("false", discoverySegments[1]["prop3"])
        val contentSegments = parsedSegmentations["content"]
        assertNotNull(contentSegments)
        assertEquals(2, contentSegments.size)
        assertEquals("val1", contentSegments[0]["cont1"])
        assertEquals("2", contentSegments[0]["cont2"])
        assertEquals("true", contentSegments[0]["cont3"])
        assertEquals("valA", contentSegments[1]["cont1"])
        assertEquals("two", contentSegments[1]["cont2"])
        assertEquals("false", contentSegments[1]["cont3"])
        val merchandisingSegments = parsedSegmentations["merchandising"]
        assertNotNull(merchandisingSegments)
        assertEquals(2, merchandisingSegments.size)
        assertEquals("val1", merchandisingSegments[0]["merch1"])
        assertEquals("2", merchandisingSegments[0]["merch2"])
        assertEquals("true", merchandisingSegments[0]["merch3"])
        assertEquals("valA", merchandisingSegments[1]["merch1"])
        assertEquals("two", merchandisingSegments[1]["merch2"])
        assertEquals("false", merchandisingSegments[1]["merch3"])
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onFailure when server returns false state for Segments`() {
        waitForIt {
            val emptyResponseInstance = ExponeaMockService(false, getResponse(null))
            val fetchManagerImpl = FetchManagerImpl(emptyResponseInstance, ExponeaGson.instance)
            fetchManagerImpl.fetchSegments(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                CustomerIds(hashMapOf("user" to "test")).apply {
                    cookie = "mock-cookie"
                },
                onSuccess = { _ -> it.fail("This should not happen") },
                onFailure = { _ -> it() }
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onFailure when server returns invalid json for Segments`() {
        waitForIt {
            val emptyResponseInstance = ExponeaMockService(true, getResponse("{{{"))
            val fetchManagerImpl = FetchManagerImpl(emptyResponseInstance, ExponeaGson.instance)
            fetchManagerImpl.fetchSegments(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                CustomerIds(hashMapOf("user" to "test")).apply {
                    cookie = "mock-cookie"
                },
                onSuccess = { _ -> it.fail("This should not happen") },
                onFailure = { _ -> it() }
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onFailure when server returns raw-empty json for Segments`() {
        waitForIt {
            val emptyResponseInstance = ExponeaMockService(true, getResponse(""))
            val fetchManagerImpl = FetchManagerImpl(emptyResponseInstance, ExponeaGson.instance)
            fetchManagerImpl.fetchSegments(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                CustomerIds(hashMapOf("user" to "test")).apply {
                    cookie = "mock-cookie"
                },
                onSuccess = { _ -> it.fail("This should not happen") },
                onFailure = { _ -> it() }
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onFailure when server returns null for Segments`() {
        waitForIt {
            val emptyResponseInstance = ExponeaMockService(true, getResponse(null))
            val fetchManagerImpl = FetchManagerImpl(emptyResponseInstance, ExponeaGson.instance)
            fetchManagerImpl.fetchSegments(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                CustomerIds(hashMapOf("user" to "test")).apply {
                    cookie = "mock-cookie"
                },
                onSuccess = { _ -> it.fail("This should not happen") },
                onFailure = { _ -> it() }
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onFailure when server returns error for Segments`() {
        waitForIt {
            val emptyResponseInstance = ExponeaMockService(false, getResponse("{}"))
            val fetchManagerImpl = FetchManagerImpl(emptyResponseInstance, ExponeaGson.instance)
            fetchManagerImpl.fetchSegments(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                CustomerIds(hashMapOf("user" to "test")).apply {
                    cookie = "mock-cookie"
                },
                onSuccess = { _ -> it.fail("This should not happen") },
                onFailure = { _ -> it() }
            )
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should call onFailure for customerIds without cookie`() {
        val invalidCustomerIds = CustomerIds().apply {
            externalIds = hashMapOf("registered" to "test")
        }
        waitForIt {
            FetchManagerImpl(
                ExponeaMockService(true, getResponse("{success: true, results:[]}")),
                ExponeaGson.instance
            ).fetchSegments(
                ProjectConfig("mock-base-url.com", "mock-project-token", "mock-auth"),
                invalidCustomerIds,
                onSuccess = { _ -> it.fail("This should not happen") },
                onFailure = { _ -> it() }
            )
        }
    }

    private fun dispatch(handler: (RecordedRequest) -> MockResponse) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = handler(request)
        }
    }

    private fun isBundleRequest(request: RecordedRequest) = request.path?.contains("/wxstatic/") == true

    private val bundleBody = """{"success":true,"data":[],"in_app_messages":[{
        "id":"m1","name":"Catalog","frequency":"always","date_filter":{"enabled":false},
        "trigger":{"event_type":"session_start","filter":[]}
    }]}"""

    private val fullFetchBody = """{"success":true,"data":[{
        "id":"full","name":"Full","frequency":"always","date_filter":{"enabled":false},
        "message_type":"modal","variant_id":1,"variant_name":"Variant A","payload":{"title":"Hello"}
    }]}"""

    private fun createFetchManager() = FetchManagerImpl(
        ExponeaServiceImpl(ExponeaGson.instance, OkHttpTestNetworkHandler()),
        ExponeaGson.instance
    )

    private fun projectConfig(token: String = "mock-project-token") =
        ProjectConfig(server.url("/").toString(), token, "mock-auth")

    /**
     * Serves a mobile bundle without the in-app message catalog (older server), so in-app
     * fetches fall back to the full fetch, which is answered by [inAppResponses] in order.
     */
    private fun dispatchLegacyBundle(vararg inAppResponses: MockResponse) {
        val queue = ArrayDeque(inAppResponses.toList())
        dispatch { request ->
            if (isBundleRequest(request)) {
                MockResponse().setResponseCode(200).setBody("{\"success\":true,\"in_app_content_blocks\":[]}")
            } else {
                synchronized(queue) { queue.removeFirstOrNull() } ?: MockResponse().setResponseCode(500)
            }
        }
    }

    private fun takeInAppRequests(): List<RecordedRequest> =
        (0 until server.requestCount)
            .mapNotNull { server.takeRequest(1, TimeUnit.SECONDS) }
            .filter { it.method == "POST" }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should send etag and invoke onNotModified for in-app messages 304 revalidation`() {
        val etag = "\"inapp-etag\""
        dispatchLegacyBundle(
            MockResponse()
                .setResponseCode(200)
                .setHeader("ETag", etag)
                .setBody("{\"success\":true,\"results\":[]}"),
            MockResponse()
                .setResponseCode(304)
                .setHeader("ETag", etag)
        )
        val fetchManagerImpl = createFetchManager()
        val projectConfig = projectConfig()
        val customerIds = CustomerIds(hashMapOf("registered" to "test")).apply {
            cookie = "cookie-1"
        }
        var storedEtag: String? = null
        var notModifiedFired = false
        waitForIt { done ->
            fetchManagerImpl.fetchInAppMessages(
                integrationConfig = projectConfig,
                customerIds = customerIds,
                etag = null,
                onNotModified = null,
                onEtagHeader = { storedEtag = it },
                onSuccess = {
                    fetchManagerImpl.fetchInAppMessages(
                        integrationConfig = projectConfig,
                        customerIds = customerIds,
                        etag = storedEtag,
                        onNotModified = {
                            notModifiedFired = true
                            done()
                        },
                        onEtagHeader = { storedEtag = it },
                        onSuccess = { _ -> done.fail("Should have fired onNotModified") },
                        onFailure = { _ -> done.fail("This should not happen") }
                    )
                },
                onFailure = { _ -> done.fail("This should not happen") }
            )
        }
        val requests = takeInAppRequests()
        assertEquals(2, requests.size)
        val firstRequest = requests[0]
        val secondRequest = requests[1]
        assertNotNull(firstRequest)
        assertNotNull(secondRequest)
        assertNull(firstRequest.getHeader("If-None-Match"))
        assertEquals(etag, secondRequest.getHeader("If-None-Match"))
        assertEquals(etag, storedEtag)
        assertTrue(notModifiedFired)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should send etag and invoke onNotModified for personalized content 304 revalidation`() {
        val etag = "\"personalized-etag\""
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("ETag", etag)
                .setBody("{\"success\":true,\"results\":[]}")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(304)
        )
        val fetchManagerImpl = createFetchManager()
        val projectConfig = projectConfig()
        val customerIds = CustomerIds(hashMapOf("registered" to "test")).apply {
            cookie = "cookie-1"
        }
        val requestedBlockIds = listOf("block-a", "block-b")
        var storedEtag: String? = null
        var notModifiedFired = false
        waitForIt { done ->
            fetchManagerImpl.fetchPersonalizedContentBlocks(
                integrationConfig = projectConfig,
                customerIds = customerIds,
                contentBlockIds = requestedBlockIds,
                etag = null,
                onEtagHeader = { storedEtag = it },
                onSuccess = {
                    fetchManagerImpl.fetchPersonalizedContentBlocks(
                        integrationConfig = projectConfig,
                        customerIds = customerIds,
                        contentBlockIds = requestedBlockIds,
                        etag = storedEtag,
                        onNotModified = {
                            notModifiedFired = true
                            done()
                        },
                        onSuccess = { _ -> done.fail("Should have fired onNotModified") },
                        onFailure = { _ -> done.fail("This should not happen") }
                    )
                },
                onFailure = { _ -> done.fail("This should not happen") }
            )
        }
        assertEquals(2, server.requestCount)
        val firstRequest = server.takeRequest(1, TimeUnit.SECONDS)
        val secondRequest = server.takeRequest(1, TimeUnit.SECONDS)
        assertNotNull(firstRequest)
        assertNotNull(secondRequest)
        assertNull(firstRequest.getHeader("If-None-Match"))
        assertEquals(etag, secondRequest.getHeader("If-None-Match"))
        assertEquals(etag, storedEtag)
        assertTrue(notModifiedFired)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should not send If-None-Match when caller passes no etag`() {
        val etag = "\"inapp-etag\""
        dispatchLegacyBundle(
            MockResponse()
                .setResponseCode(200)
                .setHeader("ETag", etag)
                .setBody("{\"success\":true,\"results\":[]}"),
            MockResponse()
                .setResponseCode(200)
                .setHeader("ETag", etag)
                .setBody("{\"success\":true,\"results\":[]}")
        )
        val fetchManagerImpl = createFetchManager()
        val projectConfig = projectConfig()
        val customerIds = CustomerIds(hashMapOf("registered" to "test")).apply {
            cookie = "cookie-1"
        }
        waitForIt { done ->
            fetchManagerImpl.fetchInAppMessages(
                integrationConfig = projectConfig,
                customerIds = customerIds,
                etag = null,
                onNotModified = null,
                onEtagHeader = { },
                onSuccess = {
                    fetchManagerImpl.fetchInAppMessages(
                        integrationConfig = projectConfig,
                        customerIds = customerIds,
                        etag = null,
                        onNotModified = null,
                        onEtagHeader = { },
                        onSuccess = { done() },
                        onFailure = { _ -> done.fail("This should not happen") }
                    )
                },
                onFailure = { _ -> done.fail("This should not happen") }
            )
        }
        val requests = takeInAppRequests()
        assertEquals(2, requests.size)
        val firstRequest = requests[0]
        val secondRequest = requests[1]
        assertNull(firstRequest?.getHeader("If-None-Match"))
        assertNull(secondRequest?.getHeader("If-None-Match"))
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should report missing etag header on successful in-app messages fetch`() {
        dispatchLegacyBundle(
            MockResponse()
                .setResponseCode(200)
                .setBody("{\"success\":true,\"results\":[]}"),
            MockResponse()
                .setResponseCode(200)
                .setBody("{\"success\":true,\"results\":[]}")
        )
        val fetchManagerImpl = createFetchManager()
        val projectConfig = projectConfig()
        val customerIds = CustomerIds(hashMapOf("registered" to "test")).apply {
            cookie = "cookie-1"
        }
        var storedEtag: String? = "\"old-etag\""
        waitForIt { done ->
            fetchManagerImpl.fetchInAppMessages(
                integrationConfig = projectConfig,
                customerIds = customerIds,
                etag = null,
                onNotModified = null,
                onEtagHeader = { storedEtag = it },
                onSuccess = {
                    fetchManagerImpl.fetchInAppMessages(
                        integrationConfig = projectConfig,
                        customerIds = customerIds,
                        etag = storedEtag,
                        onNotModified = null,
                        onEtagHeader = { storedEtag = it },
                        onSuccess = { done() },
                        onFailure = { _ -> done.fail("This should not happen") }
                    )
                },
                onFailure = { _ -> done.fail("This should not happen") }
            )
        }
        val requests = takeInAppRequests()
        assertEquals(2, requests.size)
        val firstRequest = requests[0]
        val secondRequest = requests[1]
        assertNull(firstRequest?.getHeader("If-None-Match"))
        assertNull(secondRequest?.getHeader("If-None-Match"))
        assertNull(storedEtag)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should update stored etag when server returns new ETag on 200`() {
        val firstEtag = "\"etag-v1\""
        val secondEtag = "\"etag-v2\""
        dispatchLegacyBundle(
            MockResponse()
                .setResponseCode(200)
                .setHeader("ETag", firstEtag)
                .setBody("{\"success\":true,\"results\":[]}"),
            MockResponse()
                .setResponseCode(200)
                .setHeader("ETag", secondEtag)
                .setBody("{\"success\":true,\"results\":[]}"),
            MockResponse()
                .setResponseCode(304)
                .setHeader("ETag", secondEtag)
        )
        val fetchManagerImpl = createFetchManager()
        val projectConfig = projectConfig()
        val customerIds = CustomerIds(hashMapOf("registered" to "test")).apply {
            cookie = "cookie-1"
        }
        var storedEtag: String? = null
        var notModifiedFired = false
        waitForIt { done ->
            fetchManagerImpl.fetchInAppMessages(
                integrationConfig = projectConfig,
                customerIds = customerIds,
                etag = storedEtag,
                onNotModified = null,
                onEtagHeader = { storedEtag = it },
                onSuccess = {
                    fetchManagerImpl.fetchInAppMessages(
                        integrationConfig = projectConfig,
                        customerIds = customerIds,
                        etag = storedEtag,
                        onNotModified = null,
                        onEtagHeader = { storedEtag = it },
                        onSuccess = {
                            fetchManagerImpl.fetchInAppMessages(
                                integrationConfig = projectConfig,
                                customerIds = customerIds,
                                etag = storedEtag,
                                onNotModified = {
                                    notModifiedFired = true
                                    done()
                                },
                                onEtagHeader = { storedEtag = it },
                                onSuccess = { _ -> done.fail("Should have fired onNotModified") },
                                onFailure = { _ -> done.fail("This should not happen") }
                            )
                        },
                        onFailure = { _ -> done.fail("This should not happen") }
                    )
                },
                onFailure = { _ -> done.fail("This should not happen") }
            )
        }
        val requests = takeInAppRequests()
        assertEquals(3, requests.size)
        val firstRequest = requests[0]
        val secondRequest = requests[1]
        val thirdRequest = requests[2]
        assertNull(firstRequest?.getHeader("If-None-Match"))
        assertEquals(firstEtag, secondRequest?.getHeader("If-None-Match"))
        assertEquals(secondEtag, thirdRequest?.getHeader("If-None-Match"))
        assertEquals(secondEtag, storedEtag)
        assertTrue(notModifiedFired)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should share one bundle request between catalog and content blocks`() {
        dispatch { MockResponse().setResponseCode(200).setBodyDelay(200, TimeUnit.MILLISECONDS).setBody(bundleBody) }
        val fetchManager = createFetchManager()
        val latch = CountDownLatch(3)
        var messages: List<InAppMessage>? = null
        var blocksLoaded = 0
        fetchManager.fetchInAppMessages(
            projectConfig(),
            CustomerIds(hashMapOf("registered" to "test")),
            onSuccess = {
                messages = it.results
                latch.countDown()
            },
            onFailure = { latch.countDown() }
        )
        repeat(2) {
            fetchManager.fetchStaticInAppContentBlocks(
                projectConfig(),
                onSuccess = {
                    synchronized(this) { blocksLoaded++ }
                    latch.countDown()
                },
                onFailure = { latch.countDown() }
            )
        }
        assertThat(latch.await(5, TimeUnit.SECONDS), equalTo(true))
        assertThat(server.requestCount, equalTo(1))
        assertThat(messages?.single()?.id, equalTo("m1"))
        assertThat(blocksLoaded, equalTo(2))
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should fetch in-app message catalog from mobile bundle`() {
        dispatch {
            MockResponse().setResponseCode(200).setBody(
                """{"success":true,"in_app_content_blocks":[],"in_app_messages":[{
                    "id":"m1","name":"Catalog","frequency":"always","load_priority":1,"load_delay":100,
                    "date_filter":{"enabled":false},"trigger":{"event_type":"session_start","filter":[]}
                }]}"""
            )
        }
        val fetchManagerImpl = createFetchManager()
        val projectConfig = projectConfig()
        var messages: List<InAppMessage>? = null
        waitForIt { done ->
            fetchManagerImpl.fetchInAppMessages(
                projectConfig,
                CustomerIds(hashMapOf("registered" to "test")),
                onSuccess = {
                    messages = it.results
                    done()
                },
                onFailure = { _ -> done.fail("This should not happen") }
            )
        }
        assertEquals(1, server.requestCount)
        val request = server.takeRequest(1, TimeUnit.SECONDS)
        assertEquals("GET", request?.method)
        assertTrue(
            request?.path?.endsWith("/wxstatic/projects/mock-project-token/bundle-android.json?compatibility=3") == true
        )
        val message = messages?.single()
        assertNotNull(message)
        assertEquals("m1", message.id)
        assertEquals(1, message.priority)
        assertEquals(100L, message.delay)
        assertEquals("session_start", message.trigger?.eventType)
        assertTrue(!message.hasPayload())
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should fetch in-app message payload by message id`() {
        dispatch {
            MockResponse().setResponseCode(200).setBody(
                """{"success":true,"data":[{
                    "id":"m1","name":"Catalog","frequency":"always","date_filter":{"enabled":false},
                    "message_type":"modal","variant_id":2,"variant_name":"Variant B","payload":{"title":"Hello"}
                }]}"""
            )
        }
        val fetchManagerImpl = createFetchManager()
        val projectConfig = projectConfig()
        var message: InAppMessage? = null
        waitForIt { done ->
            fetchManagerImpl.fetchInAppMessagePayload(
                projectConfig,
                CustomerIds(hashMapOf("registered" to "test")),
                "m1",
                onSuccess = {
                    message = it.results
                    done()
                },
                onFailure = { _ -> done.fail("This should not happen") }
            )
        }
        val request = server.takeRequest(1, TimeUnit.SECONDS)
        assertEquals("POST", request?.method)
        assertTrue(request?.path?.endsWith("/webxp/s/mock-project-token/inappmessages?compatibility=3") == true)
        // The server evaluates the customer filter and picks the A/B variant from customer_ids,
        // device selects the platform content
        val body = request?.body?.readUtf8().orEmpty()
        assertThat(body, containsString("\"message_ids\":[\"m1\"]"))
        assertThat(body, containsString("\"customer_ids\":{\"registered\":\"test\"}"))
        assertThat(body, containsString("\"device\":\"android\""))
        assertEquals(2, message?.variantId)
        assertEquals("Hello", message?.payload?.title)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should report no payload when customer is not eligible for in-app message`() {
        dispatch { MockResponse().setResponseCode(200).setBody("""{"success":true,"data":[]}""") }
        val fetchManagerImpl = createFetchManager()
        val projectConfig = projectConfig()
        var success = false
        var message: InAppMessage? = null
        waitForIt { done ->
            fetchManagerImpl.fetchInAppMessagePayload(
                projectConfig,
                CustomerIds(hashMapOf("registered" to "test")),
                "m1",
                onSuccess = {
                    success = it.success == true
                    message = it.results
                    done()
                },
                onFailure = { _ -> done.fail("This should not happen") }
            )
        }
        assertTrue(success)
        assertNull(message)
    }

    private fun fetchInAppMessagesSync(
        fetchManager: FetchManagerImpl,
        useCatalog: Boolean = true,
        onEtagHeader: ((String?) -> Unit)? = null
    ): com.exponea.sdk.models.Result<*> {
        var result: com.exponea.sdk.models.Result<*>? = null
        waitForIt { done ->
            fetchManager.fetchInAppMessages(
                integrationConfig = projectConfig(),
                customerIds = CustomerIds(hashMapOf("registered" to "test")),
                etag = null,
                onNotModified = null,
                onEtagHeader = onEtagHeader,
                onSuccess = {
                    result = it
                    done()
                },
                onFailure = {
                    result = it
                    done()
                },
                useCatalog = useCatalog
            )
        }
        return result!!
    }

    private fun fetchPayloadSync(messageId: String = "m1"): com.exponea.sdk.models.Result<*> {
        var result: com.exponea.sdk.models.Result<*>? = null
        waitForIt { done ->
            createFetchManager().fetchInAppMessagePayload(
                projectConfig(),
                CustomerIds(hashMapOf("registered" to "test")),
                messageId,
                onSuccess = {
                    result = it
                    done()
                },
                onFailure = {
                    result = it
                    done()
                }
            )
        }
        return result!!
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should fall back to full fetch when bundle is unreachable`() {
        dispatch { request ->
            if (isBundleRequest(request)) {
                MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
            } else {
                MockResponse().setResponseCode(200).setBody(fullFetchBody)
            }
        }
        val result = fetchInAppMessagesSync(createFetchManager())
        assertThat(result.success, equalTo(true))
        assertThat((result.results as List<*>).map { (it as InAppMessage).id }, equalTo(listOf("full")))
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should fall back to full fetch for unusable bundle`() {
        val bundleResponses = listOf(
            MockResponse().setResponseCode(200).setBody("""{"success":false,"in_app_messages":[]}"""),
            MockResponse().setResponseCode(404),
            MockResponse().setResponseCode(500),
            MockResponse().setResponseCode(200).setBody("not a json")
        )
        bundleResponses.forEach { bundleResponse ->
            dispatch { request ->
                if (isBundleRequest(request)) {
                    bundleResponse
                } else {
                    MockResponse().setResponseCode(200).setBody(fullFetchBody)
                }
            }
            val result = fetchInAppMessagesSync(createFetchManager())
            assertThat("Bundle response $bundleResponse", result.success, equalTo(true))
            assertThat((result.results as List<*>).map { (it as InAppMessage).id }, equalTo(listOf("full")))
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should clear customer etag when catalog is loaded`() {
        dispatch { MockResponse().setResponseCode(200).setBody(bundleBody) }
        val etags = mutableListOf<String?>()
        val result = fetchInAppMessagesSync(createFetchManager(), onEtagHeader = { etags.add(it) })
        assertThat(result.success, equalTo(true))
        assertThat(etags, equalTo(listOf<String?>(null)))
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should not load bundle when catalog is disabled`() {
        dispatch { request ->
            if (isBundleRequest(request)) {
                MockResponse().setResponseCode(200).setBody(bundleBody)
            } else {
                MockResponse().setResponseCode(200).setBody(fullFetchBody)
            }
        }
        val result = fetchInAppMessagesSync(createFetchManager(), useCatalog = false)
        assertThat((result.results as List<*>).map { (it as InAppMessage).id }, equalTo(listOf("full")))
        assertThat(server.requestCount, equalTo(1))
        assertThat(server.takeRequest(1, TimeUnit.SECONDS)?.method, equalTo("POST"))
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should report failure for payload http error`() {
        listOf(400, 404, 500, 503).forEach { code ->
            dispatch { MockResponse().setResponseCode(code).setBody("""{"error":"failure"}""") }
            val result = fetchPayloadSync()
            assertThat("HTTP $code", result.success, equalTo(false))
            assertThat("HTTP $code", result.results, instanceOf(FetchError::class.java))
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should report no payload when response contains another message`() {
        dispatch { MockResponse().setResponseCode(200).setBody(fullFetchBody) }
        val result = fetchPayloadSync("m1")
        assertThat(result.success, equalTo(true))
        assertThat(result.results, nullValue())
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should report failure when payload request fails`() {
        dispatch { MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) }
        val result = fetchPayloadSync()
        assertThat(result.success, equalTo(false))
        assertThat(result.results, instanceOf(FetchError::class.java))
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should report failure when payload response body is cut off`() {
        // OkHttp does not call onFailure for an exception thrown while onResponse reads the body
        dispatch { MockResponse().setBody(fullFetchBody).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY) }
        val result = fetchPayloadSync("full")
        assertThat(result.success, equalTo(false))
        assertThat(result.results, instanceOf(FetchError::class.java))
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should report failure when full fetch response body is cut off`() {
        dispatch { MockResponse().setBody(fullFetchBody).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY) }
        val result = fetchInAppMessagesSync(createFetchManager(), useCatalog = false)
        assertThat(result.success, equalTo(false))
        assertThat(result.results, instanceOf(FetchError::class.java))
    }

    @Test
    fun `should report failure when payload request cannot be started`() {
        val failures = mutableListOf<com.exponea.sdk.models.Result<FetchError>>()
        createFailingToStartFetchManager().fetchInAppMessagePayload(
            projectConfig(),
            CustomerIds(hashMapOf("registered" to "test")),
            "m1",
            onSuccess = { throw AssertionError("Unexpected success") },
            onFailure = { failures.add(it) }
        )
        assertThat(failures.size, equalTo(1))
        assertThat(failures.single().success, equalTo(false))
    }

    @Test
    fun `should report failure when full fetch request cannot be started`() {
        val failures = mutableListOf<com.exponea.sdk.models.Result<FetchError>>()
        createFailingToStartFetchManager().fetchInAppMessages(
            integrationConfig = projectConfig(),
            customerIds = CustomerIds(hashMapOf("registered" to "test")),
            etag = null,
            onNotModified = null,
            onEtagHeader = null,
            onSuccess = { throw AssertionError("Unexpected success") },
            onFailure = { failures.add(it) },
            useCatalog = false
        )
        assertThat(failures.size, equalTo(1))
        assertThat(failures.single().success, equalTo(false))
    }

    /** Fetch manager whose in-app requests throw before they are enqueued. */
    private fun createFailingToStartFetchManager(): FetchManagerImpl {
        val api = mockk<ExponeaService>()
        every {
            api.postFetchInAppMessages(any<ProjectConfig>(), any(), any(), any())
        } throws IllegalStateException("no client")
        return FetchManagerImpl(api, ExponeaGson.instance)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should not send message_ids on full fetch fallback`() {
        // The server filters by message_ids, so the fallback must ask for all messages: the key has to be
        // absent, an empty list would return no messages at all
        dispatch { request ->
            if (isBundleRequest(request)) {
                MockResponse().setResponseCode(404)
            } else {
                MockResponse().setResponseCode(200).setBody(fullFetchBody)
            }
        }
        val result = fetchInAppMessagesSync(createFetchManager())
        assertThat(result.success, equalTo(true))
        val fullFetch = takeInAppRequests().single()
        assertThat(fullFetch.body.readUtf8(), not(containsString("message_ids")))
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    @LooperMode(LooperMode.Mode.LEGACY)
    fun `should report failure for malformed payload response`() {
        // A success without payload marks the message ineligible until the next catalog reload, a failure
        // is retried on the next show. A non-JSON body (captive portal, CDN error page) must be a failure
        dispatch { MockResponse().setResponseCode(200).setBody("not a json") }
        val result = fetchPayloadSync()
        assertThat(result.success, equalTo(false))
        assertThat(result.results, instanceOf(FetchError::class.java))
    }
}
