/*
 * Copyright © All Contributors. See LICENSE and AUTHORS in the root directory for details.
 */

package at.bitfire.davdroid.vivotodo

import android.content.Context
import android.content.pm.PackageManager

/**
 * Detection of the installed root manager (the app that manages the `su` grants).
 *
 * KernelSU deliberately has no "request root" API: for ungranted apps the kernel
 * hides `su` completely (no dialog, nothing to trigger – the KernelSU author has
 * stated that proactive, manual authorization is a design decision). So the best
 * an app can do to help the user is:
 *
 *  1. show whether root currently works,
 *  2. detect which root manager is installed and offer a single tap to open it.
 */
object RootManagers {

    data class RootManager(
        /** package name of the manager app */
        val packageName: String,
        /** display name, e.g. "KernelSU" */
        val label: String
    )

    val KNOWN = listOf(
        RootManager("me.weishu.kernelsu", "KernelSU"),
        RootManager("com.rifsxd.ksunext", "KernelSU Next"),
        RootManager("com.sukisu.nova", "SukiSU"),
        RootManager("me.bmax.apatch", "APatch"),
        RootManager("com.topjohnwu.magisk", "Magisk")
    )

    /**
     * The first known root manager installed on this device, or `null`.
     * Only managers that can actually be launched are returned.
     */
    fun detect(context: Context): RootManager? {
        val pm = context.packageManager
        return KNOWN.firstOrNull { manager ->
            try {
                pm.getLaunchIntentForPackage(manager.packageName) != null
            } catch (ignored: Exception) {
                false
            }
        }
    }

    /** Launch intent for the manager app, or `null` if it is not installed. */
    fun launchIntent(context: Context, manager: RootManager) =
        try {
            context.packageManager.getLaunchIntentForPackage(manager.packageName)
        } catch (ignored: Exception) {
            null
        }

}
