package com.exponea.sdk.models

import com.google.gson.annotations.SerializedName

/**
 * Static mobile bundle served by `/wxstatic/.../bundle-android.json`.
 * Only in-app messages are read from it here; content blocks are parsed by their own fetch.
 */
internal data class MobileBundle(
    @SerializedName("success")
    val success: Boolean?,
    /** Message catalog without render payloads. Null when the server predates the catalog. */
    @SerializedName("in_app_messages")
    val inAppMessages: ArrayList<InAppMessage>?
)
