package com.exponea.sdk.manager

import androidx.annotation.WorkerThread
import com.exponea.sdk.models.Consent
import com.exponea.sdk.models.CustomerIds
import com.exponea.sdk.models.CustomerRecommendation
import com.exponea.sdk.models.CustomerRecommendationOptions
import com.exponea.sdk.models.CustomerRecommendationRequest
import com.exponea.sdk.models.CustomerRecommendationResponse
import com.exponea.sdk.models.FetchError
import com.exponea.sdk.models.InAppContentBlock
import com.exponea.sdk.models.InAppContentBlockPersonalizedData
import com.exponea.sdk.models.InAppMessage
import com.exponea.sdk.models.IntegrationConfig
import com.exponea.sdk.models.MessageItem
import com.exponea.sdk.models.MobileBundle
import com.exponea.sdk.models.ProjectConfig
import com.exponea.sdk.models.RecommendationsRequest
import com.exponea.sdk.models.RecommendationsResponse
import com.exponea.sdk.models.Result
import com.exponea.sdk.models.Segment
import com.exponea.sdk.models.SegmentationCategories
import com.exponea.sdk.models.StreamConfig
import com.exponea.sdk.network.ExponeaService
import com.exponea.sdk.util.Logger
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.io.IOException
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response

private const val HEADER_ETAG = "ETag"

internal class FetchManagerImpl(
    private val api: ExponeaService,
    private val gson: Gson,
    private val bundleLoader: MobileBundleLoader = MobileBundleLoaderImpl(api, gson)
) : FetchManager {

    /**
     * Creates Callback to read HTTP response body and parses it into standardised {com.exponea.sdk.models.Result}
     */
    private fun <T> getStandardFetchCallback(
        resultType: TypeToken<Result<T>>,
        onSuccess: (Result<T>) -> Unit,
        onFailure: (Result<FetchError>) -> Unit
    ): Callback {
        return object : Callback {
            @Suppress("UNCHECKED_CAST")
            override fun onResponse(call: Call, response: Response) {
                val result = parseStandardResult(response, resultType)
                if (result.success == true) {
                    onSuccess(result as Result<T>)
                } else {
                    onFailure(result as Result<FetchError>)
                }
            }

            override fun onFailure(call: Call, e: IOException) {
                onFailure(parseErrorResult(e))
            }
        }
    }

    /**
     * Creates Callback to read HTTP response body and parses it into non-standardised structure of T.
     * Data are transformed to {com.exponea.sdk.models.Result} with success or error status info.
     */
    private fun <T> getFetchRawCallback(
        resultType: TypeToken<T>,
        onSuccess: (Result<T>) -> Unit,
        onFailure: (Result<FetchError>) -> Unit
    ): Callback {
        return object : Callback {
            @Suppress("UNCHECKED_CAST")
            override fun onResponse(call: Call, response: Response) {
                val jsonBody = response.body?.string()
                val result = parseRawResponse(response, jsonBody, resultType)
                if (result.success == true) {
                    onSuccess(result as Result<T>)
                } else {
                    onFailure(result as Result<FetchError>)
                }
            }

            override fun onFailure(call: Call, e: IOException) {
                onFailure(parseErrorResult(e))
            }
        }
    }

    private fun <T> parseRawResponse(
        response: Response,
        jsonBody: String?,
        resultType: TypeToken<T>
    ): Result<out Any?> {
        val responseCode = response.code
        Logger.d(this, "Response Code: $responseCode")
        if (response.isSuccessful) {
            try {
                val result: T? = gson.fromJson(jsonBody, resultType.type)
                return Result(true, result)
            } catch (e: Exception) {
                val error = FetchError(jsonBody, e.localizedMessage ?: "Unknown error")
                Logger.e(this, "Failed to deserialize fetch response: $error")
                return Result(false, error)
            }
        } else {
            val error = FetchError(jsonBody, response.message, response.code)
            Logger.e(this, "Failed to fetch data: $error")
            return Result(false, error)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> parseStandardResult(response: Response, resultType: TypeToken<Result<T>>): Result<out Any?> {
        val jsonBody = response.body?.string()
        val result = parseRawResponse(response, jsonBody, resultType)
        return toStandardResult(result, jsonBody)
    }

    /** Parses a standard [Result] body that was received with a successful HTTP status. */
    private fun <T> parseStandardBody(jsonBody: String?, resultType: TypeToken<Result<T>>): Result<out Any?> {
        val result: Result<out Any?> = try {
            Result(true, gson.fromJson<Result<T>?>(jsonBody, resultType.type))
        } catch (e: Exception) {
            val error = FetchError(jsonBody, e.localizedMessage ?: "Unknown error")
            Logger.e(this, "Failed to deserialize fetch response: $error")
            Result(false, error)
        }
        return toStandardResult(result, jsonBody)
    }

    @Suppress("UNCHECKED_CAST")
    private fun toStandardResult(result: Result<out Any?>, jsonBody: String?): Result<out Any?> {
        if (result.success != true) {
            return result as Result<FetchError>
        }
        val standardResult = result.results as? Result<*>
        if (standardResult?.success == null) {
            return Result(
                false,
                FetchError(jsonBody, "Unable to parse response from the server.")
            )
        }
        if (!standardResult.success) {
            Logger.e(this, "Server returns false state")
            return Result(
                false,
                FetchError(null, "Failure state from server returned")
            )
        }
        return standardResult
    }

    private fun parseErrorResult(e: Exception): Result<FetchError> {
        val error = FetchError(null, e.localizedMessage ?: "Unknown error")
        Logger.e(this, "Fetch configuration Failed $e")
        return Result(false, error)
    }

    private fun getVoidCallback(
        onSuccess: (Result<Any?>) -> Unit,
        onFailure: (Result<FetchError>) -> Unit
    ): Callback {
        val emptyType = object : TypeToken<Result<Any?>>() {}
        return getStandardFetchCallback(emptyType, onSuccess, onFailure)
    }

    override fun fetchConsents(
        integrationConfig: IntegrationConfig,
        onSuccess: (Result<ArrayList<Consent>>) -> Unit,
        onFailure: (Result<FetchError>) -> Unit
    ) {
        api.fetchConsents(integrationConfig).enqueue(
            getStandardFetchCallback(
                object : TypeToken<Result<ArrayList<Consent>?>>() {},
                { result: Result<ArrayList<Consent>?> ->
                    if (result.results?.isNotEmpty() ?: false) {
                        onSuccess(Result(true, result.results!!))
                    } else {
                        onFailure(Result(false, FetchError(null, "Server returned empty results")))
                    }
                },
                onFailure
            )
        )
    }

    override fun fetchRecommendation(
        integrationConfig: IntegrationConfig,
        customerIds: Map<String, Any?>,
        options: CustomerRecommendationOptions,
        onSuccess: (Result<ArrayList<CustomerRecommendation>>) -> Unit,
        onFailure: (Result<FetchError>) -> Unit
    ) {
        when (integrationConfig) {
            is ProjectConfig ->
                api.postFetchAttributes(
                    integrationConfig,
                    CustomerRecommendationRequest(customerIds, options)
                ).enqueue(
                    getStandardFetchCallback(
                        object : TypeToken<Result<ArrayList<CustomerRecommendationResponse>?>>() {},
                        { result: Result<ArrayList<CustomerRecommendationResponse>?> ->
                            result.results?.takeIf { it.isNotEmpty() }?.let { results ->
                                val innerResult = results[0]
                                if (innerResult.success && innerResult.value != null) {
                                    onSuccess(Result(true, innerResult.value))
                                } else {
                                    onFailure(
                                        Result(
                                            false,
                                            FetchError(null, innerResult.error ?: "Server returned error")
                                        )
                                    )
                                }
                            } ?: onFailure(
                                Result(false, FetchError(null, "Server returned empty results"))
                            )
                        },
                        onFailure
                    )
                )
            is StreamConfig ->
                api.postFetchRecommendations(
                    integrationConfig,
                    RecommendationsRequest(
                        customerIds = customerIds,
                        engineId = options.id,
                        fillWithRandom = options.fillWithRandom,
                        size = options.size,
                        items = options.items,
                        noTrack = options.noTrack,
                        catalogAttributesWhitelist = options.catalogAttributesWhitelist
                    )
                ).enqueue(
                    getFetchRawCallback(
                        object : TypeToken<RecommendationsResponse>() {},
                        { result: Result<RecommendationsResponse> ->
                            if (result.results.success && result.results.data != null) {
                                onSuccess(Result(true, result.results.data))
                            } else {
                                onFailure(
                                    Result(
                                        false,
                                        FetchError(
                                            null,
                                            result.results.errors.takeIf { it.isNotEmpty() }
                                                ?: "Server returned error"
                                        )
                                    )
                                )
                            }
                        },
                        onFailure
                    )
                )
        }
    }

    override fun fetchInAppMessages(
        integrationConfig: IntegrationConfig,
        customerIds: CustomerIds,
        etag: String?,
        onNotModified: (() -> Unit)?,
        onEtagHeader: ((String?) -> Unit)?,
        onSuccess: (Result<ArrayList<InAppMessage>>) -> Unit,
        onFailure: (Result<FetchError>) -> Unit,
        useCatalog: Boolean
    ) {
        // The bundle catalog deliberately omits render payloads, the manager requests
        // a payload only after it has selected an entry.
        fun fallbackToFullFetch(reason: String) {
            Logger.d(this, "[InApp] Fetching in-app messages with content ($reason)")
            startRequest(onFailure) {
                fetchInAppMessagesResponse(
                    api.postFetchInAppMessages(integrationConfig, customerIds, etag),
                    onNotModified, onEtagHeader, onSuccess, onFailure
                )
            }
        }
        if (!useCatalog) {
            fallbackToFullFetch("catalog disabled")
            return
        }
        bundleLoader.load(integrationConfig) { bundleResult ->
            when (bundleResult) {
                // In-app messages must not depend on the bundle host alone, the full fetch may still work
                is MobileBundleResult.NetworkError -> fallbackToFullFetch("bundle network error")
                is MobileBundleResult.HttpError -> fallbackToFullFetch("bundle code=${bundleResult.code}")
                is MobileBundleResult.Loaded -> {
                    val bundle = try {
                        gson.fromJson(bundleResult.body, MobileBundle::class.java)
                    } catch (e: Exception) {
                        Logger.e(this, "Failed to deserialize mobile bundle: ${e.localizedMessage}")
                        null
                    }
                    val messages = bundle?.inAppMessages
                    if (bundle?.success != true || messages == null) {
                        fallbackToFullFetch("bundle without in-app message catalog")
                    } else {
                        // Catalog is per project, customer-scoped ETag of the full fetch does not apply
                        onEtagHeader?.invoke(null)
                        onSuccess(Result(true, messages))
                    }
                }
            }
        }
    }

    private fun fetchInAppMessagesResponse(
        call: Call,
        onNotModified: (() -> Unit)?,
        onEtagHeader: ((String?) -> Unit)?,
        onSuccess: (Result<ArrayList<InAppMessage>>) -> Unit,
        onFailure: (Result<FetchError>) -> Unit
    ) {
        call.enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) {
                // Callbacks run after the response is read, a failure while reading it must still reach onFailure
                // (OkHttp does not call onFailure for exceptions thrown from onResponse)
                deliverParsed(onFailure) {
                    readInAppMessagesResponse(response, onNotModified, onEtagHeader, onSuccess, onFailure)
                }
            }

            override fun onFailure(call: Call, e: IOException) = onFailure(parseErrorResult(e))
        })
    }

    /** Reads [response] and returns the callback invocation for its outcome. */
    @Suppress("UNCHECKED_CAST")
    private fun readInAppMessagesResponse(
        response: Response,
        onNotModified: (() -> Unit)?,
        onEtagHeader: ((String?) -> Unit)?,
        onSuccess: (Result<ArrayList<InAppMessage>>) -> Unit,
        onFailure: (Result<FetchError>) -> Unit
    ): () -> Unit = response.use { rawResponse ->
        Logger.d(
            this,
            "ETag debug (in-app): response code=${rawResponse.code}, etag=${rawResponse.header(HEADER_ETAG)}"
        )
        if (rawResponse.code == 304) {
            val etag = rawResponse.header(HEADER_ETAG)?.takeIf { it.isNotBlank() }
            return@use {
                etag?.let { onEtagHeader?.invoke(it) }
                onNotModified?.invoke() ?: onFailure(
                    Result(false, FetchError(null, "304 Not Modified with no cache handler"))
                )
            }
        }
        val result = parseStandardResult(rawResponse, object : TypeToken<Result<ArrayList<InAppMessage>?>>() {})
        if (result.success == true) {
            val etag = rawResponse.header(HEADER_ETAG)?.takeIf { it.isNotBlank() }
            val messages = (result as Result<ArrayList<InAppMessage>?>).results ?: arrayListOf()
            return@use {
                onEtagHeader?.invoke(etag)
                onSuccess(Result(true, messages))
            }
        }
        return@use { onFailure(result as Result<FetchError>) }
    }

    /**
     * Runs [read] and then the callback invocation it returns. An exception from [read] goes to [onFailure],
     * an exception from the callback itself is not reported as a fetch failure.
     */
    private fun deliverParsed(onFailure: (Result<FetchError>) -> Unit, read: () -> (() -> Unit)) {
        val deliver = try {
            read()
        } catch (e: Exception) {
            onFailure(parseErrorResult(e))
            return
        }
        deliver()
    }

    /**
     * Runs [start], which creates and enqueues a request. An exception thrown before the request is enqueued
     * goes to [onFailure], otherwise no callback would ever be called.
     */
    private fun startRequest(onFailure: (Result<FetchError>) -> Unit, start: () -> Unit) {
        try {
            start()
        } catch (e: Exception) {
            Logger.e(this, "Unable to start request", e)
            onFailure(parseErrorResult(e))
        }
    }

    override fun fetchInAppMessagePayload(
        integrationConfig: IntegrationConfig,
        customerIds: CustomerIds,
        messageId: String,
        onSuccess: (Result<InAppMessage?>) -> Unit,
        onFailure: (Result<FetchError>) -> Unit
    ) {
        startRequest(onFailure) {
            val request = api.postFetchInAppMessages(integrationConfig, customerIds, messageIds = listOf(messageId))
            request.enqueue(object : Callback {
                @Suppress("UNCHECKED_CAST")
                override fun onResponse(call: Call, response: Response) = deliverParsed(onFailure) {
                    response.use { rawResponse ->
                        val result = parseStandardResult(
                            rawResponse,
                            object : TypeToken<Result<ArrayList<InAppMessage>?>>() {}
                        )
                        // parseStandardResult returns FetchError for every unsuccessful HTTP or API
                        // response. Do not read it through a Result<InAppMessage> view: generic
                        // casts are erased and that turns an ordinary network error into a crash.
                        if (result.success != true) {
                            return@use { onFailure(result as Result<FetchError>) }
                        }
                        // Empty data: customer filter excluded the customer from this message
                        val message = (result.results as? ArrayList<InAppMessage>)?.firstOrNull { it.id == messageId }
                        return@use { onSuccess(Result(true, message)) }
                    }
                }

                override fun onFailure(call: Call, e: IOException) = onFailure(parseErrorResult(e))
            })
        }
    }

    override fun fetchAppInbox(
        integrationConfig: IntegrationConfig,
        customerIds: CustomerIds,
        syncToken: String?,
        applicationId: String,
        onSuccess: (Result<ArrayList<MessageItem>?>) -> Unit,
        onFailure: (Result<FetchError>) -> Unit
    ) {
        api.postFetchAppInbox(integrationConfig, customerIds, syncToken, applicationId).enqueue(
            getStandardFetchCallback(
                object : TypeToken<Result<ArrayList<MessageItem>?>>() {},
                onSuccess,
                onFailure
            )
        )
    }

    override fun markAppInboxAsRead(
        integrationConfig: IntegrationConfig,
        customerIds: CustomerIds,
        syncToken: String,
        messageIds: List<String>,
        onSuccess: (Result<Any?>) -> Unit,
        onFailure: (Result<FetchError>) -> Unit
    ) {
        api.postReadFlagAppInbox(integrationConfig, customerIds, messageIds, syncToken).enqueue(
            getVoidCallback(onSuccess, onFailure)
        )
    }

    override fun fetchStaticInAppContentBlocks(
        integrationConfig: IntegrationConfig,
        onSuccess: (Result<ArrayList<InAppContentBlock>?>) -> Unit,
        onFailure: (Result<FetchError>) -> Unit
    ) {
        bundleLoader.load(integrationConfig) { bundleResult ->
            when (bundleResult) {
                is MobileBundleResult.NetworkError -> onFailure(parseErrorResult(bundleResult.error))
                is MobileBundleResult.HttpError -> {
                    val error = FetchError(bundleResult.body, bundleResult.message, bundleResult.code)
                    Logger.e(this, "Failed to fetch data: $error")
                    onFailure(Result(false, error))
                }
                is MobileBundleResult.Loaded -> {
                    val result = parseStandardBody(
                        bundleResult.body,
                        object : TypeToken<Result<ArrayList<InAppContentBlock>?>>() {}
                    )
                    @Suppress("UNCHECKED_CAST")
                    if (result.success == true) {
                        onSuccess(result as Result<ArrayList<InAppContentBlock>?>)
                    } else {
                        onFailure(result as Result<FetchError>)
                    }
                }
            }
        }
    }

    override fun fetchPersonalizedContentBlocks(
        integrationConfig: IntegrationConfig,
        customerIds: CustomerIds,
        contentBlockIds: List<String>,
        etag: String?,
        onNotModified: (() -> Unit)?,
        onEtagHeader: ((String) -> Unit)?,
        onSuccess: (Result<ArrayList<InAppContentBlockPersonalizedData>?>) -> Unit,
        onFailure: (Result<FetchError>) -> Unit
    ) {
        if (contentBlockIds.isEmpty()) {
            onSuccess(Result(true, ArrayList()))
            return
        }
        Logger.d(
            this,
            "ETag debug (personalized): sending fetch, revalidation=${etag != null}, ifNoneMatch=$etag"
        )
        api.fetchPersonalizedInAppContentBlocks(
            integrationConfig,
            customerIds,
            contentBlockIds,
            etag
        ).enqueue(
            object : Callback {
                @Suppress("UNCHECKED_CAST")
                override fun onResponse(call: Call, response: Response) {
                    response.use { rawResponse ->
                        Logger.d(
                            this,
                            "ETag debug (personalized): response code=${rawResponse.code}, " +
                                "etag=${rawResponse.header(HEADER_ETAG)}"
                        )
                        if (rawResponse.code == 304) {
                            rawResponse.header(HEADER_ETAG)?.takeIf { it.isNotBlank() }
                                ?.let { onEtagHeader?.invoke(it) }
                            if (onNotModified != null) {
                                Logger.d(this, "ETag debug (personalized): 304 received, notifying manager")
                                onNotModified.invoke()
                            } else {
                                Logger.d(this, "ETag debug (personalized): 304 received, no handler — failing")
                                onFailure(
                                    Result(
                                        false,
                                        FetchError(null, "304 Not Modified with no cache handler")
                                    )
                                )
                            }
                            return
                        }
                        val result = parseStandardResult(
                            rawResponse,
                            object : TypeToken<Result<ArrayList<InAppContentBlockPersonalizedData>?>>() {}
                        )
                        if (result.success == true) {
                            val parsedResult = result as Result<ArrayList<InAppContentBlockPersonalizedData>?>
                            val content = parsedResult.results ?: arrayListOf()
                            rawResponse.header(HEADER_ETAG)?.takeIf { it.isNotBlank() }
                                ?.let { onEtagHeader?.invoke(it) }
                            Logger.d(this, "ETag debug (personalized): 200 received")
                            onSuccess(Result(true, content))
                        } else {
                            onFailure(result as Result<FetchError>)
                        }
                    }
                }

                override fun onFailure(call: Call, e: IOException) {
                    onFailure(parseErrorResult(e))
                }
            }
        )
    }

    override fun fetchSegments(
        integrationConfig: IntegrationConfig,
        customerIds: CustomerIds,
        onSuccess: (Result<SegmentationCategories>) -> Unit,
        onFailure: (Result<FetchError>) -> Unit
    ) {
        val engagementCookieId = customerIds.cookie
        if (engagementCookieId.isNullOrEmpty()) {
            Logger.w(this, "Fetch of segments for no cookie ID is forbidden")
            onFailure(Result(false, FetchError(null, "No cookie ID found")))
            return
        }
        api.fetchSegments(integrationConfig, engagementCookieId).enqueue(
            getFetchRawCallback(
                resultType = object : TypeToken<Map<String, ArrayList<Map<String, String>>>?>() {},
                onSuccess = { rawData ->
                    val segmentationsData = rawData.results
                    if (segmentationsData == null) {
                        onFailure(Result(
                            false,
                            FetchError(null, "Fetch of segments got NULL response")
                        ))
                    } else {
                        val segmentations = SegmentationCategories(segmentationsData.mapValues { rawEntry ->
                            ArrayList(rawEntry.value.map { rawSegments -> Segment(rawSegments) })
                        })
                        val transformedData = Result(
                            success = rawData.success,
                            results = segmentations
                        )
                        onSuccess(transformedData)
                    }
                },
                onFailure = onFailure
            )
        )
    }

    @WorkerThread
    override fun linkCustomerIdsSync(
        integrationConfig: IntegrationConfig,
        customerIds: CustomerIds
    ): Result<out Any?> {
        val engagementCookieId = customerIds.cookie
        if (engagementCookieId.isNullOrEmpty()) {
            Logger.w(this, "Fetch of segments for no cookie ID is forbidden")
            return Result(false, FetchError(null, "No cookie ID found"))
        }
        return try {
            api.linkIdsToCookie(integrationConfig, engagementCookieId, customerIds.externalIds)
                .execute()
                .use { response ->
                    val jsonBody = response.body?.string()
                    parseRawResponse(response, jsonBody, object : TypeToken<Any?>() {})
                }
        } catch (e: Exception) {
            parseErrorResult(e)
        }
    }
}
