package com.exponea.sdk.view

import android.os.SystemClock

/**
 * Decides if a WebView host may recover (recreate WebView and reload content) after render process is gone.
 * Render process is shared by all WebViews of application and system may kill it at any time (low memory),
 * so only recoveries within [windowMillis] are counted. Burst of them means that some content crashes
 * the renderer repeatedly and reloading has to stop.
 * Not thread-safe, use from main thread only.
 */
internal class RenderProcessRecoveryLimiter(
    private val maxRecoveries: Int = ExponeaWebView.MAX_RENDER_PROCESS_RECOVERIES,
    private val windowMillis: Long = RECOVERY_WINDOW_MILLIS,
    private val clock: () -> Long = { SystemClock.elapsedRealtime() }
) {
    internal companion object {
        internal const val RECOVERY_WINDOW_MILLIS = 60_000L
    }

    private val recoveryTimes = ArrayDeque<Long>()

    /**
     * Registers recovery and returns true if it is allowed, false if there were too many recent recoveries.
     */
    fun tryRecover(): Boolean {
        val now = clock()
        while (recoveryTimes.isNotEmpty() && now - recoveryTimes.first() >= windowMillis) {
            recoveryTimes.removeFirst()
        }
        if (recoveryTimes.size >= maxRecoveries) {
            return false
        }
        recoveryTimes.addLast(now)
        return true
    }
}
