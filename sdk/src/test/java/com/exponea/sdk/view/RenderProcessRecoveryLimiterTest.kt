package com.exponea.sdk.view

import org.hamcrest.CoreMatchers.equalTo
import org.hamcrest.MatcherAssert.assertThat
import org.junit.Test

internal class RenderProcessRecoveryLimiterTest {

    private var now = 1000L
    private val limiter = RenderProcessRecoveryLimiter(maxRecoveries = 3, windowMillis = 100, clock = { now })

    @Test
    fun `should deny recovery after too many recent recoveries`() {
        val recoveries = (1..4).map { limiter.tryRecover() }

        assertThat(recoveries, equalTo(listOf(true, true, true, false)))
    }

    @Test
    fun `should allow recovery again when previous recoveries are old`() {
        repeat(3) { limiter.tryRecover() }
        assertThat(limiter.tryRecover(), equalTo(false))

        now += 100

        assertThat(limiter.tryRecover(), equalTo(true))
    }

    @Test
    fun `should not count recoveries spread over long time`() {
        val recoveries = (1..10).map {
            now += 50
            limiter.tryRecover()
        }

        assertThat(recoveries, equalTo(List(10) { true }))
    }
}
