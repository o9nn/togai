package org.ninelym.togai

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.ninelym.native.NativeLibraryLoader
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Boots the real [TogaiApplication]. None of the app's optional native libraries exist on the host
 * JVM, exactly as when they are not packaged in the APK, so this guards against a missing library
 * crashing the app at launch.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = TogaiApplication::class)
class TogaiApplicationLaunchTest {

    @Test
    fun `application starts when native libraries are missing`() {
        val app = ApplicationProvider.getApplicationContext<TogaiApplication>()
        assertNotNull(app.memoryOptimizer)
        // The libraries were tried, failed, and were recorded rather than thrown
        assertTrue(NativeLibraryLoader.getFailedLibraries().containsKey("ggml-neural-symbolic"))
    }

    @Test
    fun `service container is created with the application context`() {
        val app = ApplicationProvider.getApplicationContext<TogaiApplication>()
        assertTrue(app.layla.context === app)
    }

    @Test
    fun `required library reports which library is missing`() {
        val error = runCatching { NativeLibraryLoader.requireLibrary("llama") }.exceptionOrNull()
        assertTrue(error is IllegalStateException && error.message!!.contains("libllama.so"))
    }
}
