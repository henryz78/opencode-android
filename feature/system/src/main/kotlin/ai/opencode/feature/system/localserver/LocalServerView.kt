package ai.opencode.feature.system.localserver

import ai.opencode.core.R as CoreR
import ai.opencode.core.store.StoreOf
import ai.opencode.core.store.observe
import ai.opencode.core.ui.OpenCodeAlertDialog
import ai.opencode.core.ui.OpenCodeButtonRole
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodePrimaryButton
import ai.opencode.core.ui.OpenCodeRadius
import ai.opencode.core.ui.OpenCodeSecondaryButton
import ai.opencode.core.ui.OpenCodeShape
import ai.opencode.core.ui.OpenCodeSheetHandle
import ai.opencode.core.ui.OpenCodeSurfaces
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.openCodeHairline
import ai.opencode.feature.system.R
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect

/** Run on This Phone, as a sheet over the connection screen. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LocalServerSheet(store: StoreOf<LocalServerFeature.State, LocalServerFeature.Action>, onDismiss: () -> Unit) {
    val status by store.observe { it.status }
    val log by store.observe { it.log }
    val confirmingRemoval by store.observe { it.isConfirmingRemoval }
    val backgroundRestricted by store.observe { it.isBackgroundRestricted }
    val connected by store.observe { it.isConnected }
    val installedVersion by store.observe { it.installedVersion }
    val update by store.observe { it.update }
    val storage by store.observe { it.hasStorageAccess }
    val chinaMirrors by store.observe { it.usesChinaMirrors }
    LifecycleResumeEffect(Unit) {
        store.send(LocalServerFeature.Action.Resumed)
        onPauseOrDispose {}
    }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        dragHandle = { OpenCodeSheetHandle() },
        shape = OpenCodeShape.sheetTop,
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                stringResource(R.string.system_local_server_title),
                style = OpenCodeTextStyles.title2,
                modifier = Modifier.semantics { heading() },
            )
            Text(stringResource(R.string.system_local_server_explanation), style = OpenCodeTextStyles.body, color = OpenCodeTheme.colors.secondaryText)
            StatusSection(status)
            Actions(status, connected, store::send)
            installedVersion?.let {
                Text(stringResource(R.string.system_local_server_version, it), style = OpenCodeTextStyles.footnote, color = OpenCodeTheme.colors.secondaryText)
            }
            val release = update
            if (release != null && status.isInstalled && status != LocalServerStatus.Starting) {
                OpenCodeSecondaryButton(
                    text = stringResource(R.string.system_local_server_update, release.version),
                    onClick = { store.send(LocalServerFeature.Action.UpdateTapped) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (status != LocalServerStatus.Unsupported) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .toggleable(
                            value = chinaMirrors,
                            role = Role.Switch,
                            onValueChange = { store.send(LocalServerFeature.Action.ChinaMirrorsToggled(it)) },
                        )
                        .heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(stringResource(R.string.system_local_server_china_mirrors), style = OpenCodeTextStyles.body)
                        Text(
                            stringResource(R.string.system_local_server_china_mirrors_note),
                            style = OpenCodeTextStyles.footnote,
                            color = OpenCodeTheme.colors.secondaryText,
                        )
                    }
                    Switch(checked = chinaMirrors, onCheckedChange = null)
                }
            }
            if (status != LocalServerStatus.Unsupported) {
                Text(
                    stringResource(if (storage) R.string.system_local_server_storage_on else R.string.system_local_server_storage_note),
                    style = OpenCodeTextStyles.footnote,
                    color = OpenCodeTheme.colors.secondaryText,
                )
                if (!storage) {
                    OpenCodeSecondaryButton(
                        text = stringResource(R.string.system_local_server_allow_storage),
                        onClick = { store.send(LocalServerFeature.Action.AllowStorageTapped) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            if (backgroundRestricted && status != LocalServerStatus.Unsupported) {
                Text(
                    stringResource(R.string.system_local_server_background_note),
                    style = OpenCodeTextStyles.footnote,
                    color = OpenCodeTheme.colors.secondaryText,
                )
                OpenCodeSecondaryButton(
                    text = stringResource(R.string.system_local_server_allow_background),
                    onClick = { store.send(LocalServerFeature.Action.AllowBackgroundTapped) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (status != LocalServerStatus.Unsupported) {
                OpenCodeSecondaryButton(
                    text = stringResource(if (log == null) R.string.system_local_server_show_log else R.string.system_local_server_hide_log),
                    onClick = { store.send(LocalServerFeature.Action.LogTapped) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            log?.let { LogBox(it) }
            if (status.isInstalled) {
                OpenCodeSecondaryButton(
                    text = stringResource(R.string.system_local_server_remove),
                    onClick = { store.send(LocalServerFeature.Action.RemoveTapped) },
                    role = OpenCodeButtonRole.Destructive,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
    if (confirmingRemoval) {
        OpenCodeAlertDialog(
            onDismissRequest = { store.send(LocalServerFeature.Action.RemoveCancelled) },
            title = { Text(stringResource(R.string.system_local_server_remove_title)) },
            text = { Text(stringResource(R.string.system_local_server_remove_message)) },
            confirmButton = {
                TextButton(onClick = { store.send(LocalServerFeature.Action.RemoveConfirmed) }) {
                    Text(stringResource(R.string.system_local_server_remove), color = OpenCodeTheme.colors.destructive)
                }
            },
            dismissButton = {
                TextButton(onClick = { store.send(LocalServerFeature.Action.RemoveCancelled) }) { Text(stringResource(CoreR.string.common_cancel)) }
            },
        )
    }
}

@Composable
private fun StatusSection(status: LocalServerStatus) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(statusText(status), style = OpenCodeTextStyles.headline)
        statusDetail(status)?.let { Text(it, style = OpenCodeTextStyles.footnote, color = OpenCodeTheme.colors.secondaryText) }
        when (status) {
            is LocalServerStatus.Installing -> {
                val fraction = status.fraction
                if (fraction == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                else LinearProgressIndicator(progress = { fraction.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
            }
            LocalServerStatus.Starting -> LinearProgressIndicator(Modifier.fillMaxWidth())
            else -> {}
        }
    }
}

@Composable
private fun statusText(status: LocalServerStatus): String = when (status) {
    LocalServerStatus.Unsupported -> stringResource(R.string.system_local_server_status_unsupported)
    LocalServerStatus.NotInstalled -> stringResource(R.string.system_local_server_status_not_installed)
    is LocalServerStatus.Installing -> when (status.step) {
        LocalServerInstallStep.downloadingSystem -> stringResource(R.string.system_local_server_step_downloading_system)
        LocalServerInstallStep.unpackingSystem -> stringResource(R.string.system_local_server_step_unpacking_system)
        LocalServerInstallStep.downloadingOpenCode -> stringResource(R.string.system_local_server_step_downloading_opencode)
        LocalServerInstallStep.installingPackages -> stringResource(R.string.system_local_server_step_installing_packages)
    }
    LocalServerStatus.Stopped -> stringResource(R.string.system_local_server_status_stopped)
    LocalServerStatus.Starting -> stringResource(R.string.system_local_server_status_starting)
    is LocalServerStatus.Running -> stringResource(R.string.system_local_server_status_running, status.server.host)
    is LocalServerStatus.Failed -> failureText(status.failure)
}

@Composable
private fun failureText(failure: LocalServerFailure): String = when (failure) {
    LocalServerFailure.download -> stringResource(R.string.system_local_server_error_download)
    LocalServerFailure.storage -> stringResource(R.string.system_local_server_error_storage)
    LocalServerFailure.packages -> stringResource(R.string.system_local_server_error_packages)
    LocalServerFailure.start -> stringResource(R.string.system_local_server_error_start)
    LocalServerFailure.other -> stringResource(R.string.system_local_server_error_other)
}

@Composable
private fun statusDetail(status: LocalServerStatus): String? = when (status) {
    LocalServerStatus.NotInstalled -> stringResource(R.string.system_local_server_size_note)
    is LocalServerStatus.Failed -> stringResource(R.string.system_local_server_error_log_hint)
    is LocalServerStatus.Running -> status.updateFailure?.let { failureText(it) }
    else -> null
}

@Composable
private fun Actions(status: LocalServerStatus, connected: Boolean, send: (LocalServerFeature.Action) -> Unit) {
    val full = Modifier.fillMaxWidth()
    when (status) {
        LocalServerStatus.Unsupported -> {}
        LocalServerStatus.NotInstalled ->
            OpenCodePrimaryButton(stringResource(R.string.system_local_server_install), { send(LocalServerFeature.Action.InstallTapped) }, full)
        is LocalServerStatus.Installing, LocalServerStatus.Starting ->
            OpenCodeSecondaryButton(stringResource(CoreR.string.common_cancel), { send(LocalServerFeature.Action.StopTapped) }, full)
        LocalServerStatus.Stopped ->
            OpenCodePrimaryButton(stringResource(R.string.system_local_server_start), { send(LocalServerFeature.Action.StartTapped) }, full)
        is LocalServerStatus.Running -> Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (!connected) OpenCodePrimaryButton(stringResource(R.string.system_local_server_connect), { send(LocalServerFeature.Action.ConnectTapped) }, full)
            OpenCodeSecondaryButton(stringResource(R.string.system_local_server_stop), { send(LocalServerFeature.Action.StopTapped) }, full)
        }
        is LocalServerStatus.Failed ->
            OpenCodePrimaryButton(
                stringResource(R.string.system_local_server_try_again),
                { send(if (status.installed) LocalServerFeature.Action.StartTapped else LocalServerFeature.Action.InstallTapped) },
                full,
            )
    }
}

@Composable
private fun LogBox(text: String) {
    val shape = RoundedCornerShape(OpenCodeRadius.fill)
    Box(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 120.dp, max = 320.dp)
            .background(OpenCodeSurfaces.neutralFill, shape)
            .openCodeHairline(shape)
            .verticalScroll(rememberScrollState(), reverseScrolling = true)
            .horizontalScroll(rememberScrollState())
            .padding(12.dp),
    ) {
        Text(
            text.ifEmpty { "…" },
            fontFamily = OpenCodeFonts.monospace,
            fontSize = 11.sp,
            lineHeight = 15.sp,
            color = OpenCodeTheme.colors.secondaryText,
        )
    }
}
