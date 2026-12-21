package org.ninelym.layla.analytics

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager

/**
 * Firebase Analytics' measurement components (service, job service, receiver) are disabled in the
 * manifest so nothing analytics-related runs until the user opts in to cloud analytics; this
 * enables or disables them with that choice.
 */
object FirebaseMeasurementComponents {

    /** The manifest-disabled Firebase Analytics components. */
    val names = listOf(
        "com.google.android.gms.measurement.AppMeasurementService",
        "com.google.android.gms.measurement.AppMeasurementJobService",
        "com.google.android.gms.measurement.AppMeasurementReceiver"
    )

    /** Enable ([on]) or disable the components for this app. */
    fun setEnabled(context: Context, on: Boolean) {
        val state = if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        names.forEach { name ->
            context.packageManager.setComponentEnabledSetting(
                ComponentName(context.packageName, name), state, PackageManager.DONT_KILL_APP
            )
        }
    }

    /** Whether every component is enabled. */
    fun isEnabled(context: Context): Boolean = names.all { name ->
        context.packageManager.getComponentEnabledSetting(ComponentName(context.packageName, name)) ==
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
    }
}
