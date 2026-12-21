package org.ninelym.layla.analytics

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Firebase Analytics' components are off in the merged manifest until the user opts in. */
@RunWith(RobolectricTestRunner::class)
class FirebaseMeasurementComponentsTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun `measurement components are disabled by the manifest and follow the opt-in`() {
        val pm = context.packageManager
        FirebaseMeasurementComponents.names.forEach { name ->
            val component = ComponentName(context.packageName, name)
            val info = runCatching { pm.getServiceInfo(component, PackageManager.MATCH_DISABLED_COMPONENTS) }.getOrNull()
                ?: pm.getReceiverInfo(component, PackageManager.MATCH_DISABLED_COMPONENTS)
            assertFalse("$name should be disabled in the manifest", info.enabled)
        }
        assertFalse(FirebaseMeasurementComponents.isEnabled(context))
        FirebaseMeasurementComponents.setEnabled(context, true)
        assertTrue(FirebaseMeasurementComponents.isEnabled(context))
        FirebaseMeasurementComponents.setEnabled(context, false)
        assertFalse(FirebaseMeasurementComponents.isEnabled(context))
    }
}
