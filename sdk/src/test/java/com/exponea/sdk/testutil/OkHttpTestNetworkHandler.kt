package com.exponea.sdk.testutil

import com.exponea.sdk.network.NetworkHandler
import com.exponea.sdk.network.auth.AuthStrategy
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** Sends requests with a plain [OkHttpClient], without authorization, for tests against a MockWebServer. */
internal class OkHttpTestNetworkHandler : NetworkHandler {
    private val client = OkHttpClient()
    private val mediaTypeJson = "application/json".toMediaType()

    override fun post(
        url: String,
        authStrategy: AuthStrategy,
        body: String,
        headers: Map<String, String>
    ): Call {
        return client.newCall(
            Request.Builder()
                .url(url)
                .apply {
                    headers.forEach { (name, value) -> addHeader(name, value) }
                }
                .post(body.toRequestBody(mediaTypeJson))
                .build()
        )
    }

    override fun get(url: String, authStrategy: AuthStrategy, headers: Map<String, String>): Call {
        return client.newCall(
            Request.Builder()
                .url(url)
                .apply {
                    headers.forEach { (name, value) -> addHeader(name, value) }
                }
                .get()
                .build()
        )
    }
}
