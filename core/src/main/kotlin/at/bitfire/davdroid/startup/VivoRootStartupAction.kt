/*
 * Copyright © All Contributors. See LICENSE and AUTHORS in the root directory for details.
 */

package at.bitfire.davdroid.startup

import android.content.Context
import at.bitfire.davdroid.di.qualifier.ApplicationScope
import at.bitfire.davdroid.di.qualifier.IoDispatcher
import at.bitfire.davdroid.settings.Settings
import at.bitfire.davdroid.settings.SettingsManager
import at.bitfire.davdroid.startup.StartupAction.Companion.PRIORITY_DEFAULT
import at.bitfire.davdroid.vivotodo.VivoDb
import at.bitfire.synctools.storage.TaskProvider
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.logging.Level
import java.util.logging.Logger
import javax.inject.Inject

/**
 * Triggers the root grant dialog for the vivo todo provider on app start.
 *
 * KernelSU/Magisk show the authorization prompt when an unknown app calls su.
 * During a background sync, the prompt often can't be shown at all (the root
 * manager is frozen by aggressive battery management), so the first sync
 * simply times out with "no working su found". When the user has DAVx5 open
 * in the foreground, the manager can be brought up and the prompt becomes
 * visible.
 *
 * The probe only runs when "vivo 待办" is the selected tasks provider; once
 * the grant is in place (and with the now-fixed build signature), it's a
 * quick no-op root call on every start.
 */
class VivoRootStartupAction @Inject constructor(
    @ApplicationScope private val applicationScope: CoroutineScope,
    @ApplicationContext private val context: Context,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val logger: Logger,
    private val settingsManager: SettingsManager
) : StartupAction {

    override val priority = PRIORITY_DEFAULT

    override fun onAppCreate() {
        applicationScope.launch(ioDispatcher) {
            if (settingsManager.getString(Settings.SELECTED_TASKS_PROVIDER) != TaskProvider.ProviderName.VivoTodo.authority)
                return@launch

            try {
                VivoDb.runSql(context, "SELECT 1;")
                logger.info("vivo root probe successful")
            } catch (e: Exception) {
                logger.log(Level.WARNING,
                    "vivo root probe failed – grant the root permission for DAVx5 in your root manager (KernelSU/Magisk)", e)
            }
        }
    }

}
