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
import at.bitfire.davdroid.ui.NotificationRegistry
import at.bitfire.davdroid.vivotodo.RootManagers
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
 * Checks the root permission for the vivo todo provider on app start.
 *
 * Why a notification instead of a "request": KernelSU (and its forks) have no
 * request dialog at all – for ungranted apps the kernel's sucompat layer hides
 * `su` completely (execve → ENOENT), so calling `su` just fails. The only way to
 * grant is manually in the root manager's superuser list. (Magisk would show a
 * prompt; KernelSU's author has stated that proactive authorization is a
 * deliberate design decision.)
 *
 * Why the grant may vanish repeatedly: KernelSU prunes its allowlist whenever
 * packages change – installing a DAVx5 update itself can race the packages.list
 * rewrite and drop the grant (observed on every in-place update on a vivo V2606A,
 * see KSU issue #2347 for the same effect after OTAs). So after each update, the
 * app notifies the user with one tap to the root manager.
 *
 * The probe only runs when "vivo 待办" is the selected tasks provider; once the
 * grant is in place, it's a quick no-op root call on every start.
 */
class VivoRootStartupAction @Inject constructor(
    @ApplicationScope private val applicationScope: CoroutineScope,
    @ApplicationContext private val context: Context,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val logger: Logger,
    private val settingsManager: SettingsManager,
    private val notificationRegistry: NotificationRegistry
) : StartupAction {

    override val priority = PRIORITY_DEFAULT

    override fun onAppCreate() {
        applicationScope.launch(ioDispatcher) {
            if (settingsManager.getString(Settings.SELECTED_TASKS_PROVIDER) != TaskProvider.ProviderName.VivoTodo.authority)
                return@launch

            if (VivoDb.isRootDisabled(context)) {
                // the user turned root off in the app – don't nag
                notificationRegistry.cancelVivoTodoRoot()
                return@launch
            }

            try {
                VivoDb.runSql(context, "SELECT 1;")
                logger.info("vivo root probe successful")
                notificationRegistry.cancelVivoTodoRoot()
            } catch (e: Exception) {
                logger.log(Level.WARNING,
                    "vivo root probe failed – grant the root permission for DAVx5 in your root manager (KernelSU/Magisk)", e)
                val manager = RootManagers.detect(context)
                notificationRegistry.notifyVivoTodoRoot(
                    managerLaunchIntent = manager?.let { RootManagers.launchIntent(context, it) },
                    managerLabel = manager?.label
                )
            }
        }
    }

}
