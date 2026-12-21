package org.ninelym.togai.text

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build

/** The app a piece of text came from. */
data class SourceApp(
    /** Package name of the app. */
    val packageName: String,
    /** The app's user-visible name, or null when the package manager doesn't reveal it. */
    val label: String?
) {
    /** [label] when known, otherwise [packageName]. */
    val display: String get() = label ?: packageName
}

/** Reads the text and its origin from `PROCESS_TEXT` and `SEND` intents. */
object TextIntents {

    /**
     * The text carried by [intent]: `EXTRA_PROCESS_TEXT` for [Intent.ACTION_PROCESS_TEXT],
     * `EXTRA_TEXT` (prefixed by `EXTRA_SUBJECT` when present) for [Intent.ACTION_SEND]; null when
     * there is no non-blank text.
     */
    fun selectedText(intent: Intent?): String? {
        intent ?: return null
        val text = when (intent.action) {
            Intent.ACTION_PROCESS_TEXT -> intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
            Intent.ACTION_SEND -> {
                val body = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
                val subject = intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT)?.toString()?.takeIf { it.isNotBlank() }
                when {
                    body.isNullOrBlank() -> subject
                    subject != null && !body.contains(subject) -> "$subject\n\n$body"
                    else -> body
                }
            }
            else -> null
        }
        return text?.takeIf { it.isNotBlank() }
    }

    /**
     * The app that sent the text to [activity]: the calling package (set when the text selection
     * toolbar starts the activity for a result), otherwise the activity's referrer (an
     * `android-app://` URI, which share sheets supply). Our own package and unknown callers give
     * null. The label comes from the package manager and is null when the package isn't visible.
     */
    fun sourceApp(activity: Activity): SourceApp? {
        val ownPackage = activity.packageName
        val candidates = sequence {
            yield(activity.callingPackage)
            yield(referrerPackage(activity.referrer))
            @Suppress("DEPRECATION")
            val extra = activity.intent?.getParcelableExtra<Uri>(Intent.EXTRA_REFERRER)
            yield(referrerPackage(extra))
            yield(activity.intent?.getStringExtra(Intent.EXTRA_REFERRER_NAME)?.let { referrerPackage(Uri.parse(it)) })
        }
        val pkg = candidates.firstOrNull { !it.isNullOrBlank() && it != ownPackage } ?: return null
        return SourceApp(pkg, labelOf(activity.packageManager, pkg))
    }

    /** The package named by an `android-app://<package>` referrer, or null. */
    fun referrerPackage(referrer: Uri?): String? =
        referrer?.takeIf { it.scheme == "android-app" }?.host?.takeIf { it.isNotBlank() }

    private fun labelOf(pm: PackageManager, pkg: String): String? = try {
        val info = if (Build.VERSION.SDK_INT >= 33) {
            pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION") pm.getApplicationInfo(pkg, 0)
        }
        pm.getApplicationLabel(info).toString().takeIf { it.isNotBlank() }
    } catch (e: PackageManager.NameNotFoundException) {
        null // not visible to us (Android 11+ package visibility); the package name is still recorded
    }
}
