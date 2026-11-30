package com.exponea.sdk.testutil

import com.exponea.sdk.util.runWithTimeout
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RunWithTimeoutTest {

    @Test
    fun `should complete work`() {
        var workDone = false
        runWithTimeout(1000, {
            workDone = true
        }, {
            fail("OnExpire should not be called")
        })
        assertTrue { workDone }
    }

    @Test
    fun `should complete work for result`() {
        val workDone = runWithTimeout(1000, {
            true
        }, {
            fail("OnExpire should not be called")
        })
        assertTrue { workDone }
    }

    @Test
    fun `should cancel incomplete work`() {
        val workResult = runWithTimeout(1000, {
            Thread.sleep(2000)
            "WORK DONE"
        }, {
            "WORK TIMEOUT"
        })
        Thread.sleep(3000)
        assertEquals("WORK TIMEOUT", workResult)
    }
}
