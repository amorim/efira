package com.efira.app.remotemodem

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.core.Settings
import com.efira.app.speedtest.LocalNetwork
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.LocalNetworkPermission
import com.efira.app.ui.components.pressable
import com.efira.app.ui.components.rememberLocalNetworkPermission
import com.efira.app.ui.settings.BtnKind
import com.efira.app.ui.settings.BtnSize
import com.efira.app.ui.settings.FieldError
import com.efira.app.ui.settings.FieldLabel
import com.efira.app.ui.settings.RowHint
import com.efira.app.ui.settings.Segment
import com.efira.app.ui.settings.Segmented
import com.efira.app.ui.settings.SetBadge
import com.efira.app.ui.settings.SetButton
import com.efira.app.ui.settings.SetDialog
import com.efira.app.ui.settings.SetInput
import com.efira.app.ui.settings.SettingsGroup
import com.efira.app.ui.settings.SettingsRow
import com.efira.app.ui.settings.Text
import com.efira.app.ui.settings.plain
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.flow.StateFlow

/**
 * Isolated Settings section for managing multiple wireless/TCP remote modems (Qualcomm & MediaTek).
 * Mounted from `SettingsScreen.kt` via a single call so upstream merges stay minimal.
 */
@Composable
fun RemoteModemSettingsGroup(
    settings: Settings,
    statusFlow: StateFlow<RemoteModemStatus>,
) {
    val devices by settings.remoteDevices.state.collectAsStateWithLifecycle()
    val activeId by settings.activeRemoteDeviceId.state.collectAsStateWithLifecycle()
    val status by statusFlow.collectAsStateWithLifecycle()
    val activeDevice = remember(devices, activeId) { activeId?.let { id -> devices.firstOrNull { it.id == id } } }
    val localNetwork = rememberLocalNetworkPermission()
    val showLocalNetworkPrompt = !localNetwork.allowed && (status.localNetworkBlocked || devices.any { LocalNetwork.localHost(it.host) })

    var editing by remember { mutableStateOf<DeviceEditorState?>(null) }

    SettingsGroup(
        title = stringResource(R.string.remote_group),
        action = {
            if (activeDevice != null) {
                val badge = when {
                    status.connected -> stringResource(R.string.remote_status_live)
                    status.localNetworkBlocked -> stringResource(R.string.remote_status_blocked)
                    status.connecting -> stringResource(R.string.remote_status_connecting)
                    else -> stringResource(R.string.remote_status_offline)
                }
                SetBadge(badge, outline = !status.connected)
            }
            SetButton(
                text = stringResource(R.string.remote_add),
                onClick = { editing = DeviceEditorState(existing = null) },
                kind = BtnKind.OUTLINE,
                size = BtnSize.SM,
                icon = R.drawable.ic_plus,
            )
        },
    ) {
        if (showLocalNetworkPrompt) {
            LocalNetworkPermissionRow(localNetwork)
        }
        if (devices.isEmpty()) {
            SettingsRow(
                title = stringResource(R.string.remote_empty_title),
                description = plain(stringResource(R.string.remote_empty_hint)),
                onClick = { editing = DeviceEditorState(existing = null) },
                icon = R.drawable.ic_antenna,
            )
        } else {
            val localActive = activeDevice == null
            SettingsRow(
                title = stringResource(R.string.remote_local_title),
                description = plain(stringResource(R.string.remote_local_hint)),
                onClick = { if (!localActive) settings.activeRemoteDeviceId.set(null) },
                icon = R.drawable.ic_phone,
                trailing = {
                    if (localActive) {
                        AppIcon(R.drawable.ic_check, tint = appColors.primary, size = 18.dp)
                    }
                },
            )
            for (device in devices) {
                val selected = activeDevice?.id == device.id
                val subtitle = if (selected) {
                    "${device.type.label} · ${status.statusLine(device.endpoint)}"
                } else {
                    "${device.type.label} · ${device.endpoint}"
                }
                SettingsRow(
                    title = device.name,
                    description = plain(subtitle),
                    onClick = {
                        if (selected) {
                            settings.activeRemoteDeviceId.set(null)
                        } else {
                            settings.activeRemoteDeviceId.set(device.id)
                            if (LocalNetwork.localHost(device.host) && !localNetwork.allowed) {
                                localNetwork.request()
                            }
                        }
                    },
                    icon = R.drawable.ic_antenna,
                    trailing = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            if (selected) {
                                StatusDot(connected = status.connected, connecting = status.connecting, size = 8.dp)
                            }
                            SetButton(
                                text = null,
                                onClick = { editing = DeviceEditorState(existing = device) },
                                kind = BtnKind.GHOST,
                                size = BtnSize.ICON_SM,
                                icon = R.drawable.ic_edit,
                                description = stringResource(R.string.remote_edit_desc),
                            )
                            SetButton(
                                text = null,
                                onClick = {
                                    if (selected) settings.activeRemoteDeviceId.set(null)
                                    settings.remoteDevices.set(devices.filterNot { it.id == device.id })
                                },
                                kind = BtnKind.GHOST,
                                size = BtnSize.ICON_SM,
                                icon = R.drawable.ic_delete,
                                description = stringResource(R.string.remote_delete_desc),
                            )
                        }
                    },
                )
            }
        }
    }

    editing?.let { state ->
        RemoteDeviceDialog(
            existing = state.existing,
            onDismiss = { editing = null },
            onSave = { saved ->
                val next = if (state.existing == null) {
                    devices + saved
                } else {
                    devices.map { if (it.id == saved.id) saved else it }
                }
                settings.remoteDevices.set(next)
                editing = null
                if (LocalNetwork.localHost(saved.host) && !localNetwork.allowed) {
                    localNetwork.request()
                }
            },
            onDelete = state.existing?.let { target ->
                {
                    if (activeId == target.id) settings.activeRemoteDeviceId.set(null)
                    settings.remoteDevices.set(devices.filterNot { it.id == target.id })
                    editing = null
                }
            },
        )
    }
}

private class DeviceEditorState(val existing: RemoteDevice?)

@Composable
private fun RemoteDeviceDialog(
    existing: RemoteDevice?,
    onDismiss: () -> Unit,
    onSave: (RemoteDevice) -> Unit,
    onDelete: (() -> Unit)?,
) {
    var name by remember(existing) { mutableStateOf(existing?.name.orEmpty()) }
    var type by remember(existing) { mutableStateOf(existing?.type ?: RemoteDeviceType.QUALCOMM) }
    var host by remember(existing) { mutableStateOf(existing?.host.orEmpty()) }
    var portText by remember(existing) {
        mutableStateOf((existing?.port ?: RemoteDeviceType.QUALCOMM.defaultPort).toString())
    }
    var triedSubmit by remember { mutableStateOf(false) }

    val cleanedName = name.trim()
    val cleanedHost = host.trim()
    val parsedPort = RemoteDevice.parsePort(portText)
    val nameValid = cleanedName.isNotEmpty()
    val hostValid = RemoteDevice.validHost(cleanedHost)
    val portValid = parsedPort != null
    val allValid = nameValid && hostValid && portValid

    fun submit() {
        triedSubmit = true
        if (!allValid) return
        val saved = RemoteDevice(
            id = existing?.id ?: java.util.UUID.randomUUID().toString(),
            name = cleanedName,
            type = type,
            host = cleanedHost,
            port = parsedPort!!,
        )
        onSave(saved)
    }

    SetDialog(
        title = stringResource(if (existing == null) R.string.remote_add_device_title else R.string.remote_edit_device),
        description = null,
        onDismiss = onDismiss,
        footer = {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (onDelete != null) {
                    SetButton(
                        text = stringResource(R.string.remote_delete),
                        onClick = onDelete,
                        kind = BtnKind.DESTRUCTIVE_GHOST,
                    )
                }
                Box(Modifier.weight(1f))
                SetButton(
                    text = stringResource(R.string.remote_cancel),
                    onClick = onDismiss,
                    kind = BtnKind.OUTLINE,
                )
                SetButton(
                    text = stringResource(R.string.remote_save),
                    onClick = ::submit,
                    kind = BtnKind.PRIMARY,
                )
            }
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            FieldLabel(stringResource(R.string.remote_field_name))
            SetInput(
                value = name,
                onChange = { name = it },
                autoFocus = existing == null,
                placeholder = "Nighthawk M1",
                imeAction = ImeAction.Next,
            )
            if (triedSubmit && !nameValid) {
                FieldError(stringResource(R.string.remote_err_name))
            } else {
                RowHint(plain(stringResource(R.string.remote_field_name_hint)))
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            FieldLabel(stringResource(R.string.remote_field_type))
            Segmented(
                options = listOf(
                    Segment(RemoteDeviceType.QUALCOMM, RemoteDeviceType.QUALCOMM.label),
                    Segment(RemoteDeviceType.MEDIATEK, RemoteDeviceType.MEDIATEK.label),
                ),
                value = type,
                onChange = { nextType ->
                    val currentPort = portText.trim().toIntOrNull()
                    if (portText.isBlank() || currentPort == type.defaultPort) {
                        portText = nextType.defaultPort.toString()
                    }
                    type = nextType
                },
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    FieldLabel(stringResource(R.string.remote_field_host))
                    SetInput(
                        value = host,
                        onChange = { host = it },
                        placeholder = if (type == RemoteDeviceType.QUALCOMM) "192.168.40.1" else "192.168.91.1",
                        imeAction = ImeAction.Next,
                    )
                }
                Column(Modifier.width(96.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    FieldLabel(stringResource(R.string.remote_field_port))
                    SetInput(
                        value = portText,
                        onChange = { portText = it.filter { ch -> ch.isDigit() }.take(5) },
                        placeholder = type.defaultPort.toString(),
                        keyboardType = KeyboardType.Number,
                        imeAction = ImeAction.Done,
                        onAction = ::submit,
                    )
                }
            }
            if (triedSubmit && !hostValid) {
                FieldError(stringResource(R.string.remote_err_host))
            } else if (triedSubmit && !portValid) {
                FieldError(stringResource(R.string.remote_err_port))
            }
            val hint = when (type) {
                RemoteDeviceType.QUALCOMM -> stringResource(
                    R.string.remote_hint_qualcomm,
                    parsedPort?.toString() ?: RemoteDeviceType.QUALCOMM.defaultPort.toString(),
                )
                RemoteDeviceType.MEDIATEK -> stringResource(R.string.remote_hint_mediatek)
            }
            RowHint(plain(hint))
        }
    }
}

/**
 * Compact, tappable header pill showing the currently selected modem (a remote device's user-chosen name with live
 * status dot, or "This device" when remote devices exist). Tapping opens [RemoteDevicePickerDialog] so the user can
 * switch devices right from the top header of Live Data, Map, Info, or Forcing.
 */
@Composable
fun RemoteDeviceHeaderBadge(
    name: String,
    connected: Boolean,
    connecting: Boolean,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    isLocal: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    val colors = appColors
    val shape = RoundedCornerShape(999.dp)
    Row(
        modifier
            .widthIn(max = if (compact) 136.dp else 172.dp)
            .clip(shape)
            .background(colors.muted)
            .border(0.75.dp, colors.border, shape)
            .then(
                if (onClick != null) Modifier.pressable(onClick, shape = shape, pressedScale = 0.96f) else Modifier,
            )
            .padding(horizontal = if (compact) 5.dp else 6.5.dp, vertical = if (compact) 1.dp else 1.5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (isLocal) {
            AppIcon(R.drawable.ic_phone, tint = colors.mutedForeground, size = if (compact) 10.dp else 11.dp)
        } else {
            StatusDot(connected = connected, connecting = connecting, size = if (compact) 6.dp else 6.5.dp)
        }
        Text(
            name,
            style = AppType.xs.copy(
                fontSize = if (compact) 10.5.sp else 11.sp,
                lineHeight = if (compact) 13.sp else 14.sp,
                fontWeight = FontWeight(600),
            ),
            color = if (isLocal) colors.mutedForeground else colors.foreground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (onClick != null) {
            AppIcon(
                R.drawable.ic_unfold_more,
                tint = colors.mutedForeground,
                size = if (compact) 10.dp else 11.dp,
            )
        }
    }
}

/**
 * Self-contained top-header device switcher: renders [RemoteDeviceHeaderBadge] whenever at least one remote device is
 * saved (or active) and opens [RemoteDevicePickerDialog] on tap.
 */
@Composable
fun RemoteDeviceSwitcher(
    devices: List<RemoteDevice>,
    activeId: String?,
    status: RemoteModemStatus,
    onSelect: (String?) -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    if (devices.isEmpty()) return
    val active = remember(devices, activeId) { activeId?.let { id -> devices.firstOrNull { it.id == id } } }
    val localNetwork = rememberLocalNetworkPermission()
    var open by remember { mutableStateOf(false) }

    RemoteDeviceHeaderBadge(
        name = active?.name ?: stringResource(R.string.remote_local_title),
        connected = status.connected,
        connecting = status.connecting,
        modifier = modifier,
        compact = compact,
        isLocal = active == null,
        onClick = { open = true },
    )

    if (open) {
        RemoteDevicePickerDialog(
            devices = devices,
            activeId = active?.id,
            status = status,
            localNetwork = localNetwork,
            onPick = { picked ->
                open = false
                onSelect(picked)
                val target = picked?.let { id -> devices.firstOrNull { it.id == id } }
                if (target != null && LocalNetwork.localHost(target.host) && !localNetwork.allowed) {
                    localNetwork.request()
                }
            },
            onDismiss = { open = false },
        )
    }
}

@Composable
fun RemoteDevicePickerDialog(
    devices: List<RemoteDevice>,
    activeId: String?,
    status: RemoteModemStatus,
    onPick: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    val localNetwork = rememberLocalNetworkPermission()
    RemoteDevicePickerDialog(devices, activeId, status, localNetwork, onPick, onDismiss)
}

@Composable
private fun RemoteDevicePickerDialog(
    devices: List<RemoteDevice>,
    activeId: String?,
    status: RemoteModemStatus,
    localNetwork: LocalNetworkPermission,
    onPick: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    val showLocalNetworkPrompt = !localNetwork.allowed && (status.localNetworkBlocked || devices.any { LocalNetwork.localHost(it.host) })
    SetDialog(
        title = stringResource(R.string.remote_picker_title),
        description = stringResource(R.string.remote_picker_desc),
        onDismiss = onDismiss,
        footer = {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                SetButton(
                    text = stringResource(R.string.remote_cancel),
                    onClick = onDismiss,
                    kind = BtnKind.OUTLINE,
                )
            }
        },
    ) {
        com.efira.app.ui.settings.CardRows {
            if (showLocalNetworkPrompt) {
                LocalNetworkPermissionRow(localNetwork)
            }
            val localActive = activeId == null
            SettingsRow(
                title = stringResource(R.string.remote_local_title),
                description = plain(stringResource(R.string.remote_local_hint)),
                onClick = { onPick(null) },
                icon = R.drawable.ic_phone,
                trailing = {
                    if (localActive) {
                        AppIcon(R.drawable.ic_check, tint = appColors.primary, size = 18.dp)
                    }
                },
            )
            for (device in devices) {
                val selected = activeId == device.id
                val subtitle = if (selected) {
                    "${device.type.label} · ${status.statusLine(device.endpoint)}"
                } else {
                    "${device.type.label} · ${device.endpoint}"
                }
                SettingsRow(
                    title = device.name,
                    description = plain(subtitle),
                    onClick = { onPick(device.id) },
                    icon = R.drawable.ic_antenna,
                    trailing = {
                        if (selected) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                StatusDot(connected = status.connected, connecting = status.connecting, size = 8.dp)
                                AppIcon(R.drawable.ic_check, tint = appColors.primary, size = 18.dp)
                            }
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun LocalNetworkPermissionRow(localNetwork: LocalNetworkPermission) {
    SettingsRow(
        title = stringResource(R.string.remote_local_network_title),
        description = plain(stringResource(R.string.remote_local_network_hint)),
        icon = R.drawable.ic_alert_circle,
        trailing = {
            SetButton(
                text = stringResource(if (localNetwork.permanentlyDenied) R.string.modem_permission_settings else R.string.modem_permission_button),
                onClick = { localNetwork.allowOrOpenSettings() },
                kind = BtnKind.OUTLINE,
                size = BtnSize.SM,
            )
        },
    )
}

@Composable
private fun StatusDot(connected: Boolean, connecting: Boolean, size: androidx.compose.ui.unit.Dp) {
    val colors = appColors
    val tint = when {
        connected -> colors.emerald
        connecting -> colors.amber
        else -> colors.destructive
    }
    Box(Modifier.size(size).clip(CircleShape).background(tint))
}
