package com.lanremote.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lanremote.app.BuildConfig
import com.lanremote.app.R
import com.lanremote.app.controller.SavedDevice
import com.lanremote.app.net.DiscoveredPeer
import com.lanremote.app.proto.Platform
import com.lanremote.app.proto.RcProtoConstants
import com.lanremote.app.ui.theme.Amber400
import com.lanremote.app.ui.theme.Blue500
import com.lanremote.app.ui.theme.Cyan400
import com.lanremote.app.ui.theme.Emerald500
import com.lanremote.app.ui.theme.Rose500

@Composable
fun ConnectionsScreen(
    savedDevices: List<SavedDevice>,
    discoveredPeers: List<DiscoveredPeer>,
    localIp: String,
    onConnect: (host: String, port: Int, pin: String, useTls: Boolean, expectedFp: String?) -> Unit,
    onSaveDevice: (id: String?, alias: String, host: String, port: Int, pin: String, useTls: Boolean) -> Unit,
    onTogglePin: (id: String) -> Unit,
    onDeleteDevice: (id: String) -> Unit,
    onGoToDiscover: () -> Unit
) {
    var showAddDialog by remember { mutableStateOf(false) }
    var editingDevice by remember { mutableStateOf<SavedDevice?>(null) }

    val peersById = remember(discoveredPeers) {
        discoveredPeers.associateBy { it.beacon.deviceId }
    }
    val peersByAddr = remember(discoveredPeers) {
        discoveredPeers.associateBy { "${it.ip}:${it.beacon.tcpPort}" }
    }

    val pinnedDevices = remember(savedDevices) { savedDevices.filter { it.pinned } }
    val recentDevices = remember(savedDevices) { savedDevices.filter { !it.pinned } }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        contentPadding = PaddingValues(top = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.connections_title),
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = stringResource(R.string.connections_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    FilledTonalButton(
                        onClick = { showAddDialog = true },
                        colors = androidx.compose.material3.ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.primary
                        ),
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Add,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.connections_add),
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }

                // Compact status strip: local LAN IP + version tag
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(999.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(Emerald500)
                            )
                            Text(
                                text = stringResource(R.string.label_local_ip, localIp),
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    Surface(
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
                        shape = RoundedCornerShape(999.dp)
                    ) {
                        Text(
                            text = "v${BuildConfig.VERSION_NAME} (#${BuildConfig.VERSION_CODE})",
                            color = MaterialTheme.colorScheme.primary,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }
            }
        }

        if (savedDevices.isEmpty()) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp, vertical = 32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(60.dp)
                                .clip(RoundedCornerShape(18.dp))
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = AppIcons.Devices,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(30.dp)
                            )
                        }
                        Text(
                            text = stringResource(R.string.connections_empty_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = stringResource(R.string.connections_empty_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Button(
                                onClick = onGoToDiscover,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(44.dp),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Text(
                                    text = stringResource(R.string.connections_go_discover),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            OutlinedButton(
                                onClick = { showAddDialog = true },
                                modifier = Modifier
                                    .weight(1f)
                                    .height(44.dp),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Text(
                                    text = stringResource(R.string.connections_add_manual),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }
        } else {
            if (pinnedDevices.isNotEmpty()) {
                item {
                    SectionHeader(
                        title = stringResource(R.string.connections_section_pinned),
                        count = pinnedDevices.size
                    )
                }
                items(pinnedDevices, key = { "pin_${it.id}" }) { device ->
                    val livePeer = peersById[device.id] ?: peersByAddr["${device.host}:${device.port}"]
                    SavedDeviceCard(
                        device = device,
                        livePeer = livePeer,
                        onConnect = {
                            val targetHost = livePeer?.ip ?: device.host
                            val targetPort = livePeer?.beacon?.tcpPort ?: device.port
                            val targetFp = (livePeer?.beacon?.certFingerprint?.takeIf { it.isNotBlank() }
                                ?: device.fingerprint.takeIf { it.isNotBlank() })
                            onConnect(targetHost, targetPort, device.pin, device.useTls, targetFp)
                        },
                        onTogglePin = { onTogglePin(device.id) },
                        onEdit = { editingDevice = device },
                        onDelete = { onDeleteDevice(device.id) }
                    )
                }
            }

            if (recentDevices.isNotEmpty()) {
                item {
                    SectionHeader(
                        title = stringResource(R.string.connections_section_recent),
                        count = recentDevices.size
                    )
                }
                items(recentDevices, key = { "rec_${it.id}" }) { device ->
                    val livePeer = peersById[device.id] ?: peersByAddr["${device.host}:${device.port}"]
                    SavedDeviceCard(
                        device = device,
                        livePeer = livePeer,
                        onConnect = {
                            val targetHost = livePeer?.ip ?: device.host
                            val targetPort = livePeer?.beacon?.tcpPort ?: device.port
                            val targetFp = (livePeer?.beacon?.certFingerprint?.takeIf { it.isNotBlank() }
                                ?: device.fingerprint.takeIf { it.isNotBlank() })
                            onConnect(targetHost, targetPort, device.pin, device.useTls, targetFp)
                        },
                        onTogglePin = { onTogglePin(device.id) },
                        onEdit = { editingDevice = device },
                        onDelete = { onDeleteDevice(device.id) }
                    )
                }
            }
        }
    }

    if (showAddDialog) {
        DeviceEditDialog(
            title = stringResource(R.string.connections_dialog_add_title),
            initial = null,
            confirmLabel = stringResource(R.string.action_save_connect),
            onDismiss = { showAddDialog = false },
            onConfirm = { alias, host, port, pin, useTls ->
                showAddDialog = false
                onSaveDevice(null, alias, host, port, pin, useTls)
                onConnect(host, port, pin, useTls, null)
            }
        )
    }

    editingDevice?.let { target ->
        DeviceEditDialog(
            title = stringResource(R.string.connections_dialog_edit_title),
            initial = target,
            confirmLabel = stringResource(R.string.action_save),
            onDismiss = { editingDevice = null },
            onConfirm = { alias, host, port, pin, useTls ->
                editingDevice = null
                onSaveDevice(target.id, alias, host, port, pin, useTls)
            }
        )
    }
}

@Composable
private fun SectionHeader(title: String, count: Int) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            text = count.toString(),
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun SavedDeviceCard(
    device: SavedDevice,
    livePeer: DiscoveredPeer?,
    onConnect: () -> Unit,
    onTogglePin: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val isWindows = device.platform == Platform.WINDOWS ||
        livePeer?.beacon?.platform.equals("windows", ignoreCase = true)
    val accentColor = if (isWindows) Blue500 else Emerald500
    val isOnline = livePeer != null
    val effectiveHost = livePeer?.ip ?: device.host
    val ipChanged = livePeer != null && livePeer.ip != device.host

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(
            width = 1.dp,
            color = if (isOnline) Emerald500.copy(alpha = 0.35f) else MaterialTheme.colorScheme.outlineVariant
        ),
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // Platform icon badge
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(13.dp))
                        .background(accentColor.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (isWindows) AppIcons.Laptop else AppIcons.Phone,
                        contentDescription = null,
                        tint = accentColor,
                        modifier = Modifier.size(22.dp)
                    )
                    if (isOnline) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(4.dp)
                                .size(9.dp)
                                .clip(CircleShape)
                                .background(Emerald500)
                        )
                    }
                }

                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = device.displayName,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (device.pinned) {
                            Icon(
                                imageVector = AppIcons.Pin,
                                contentDescription = null,
                                tint = Amber400,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                        if (isOnline) {
                            StatusPill(
                                text = stringResource(R.string.label_online),
                                color = Emerald500
                            )
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "$effectiveHost:${livePeer?.beacon?.tcpPort ?: device.port}",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (device.useTls) {
                            Icon(
                                imageVector = AppIcons.Lock,
                                contentDescription = null,
                                tint = Cyan400,
                                modifier = Modifier.size(12.dp)
                            )
                        }
                    }

                    if (ipChanged) {
                        Text(
                            text = stringResource(R.string.connections_ip_updated, livePeer!!.ip),
                            style = MaterialTheme.typography.labelSmall,
                            color = Cyan400
                        )
                    } else if (device.lastConnectedAt > 0L) {
                        Text(
                            text = formatRelativeTime(device.lastConnectedAt),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Box {
                    IconButton(
                        onClick = { menuExpanded = true },
                        modifier = Modifier.size(34.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.MoreVert,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false }
                    ) {
                        DropdownMenuItem(
                            text = {
                                Text(
                                    stringResource(
                                        if (device.pinned) R.string.action_unpin else R.string.action_pin
                                    )
                                )
                            },
                            leadingIcon = {
                                Icon(AppIcons.Pin, contentDescription = null, modifier = Modifier.size(18.dp))
                            },
                            onClick = {
                                menuExpanded = false
                                onTogglePin()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.action_edit)) },
                            leadingIcon = {
                                Icon(Icons.Filled.Edit, contentDescription = null, modifier = Modifier.size(18.dp))
                            },
                            onClick = {
                                menuExpanded = false
                                onEdit()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.action_delete), color = Rose500) },
                            leadingIcon = {
                                Icon(
                                    Icons.Filled.Delete,
                                    contentDescription = null,
                                    tint = Rose500,
                                    modifier = Modifier.size(18.dp)
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onDelete()
                            }
                        )
                    }
                }
            }

            Button(
                onClick = onConnect,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(42.dp),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text(
                    text = stringResource(R.string.action_reconnect),
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}

@Composable
internal fun StatusPill(text: String, color: Color) {
    Surface(
        color = color.copy(alpha = 0.16f),
        shape = RoundedCornerShape(999.dp)
    ) {
        Text(
            text = text,
            color = color,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
        )
    }
}

@Composable
private fun DeviceEditDialog(
    title: String,
    initial: SavedDevice?,
    confirmLabel: String,
    onDismiss: () -> Unit,
    onConfirm: (alias: String, host: String, port: Int, pin: String, useTls: Boolean) -> Unit
) {
    var alias by remember(initial) { mutableStateOf(initial?.customAlias ?: initial?.name.orEmpty()) }
    var host by remember(initial) { mutableStateOf(initial?.host.orEmpty()) }
    var portText by remember(initial) {
        mutableStateOf((initial?.port ?: RcProtoConstants.DEFAULT_TCP_PORT).toString())
    }
    var pin by remember(initial) { mutableStateOf(initial?.pin.orEmpty()) }
    var useTls by remember(initial) { mutableStateOf(initial?.useTls ?: true) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = alias,
                    onValueChange = { alias = it },
                    label = { Text(stringResource(R.string.field_alias)) },
                    placeholder = { Text(stringResource(R.string.field_alias_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = host,
                        onValueChange = { host = it },
                        label = { Text(stringResource(R.string.field_host)) },
                        placeholder = { Text(stringResource(R.string.field_host_hint)) },
                        singleLine = true,
                        modifier = Modifier.weight(2f)
                    )
                    OutlinedTextField(
                        value = portText,
                        onValueChange = { portText = it.filter(Char::isDigit) },
                        label = { Text(stringResource(R.string.field_port)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                }
                OutlinedTextField(
                    value = pin,
                    onValueChange = { pin = it },
                    label = { Text(stringResource(R.string.field_pin)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.label_tls_recommended),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f)
                    )
                    Switch(checked = useTls, onCheckedChange = { useTls = it })
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val parsedPort = portText.toIntOrNull() ?: RcProtoConstants.DEFAULT_TCP_PORT
                    onConfirm(alias.trim(), host.trim(), parsedPort, pin.trim(), useTls)
                },
                enabled = host.isNotBlank()
            ) {
                Text(confirmLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}

@Composable
private fun formatRelativeTime(timestampMs: Long): String {
    val diffSec = ((System.currentTimeMillis() - timestampMs) / 1000L).coerceAtLeast(0L)
    return when {
        diffSec < 60 -> stringResource(R.string.time_just_now)
        diffSec < 3600 -> stringResource(R.string.time_minutes_ago, (diffSec / 60).toInt())
        diffSec < 86400 -> stringResource(R.string.time_hours_ago, (diffSec / 3600).toInt())
        else -> stringResource(R.string.time_days_ago, (diffSec / 86400).toInt())
    }
}
