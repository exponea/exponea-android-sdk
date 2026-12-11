package com.exponea.sdk.manager

import com.exponea.sdk.models.IntegrationConfig
import com.exponea.sdk.models.MobileBundle
import com.exponea.sdk.models.ProjectConfig
import com.exponea.sdk.models.StreamConfig
import com.exponea.sdk.network.ExponeaService
import com.exponea.sdk.util.Logger
import com.exponea.sdk.util.runOnBackgroundThread
import com.google.gson.Gson
import java.io.IOException
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response

/**
 * How long a downloaded mobile bundle is reused without asking the server again.
 * Kept short so new definitions still show up quickly; it only needs to cover the burst of
 * bundle reads that install, session start, identify and anonymize produce together.
 */
internal const val BUNDLE_MEMO_TTL_MILLIS = 5_000L

/**
 * - Single-flight: callers that arrive while a GET for the same bundle is running join it.
 * - Short memo: a valid bundle is reused for [BUNDLE_MEMO_TTL_MILLIS] without a request.
 * - Conditional GET: after the memo expires, the stored ETag is sent and a 304 reuses the stored body.
 * Failures are delivered to every joined caller and are never memoized.
 */
internal class MobileBundleLoaderImpl(
    private val api: ExponeaService,
    private val gson: Gson,
    private val currentTimeMillis: () -> Long = { System.currentTimeMillis() }
) : MobileBundleLoader {

    /** Last valid bundle body for a key, with its ETag for conditional revalidation. */
    private class CachedBundle(val body: String, val etag: String?, val validatedAt: Long)

    private val lock = Any()
    private val inFlight = HashMap<String, MutableList<(MobileBundleResult) -> Unit>>()
    private val cache = HashMap<String, CachedBundle>()
    /** Bumped by [clear]; responses of requests started before a clear are not cached. */
    private var generation = 0L

    private fun bundleKey(integrationConfig: IntegrationConfig): String = when (integrationConfig) {
        is ProjectConfig -> "project|${integrationConfig.baseUrl}|${integrationConfig.projectToken}"
        is StreamConfig -> "stream|${integrationConfig.baseUrl}|${integrationConfig.streamId}"
    }

    override fun load(integrationConfig: IntegrationConfig, onResult: (MobileBundleResult) -> Unit) {
        val key = bundleKey(integrationConfig)
        val memoBody: String?
        val ifNoneMatch: String?
        val requestGeneration: Long
        synchronized(lock) {
            val cached = cache[key]
            if (cached != null && currentTimeMillis() - cached.validatedAt < BUNDLE_MEMO_TTL_MILLIS) {
                memoBody = cached.body
                ifNoneMatch = null
                requestGeneration = generation
            } else {
                val waiting = inFlight[key]
                if (waiting != null) {
                    Logger.d(this, "[Bundle] Joining running bundle fetch")
                    waiting.add(onResult)
                    return
                }
                inFlight[key] = mutableListOf(onResult)
                memoBody = null
                ifNoneMatch = cached?.etag
                requestGeneration = generation
            }
        }
        if (memoBody != null) {
            Logger.d(this, "[Bundle] Reusing bundle fetched less than ${BUNDLE_MEMO_TTL_MILLIS}ms ago")
            runOnBackgroundThread { onResult(MobileBundleResult.Loaded(memoBody)) }
            return
        }
        request(integrationConfig, key, ifNoneMatch, requestGeneration)
    }

    private fun request(
        integrationConfig: IntegrationConfig,
        key: String,
        ifNoneMatch: String?,
        requestGeneration: Long
    ) {
        Logger.d(this, "[Bundle] Fetching bundle, revalidation=${ifNoneMatch != null}")
        val callback = object : Callback {
            override fun onResponse(call: Call, response: Response) {
                val result: MobileBundleResult? = try {
                    response.use { rawResponse ->
                        if (rawResponse.code == 304 && ifNoneMatch == null) {
                            // Unconditional request must not be answered by 304, do not loop on it
                            MobileBundleResult.HttpError(rawResponse.code, rawResponse.message, null)
                        } else {
                            handleResponse(rawResponse, key, requestGeneration)
                        }
                    }
                } catch (e: Exception) {
                    // OkHttp does not call onFailure for exceptions thrown here, joined callers must still complete
                    Logger.e(this, "[Bundle] Reading bundle response failed", e)
                    MobileBundleResult.NetworkError(e as? IOException ?: IOException(e))
                }
                if (result == null) {
                    // 304 but the stored body is gone (cleared meanwhile): ask again unconditionally
                    request(integrationConfig, key, null, requestGeneration)
                    return
                }
                complete(key, result)
            }

            override fun onFailure(call: Call, e: IOException) {
                complete(key, MobileBundleResult.NetworkError(e))
            }
        }
        try {
            api.fetchMobileBundle(integrationConfig, ifNoneMatch).enqueue(callback)
        } catch (e: Exception) {
            // Joined callers would otherwise wait for a request that never started
            Logger.e(this, "[Bundle] Unable to start bundle fetch", e)
            complete(key, MobileBundleResult.NetworkError(e as? IOException ?: IOException(e)))
        }
    }

    /** Returns null when a 304 arrived but there is no stored body to reuse. */
    private fun handleResponse(response: Response, key: String, requestGeneration: Long): MobileBundleResult? {
        val etag = response.header(HEADER_ETAG)?.takeIf { it.isNotBlank() }
        Logger.d(this, "[Bundle] Response code=${response.code}, etag=$etag")
        if (response.code == 304) {
            synchronized(lock) {
                val cached = cache[key] ?: return null
                val refreshed = CachedBundle(cached.body, etag ?: cached.etag, currentTimeMillis())
                if (requestGeneration == generation) cache[key] = refreshed
                return MobileBundleResult.Loaded(refreshed.body)
            }
        }
        val body = response.body?.string()
        if (!response.isSuccessful) {
            return MobileBundleResult.HttpError(response.code, response.message, body)
        }
        if (body != null && isValidBundle(body)) {
            synchronized(lock) {
                if (requestGeneration == generation) {
                    cache[key] = CachedBundle(body, etag, currentTimeMillis())
                }
            }
        }
        // An invalid body is still handed over, each consumer reports its own parse error
        return MobileBundleResult.Loaded(body ?: "")
    }

    private fun isValidBundle(body: String): Boolean = try {
        gson.fromJson(body, MobileBundle::class.java)?.success == true
    } catch (e: Exception) {
        false
    }

    private fun complete(key: String, result: MobileBundleResult) {
        val callbacks = synchronized(lock) { inFlight.remove(key) } ?: return
        callbacks.forEach { callback ->
            try {
                callback(result)
            } catch (e: Exception) {
                Logger.e(this, "[Bundle] Bundle consumer failed", e)
            }
        }
    }

    override fun clear() {
        synchronized(lock) {
            cache.clear()
            generation++
        }
    }

    private companion object {
        const val HEADER_ETAG = "ETag"
    }
}
