package com.rokicinemon.monitor

import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4

import org.junit.Test
import org.junit.runner.RunWith

import org.junit.Assert.*

/**
 * Instrumented test, which will execute on an Android device.
 *
 * See [testing documentation](http://d.android.com/tools/testing).
 */
@RunWith(AndroidJUnit4::class)
/** Runs instrumentation checks against the application on an Android device. */
class MonitorInstrumentedTest {
    @Test
    /** Verifies that the instrumentation environment exposes the expected application context. */
    fun verifyApplicationContext() {
        // Context of the app under test.
        val appContext = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("com.rokicinemon.monitor", appContext.packageName)
    }
}
