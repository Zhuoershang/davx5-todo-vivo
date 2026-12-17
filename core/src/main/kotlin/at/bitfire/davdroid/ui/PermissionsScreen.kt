/*
 * Copyright © All Contributors. See LICENSE and AUTHORS in the root directory for details.
 */

package at.bitfire.davdroid.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import at.bitfire.davdroid.R
import at.bitfire.davdroid.permissions.PermissionUtils
import at.bitfire.davdroid.permissions.PermissionUtils.requiredPermissions
import at.bitfire.davdroid.permissions.RequiredPermission
import at.bitfire.davdroid.ui.composable.AppTheme
import at.bitfire.davdroid.ui.composable.CardWithImage
import at.bitfire.davdroid.ui.composable.PermissionSwitchRow
import at.bitfire.davdroid.vivotodo.RootManagers
import at.bitfire.synctools.storage.TaskProvider
import java.util.logging.Level
import java.util.logging.Logger

/**
 * Used when "Manage permissions" is selected in the settings.
 */
@Composable
fun PermissionsScreen(
    onNavigateUp: () -> Unit
) {
    AppTheme {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(stringResource(R.string.app_settings_security_app_permissions)) },
                    navigationIcon = {
                        IconButton(
                            onClick = onNavigateUp
                        ) {
                            Icon(Icons.AutoMirrored.Default.ArrowBack, stringResource(R.string.navigate_up))
                        }
                    }
                )
            }
        ) { paddingValues ->
            PermissionsScreen(modifier = Modifier.padding(paddingValues))
        }
    }
}

/**
 * Used by [PermissionsScreen] and directly embedded in [at.bitfire.davdroid.ui.intro.PermissionsIntroPage].
 */
@Composable
fun PermissionsScreen(
    modifier: Modifier = Modifier,
    model: PermissionsViewModel = viewModel()
) {
    // check permissions when the lifecycle owner (for instance Activity) is resumed
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = object: DefaultLifecycleObserver {
            override fun onResume(owner: LifecycleOwner) {
                model.checkPermissions()
            }
        }

        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
        }
    }

    val context = LocalContext.current
    PermissionsScreen(
        keepPermissions = model.needKeepPermissions,
        onKeepPermissionsRequested = {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val intent = Intent(
                    Intent.ACTION_AUTO_REVOKE_PERMISSIONS,
                    Uri.fromParts("package", context.packageName, null)
                )
                try {
                    context.startActivity(intent)
                    Toast.makeText(context, R.string.permissions_autoreset_instruction, Toast.LENGTH_LONG).show()
                } catch (e: Exception) {
                    Logger.getGlobal().log(Level.WARNING, "Couldn't start Keep Permissions activity", e)
                }
            }
        },
        openTasksAvailable = model.openTasksAvailable,
        tasksOrgAvailable = model.tasksOrgAvailable,
        jtxAvailable = model.jtxAvailable,
        vivoRoot = VivoRootCardState(
            granted = model.vivoRootGranted,
            disabled = model.vivoRootDisabled,
            manager = model.rootManager
        ),
        onEnableVivoRoot = { model.enableVivoRoot() },
        onDisableVivoRoot = { model.disableVivoRoot() },
        modifier = modifier
    )
}


/**
 * State of the vivo root permission card (设置 → 应用权限 → Root 权限管理).
 * `null` hides the card (e.g. in the intro page, where no model drives it).
 */
data class VivoRootCardState(
    /** null = check still running */
    val granted: Boolean?,
    val disabled: Boolean,
    val manager: RootManagers.RootManager?
)

@Composable
fun PermissionsScreen(
    keepPermissions: Boolean?,
    onKeepPermissionsRequested: () -> Unit,
    openTasksAvailable: Boolean?,
    tasksOrgAvailable: Boolean?,
    jtxAvailable: Boolean?,
    vivoRoot: VivoRootCardState? = null,
    onEnableVivoRoot: () -> Unit = {},
    onDisableVivoRoot: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
    ) {
        CardWithImage(
            title = stringResource(R.string.permissions_title),
            message = stringResource(
                R.string.permissions_text,
                stringResource(R.string.app_name)
            ),
            image = painterResource(R.drawable.intro_permissions),
            modifier = Modifier.padding(8.dp)
        ) {
            if (keepPermissions != null) {
                PermissionSwitchRow(
                    text = stringResource(R.string.permissions_autoreset_title),
                    summaryWhenGranted = stringResource(R.string.permissions_autoreset_status_on),
                    summaryWhenNotGranted = stringResource(R.string.permissions_autoreset_status_off),
                    allPermissionsGranted = keepPermissions,
                    onLaunchRequest = onKeepPermissionsRequested,
                    modifier = Modifier.padding(vertical = 4.dp)
                )
            }

            val allPermissions = mutableListOf<RequiredPermission>()
            allPermissions.addAll(PermissionUtils.CONTACT_PERMISSIONS)
            allPermissions.addAll(PermissionUtils.CALENDAR_PERMISSIONS)
            allPermissions.addAll(PermissionUtils.POST_NOTIFICATIONS_PERMISSIONS)
            allPermissions.addAll(PermissionUtils.ACCESS_LOCAL_NETWORK_PERMISSIONS)
            if (openTasksAvailable == true)
                allPermissions.addAll(TaskProvider.ProviderName.OpenTasks.requiredPermissions())
            if (tasksOrgAvailable == true)
                allPermissions.addAll(TaskProvider.ProviderName.TasksOrg.requiredPermissions())
            if (jtxAvailable == true)
                allPermissions.addAll(TaskProvider.ProviderName.JtxBoard.requiredPermissions())
            PermissionSwitchRow(
                text = stringResource(R.string.permissions_all_title),
                permissions = allPermissions,
                summaryWhenGranted = stringResource(R.string.permissions_all_status_on),
                summaryWhenNotGranted = stringResource(R.string.permissions_all_status_off),
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(vertical = 4.dp)
            )

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                PermissionSwitchRow(
                    text = stringResource(R.string.permissions_notification_title),
                    summaryWhenGranted = stringResource(R.string.permissions_notification_status_on),
                    summaryWhenNotGranted = stringResource(R.string.permissions_notification_status_off),
                    permissions = PermissionUtils.POST_NOTIFICATIONS_PERMISSIONS,
                    modifier = Modifier.padding(vertical = 4.dp)
                )

            PermissionSwitchRow(
                text = stringResource(R.string.permissions_calendar_title),
                summaryWhenGranted = stringResource(R.string.permissions_calendar_status_on),
                summaryWhenNotGranted = stringResource(R.string.permissions_calendar_status_off),
                permissions = PermissionUtils.CALENDAR_PERMISSIONS.toList(),
                modifier = Modifier.padding(vertical = 4.dp)
            )
            PermissionSwitchRow(
                text = stringResource(R.string.permissions_contacts_title),
                summaryWhenGranted = stringResource(R.string.permissions_contacts_status_on),
                summaryWhenNotGranted = stringResource(R.string.permissions_contacts_status_off),
                permissions = PermissionUtils.CONTACT_PERMISSIONS.toList(),
                modifier = Modifier.padding(vertical = 4.dp)
            )

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN)
                PermissionSwitchRow(
                    text = stringResource(R.string.permissions_local_network_title),
                    summaryWhenGranted = stringResource(R.string.permissions_local_network_status_on),
                    summaryWhenNotGranted = stringResource(R.string.permissions_local_network_status_off),
                    permissions = PermissionUtils.ACCESS_LOCAL_NETWORK_PERMISSIONS,
                    modifier = Modifier.padding(vertical = 4.dp)
                )

            if (jtxAvailable == true)
                PermissionSwitchRow(
                    text = stringResource(R.string.permissions_jtx_title),
                    summaryWhenGranted = stringResource(R.string.permissions_tasks_status_on),
                    summaryWhenNotGranted = stringResource(R.string.permissions_tasks_status_off),
                    permissions = TaskProvider.ProviderName.JtxBoard.requiredPermissions(),
                    modifier = Modifier.padding(vertical = 4.dp)
                )
            if (openTasksAvailable == true)
                PermissionSwitchRow(
                    text = stringResource(R.string.permissions_opentasks_title),
                    summaryWhenGranted = stringResource(R.string.permissions_tasks_status_on),
                    summaryWhenNotGranted = stringResource(R.string.permissions_tasks_status_off),
                    permissions = TaskProvider.ProviderName.OpenTasks.requiredPermissions(),
                    modifier = Modifier.padding(vertical = 4.dp)
                )
            if (tasksOrgAvailable == true)
                PermissionSwitchRow(
                    text = stringResource(R.string.permissions_tasksorg_title),
                    summaryWhenGranted = stringResource(R.string.permissions_tasks_status_on),
                    summaryWhenNotGranted = stringResource(R.string.permissions_tasks_status_off),
                    permissions = TaskProvider.ProviderName.TasksOrg.requiredPermissions(),
                    modifier = Modifier.padding(vertical = 4.dp)
                )

            Text(
                text = stringResource(R.string.permissions_app_settings_hint),
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.padding(top = 24.dp)
            )

            val context = LocalContext.current
            OutlinedButton(
                modifier = Modifier.padding(vertical = 8.dp),
                onClick = { PermissionUtils.showAppSettings(context) }
            ) {
                Text(stringResource(R.string.permissions_app_settings))
            }
        }

        // 0.9.47 vivo fork: root permission management card. KernelSU has no way for
        // an app to request root (su is hidden from ungranted apps), so this card
        // checks the state, guides to the root manager and offers an app-side
        // kill switch.
        if (vivoRoot != null)
            RootCard(
                granted = vivoRoot.granted,
                disabled = vivoRoot.disabled,
                manager = vivoRoot.manager,
                onEnable = onEnableVivoRoot,
                onDisable = onDisableVivoRoot,
                modifier = Modifier
                    .padding(8.dp)
                    .padding(bottom = 8.dp)
            )
    }
}

@Composable
private fun RootCard(
    granted: Boolean?,
    disabled: Boolean,
    manager: RootManagers.RootManager?,
    onEnable: () -> Unit,
    onDisable: () -> Unit,
    modifier: Modifier = Modifier
) {
    val appName = stringResource(R.string.app_name)
    Card(modifier = modifier) {
        Column(Modifier.padding(16.dp)) {
            Text(
                text = stringResource(R.string.root_card_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )

            val status = when {
                disabled -> stringResource(R.string.root_card_status_disabled)
                granted == null -> stringResource(R.string.root_card_checking)
                granted -> stringResource(R.string.root_card_status_granted)
                manager != null -> stringResource(R.string.root_card_status_not_granted, appName)
                else -> stringResource(R.string.root_card_status_no_manager)
            }
            Text(
                text = status,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(top = 8.dp)
            )

            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp)
            ) {
                Text(
                    text = stringResource(R.string.root_card_switch_label),
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.weight(1f)
                )
                Switch(
                    checked = !disabled,
                    onCheckedChange = { enabled ->
                        if (enabled) onEnable() else onDisable()
                    }
                )
            }

            if (!disabled && granted == false) {
                val ctx = LocalContext.current
                if (manager != null) {
                    Text(
                        text = stringResource(R.string.root_card_instructions, appName),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                    OutlinedButton(
                        onClick = {
                            RootManagers.launchIntent(ctx, manager)?.let {
                                try {
                                    ctx.startActivity(it)
                                } catch (ignored: Exception) {
                                }
                            }
                        },
                        modifier = Modifier.padding(top = 8.dp)
                    ) {
                        Text(stringResource(R.string.root_card_open_manager, manager.label))
                    }
                }
            }
        }
    }
}

@Composable
@Preview
fun PermissionsCard_Preview() {
    AppTheme {
        PermissionsScreen(
            keepPermissions = true,
            onKeepPermissionsRequested = {},
            openTasksAvailable = true,
            tasksOrgAvailable = true,
            jtxAvailable = true
        )
    }
}