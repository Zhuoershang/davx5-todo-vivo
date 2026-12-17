/*
 * Copyright © All Contributors. See LICENSE and AUTHORS in the root directory for details.
 */

package at.bitfire.davdroid.ui

import android.content.Context
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import at.bitfire.davdroid.util.hasProvider
import at.bitfire.davdroid.util.packageChangedFlow
import at.bitfire.davdroid.vivotodo.RootManagers
import at.bitfire.davdroid.vivotodo.VivoDb
import at.bitfire.synctools.storage.TaskProvider
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@HiltViewModel
class PermissionsViewModel @Inject constructor(
    @ApplicationContext val context: Context,
): ViewModel() {

    var needKeepPermissions by mutableStateOf<Boolean?>(null)
        private set
    var openTasksAvailable by mutableStateOf(false)
        private set
    var tasksOrgAvailable by mutableStateOf(false)
        private set
    var jtxAvailable by mutableStateOf(false)
        private set

    /** Root state for the vivo todo provider (设置 → 应用权限 → Root 权限管理). */
    var vivoRootGranted by mutableStateOf<Boolean?>(null)
        private set
    var vivoRootDisabled by mutableStateOf(false)
        private set

    /** Installed root manager (KernelSU/Magisk/…), if any. */
    var rootManager by mutableStateOf<RootManagers.RootManager?>(null)
        private set

    init {
        viewModelScope.launch {
            // check permissions when a package (e.g. tasks app) is (un)installed
            packageChangedFlow(context).collect {
                checkPermissions()
            }
        }
    }

    fun checkPermissions() {
        val pm = context.packageManager

        // auto-reset permissions
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            needKeepPermissions = pm.isAutoRevokeWhitelisted
        }

        openTasksAvailable = pm.hasProvider(TaskProvider.ProviderName.OpenTasks.authority)
        tasksOrgAvailable = pm.hasProvider(TaskProvider.ProviderName.TasksOrg.authority)
        jtxAvailable = pm.hasProvider(TaskProvider.ProviderName.JtxBoard.authority)

        // root manager can be (un)installed like any other app
        rootManager = RootManagers.detect(context)

        // re-check the vivo root state, e.g. when the user comes back from the
        // root manager where they just (re-)granted DAVx5
        checkVivoRoot()
    }

    /** Probes whether `su` currently works (single short-lived `su -c id`). */
    fun checkVivoRoot() {
        viewModelScope.launch {
            vivoRootDisabled = VivoDb.isRootDisabled(context)
            if (vivoRootDisabled) {
                // app-side kill switch: don't spawn su at all
                vivoRootGranted = null
                return@launch
            }
            vivoRootGranted = withContext(Dispatchers.IO) {
                try {
                    VivoDb.probeRoot()
                } catch (ignored: Exception) {
                    false
                }
            }
        }
    }

    /** Switch ON: clear the in-app kill switch and probe (user may have granted meanwhile). */
    fun enableVivoRoot() {
        VivoDb.setRootDisabled(context, false)
        vivoRootDisabled = false
        checkVivoRoot()
    }

    /** Switch OFF: stop using root entirely (the grant itself must be revoked in the manager). */
    fun disableVivoRoot() {
        VivoDb.setRootDisabled(context, true)
        vivoRootDisabled = true
        vivoRootGranted = null
    }

}
