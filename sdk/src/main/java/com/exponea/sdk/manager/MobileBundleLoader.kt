package com.exponea.sdk.manager

import com.exponea.sdk.models.IntegrationConfig
import java.io.IOException

/**
 * Loads the per-project mobile bundle (`bundle-android.json`), shared by the in-app message
 * catalog and static in-app content blocks.
 */
internal interface MobileBundleLoader {
    /**
     * Loads the bundle of [integrationConfig]. [onResult] is always invoked asynchronously,
     * never on the calling thread.
     */
    fun load(integrationConfig: IntegrationConfig, onResult: (MobileBundleResult) -> Unit)

    /**
     * Drops the reused bundles and their ETags, so the next load goes to the server.
     * Requests already running still complete for their callers but are not reused.
     */
    fun clear()
}

/** Outcome of one bundle load, handed to every caller that joined it. */
internal sealed class MobileBundleResult {
    class Loaded(val body: String) : MobileBundleResult()
    class HttpError(val code: Int, val message: String, val body: String?) : MobileBundleResult()
    class NetworkError(val error: IOException) : MobileBundleResult()
}
