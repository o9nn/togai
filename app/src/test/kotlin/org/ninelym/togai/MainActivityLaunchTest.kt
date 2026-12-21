package org.ninelym.togai

import android.os.Looper
import android.view.ViewGroup
import androidx.compose.ui.platform.ComposeView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.ninelym.togai.ui.AppDestinations
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The real activity starts and composes its navigation shell with the chat screen. */
@RunWith(RobolectricTestRunner::class)
@Config(application = TogaiApplication::class)
class MainActivityLaunchTest {

    @Test
    fun `activity composes the app shell`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        shadowOf(Looper.getMainLooper()).idle()
        val root = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
        assertTrue("content should be Compose, was $root", root is ComposeView)
    }

    @Test
    fun `every destination has a unique route and unknown routes fall back to the start screen`() {
        val routes = AppDestinations.all.map { it.route }
        assertEquals(routes.distinct(), routes)
        assertEquals(AppDestinations.Chat, AppDestinations.start)
        assertEquals(AppDestinations.start, AppDestinations.find("removed-screen"))
        assertEquals(AppDestinations.Status, AppDestinations.find("status"))
    }
}
