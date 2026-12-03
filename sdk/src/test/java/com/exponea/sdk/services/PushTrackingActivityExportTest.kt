package com.exponea.sdk.services

import android.app.Application
import android.content.ComponentName
import androidx.test.core.app.ApplicationProvider
import com.exponea.sdk.testutil.ExponeaSDKTest
import org.hamcrest.CoreMatchers.equalTo
import org.hamcrest.MatcherAssert.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
internal class PushTrackingActivityExportTest : ExponeaSDKTest() {

    private fun isExported(activityClass: Class<*>): Boolean {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val component = ComponentName(context, activityClass)
        return context.packageManager.getActivityInfo(component, 0).exported
    }

    @Test
    fun `should not export push tracking activity`() {
        assertThat(isExported(ExponeaPushTrackingActivity::class.java), equalTo(false))
    }

    @Test
    fun `should not export push tracking activity for older api`() {
        assertThat(isExported(ExponeaPushTrackingActivityOlderApi::class.java), equalTo(false))
    }
}
