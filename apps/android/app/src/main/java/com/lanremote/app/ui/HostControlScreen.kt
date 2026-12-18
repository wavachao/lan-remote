package com.lanremote.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lanremote.app.BuildConfig
import com.lanremote.app.R
import com.lanremote.app.host.HostUiState
import com.lanremote.app.proto.RcProtoConstants
import com.lanremote.app.security.RcSecurity
import com.lanremote.app.ui.theme.Amber400
import com.lanremote.app.ui.theme.Cyan400
import com.lanremote.app.ui.theme.Emerald500
import com.lanremote.app.ui.theme.Rose500

data class HostPermissionsStatus(
    val notificationsGranted: Boolean = false,
    val audioGranted: Boolean = false,
    val batteryOptIgnored: Boolean = false,
    val storageGranted: Boolean = false
)

@Composable
fun HostControlScreen(
    hostState: HostUiState,
    initialPort: Int,
    initialPin: String,
    initialUseTls: Boolean,
    autoStartOnBoot: Boolean,
    accessibilityEnabled: Boolean,
    permissionsStatus: HostPermissionsStatus,
    deviceFingerprint: String,
    localIp: String,
    onToggleAutoStartOnBoot: (Boolean) -> Unit,
    onStartHost: (port: Int, pin: String, useTls: Boolean) -> Unit,
    onStopHost: () -> Unit,
    onGrantAllPermissions: () -> Unit,
    onRequestMediaProjection: () -> Unit,
    onRequestBatteryExemption: () -> Unit,
    onRequestAllFilesAccess: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenAppDetailsSettings: () -> Unit
) {
    val context = LocalContext.current
    val copiedToast = stringResource(R.string.copied_toast)
    var portText by rememberSaveable { mutableStateOf(initialPort.toString()) }
    var pinText by rememberSaveable { mutableStateOf(initialPin.ifBlank { RcSecurity.generatePin() }) }
    var useTls by rememberSaveable { mutableStateOf(initialUseTls) }

    val readyCount = listOf(
        hostState.hasMediaProjection,
        accessibilityEnabled,
        permissionsStatus.notificationsGranted,
        permissionsStatus.audioGranted,
        permissionsStatus.batteryOptIgnored,
        permissionsStatus.storageGranted
    ).count { it }

    fun copyText(text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText("lan-remote", text))
        Toast.makeText(context, copiedToast, Toast.LENGTH_SHORT).show()
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        contentPadding = PaddingValues(top = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.host_title),
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold
                    )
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
                Text(
                    text = stringResource(R.string.host_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // Main Host Control Card
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(
                    width = 1.dp,
                    color = if (hostState.isRunning) Emerald500.copy(alpha = 0.4f) else MaterialTheme.colorScheme.outlineVariant
                ),
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(
                                    if (hostState.isRunning) R.string.host_running else R.string.host_stopped
                                ),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = if (hostState.isRunning) Emerald500 else MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = if (hostState.isRunning) {
                                    stringResource(R.string.host_connected_count, hostState.connectedPeers.size)
                                } else {
                                    stringResource(R.string.host_config_hint)
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        StatusPill(
                            text = stringResource(
                                if (hostState.isRunning) R.string.label_online else R.string.label_offline
                            ),
                            color = if (hostState.isRunning) Emerald500 else Amber400
                        )
                    }

                    if (hostState.isRunning) {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                // Address row with copy button
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = stringResource(R.string.host_address_label),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        Text(
                                            text = "${hostState.localIp}:${hostState.port}",
                                            style = MaterialTheme.typography.titleSmall,
                                            fontFamily = FontFamily.Monospace,
                                            color = Cyan400
                                        )
                                    }
                                    IconButton(
                                        onClick = { copyText("${hostState.localIp}:${hostState.port}") },
                                        modifier = Modifier.size(34.dp)
                                    ) {
                                        Icon(
                                            imageVector = AppIcons.Copy,
                                            contentDescription = stringResource(R.string.action_copy),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }

                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                                // PIN row with copy button
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column {
                                        Text(
                                            text = stringResource(R.string.host_pin_label),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        Text(
                                            text = hostState.pin,
                                            fontSize = 28.sp,
                                            fontWeight = FontWeight.ExtraBold,
                                            fontFamily = FontFamily.Monospace,
                                            letterSpacing = 5.sp,
                                            color = Emerald500
                                        )
                                    }
                                    IconButton(
                                        onClick = { copyText(hostState.pin) },
                                        modifier = Modifier.size(34.dp)
                                    ) {
                                        Icon(
                                            imageVector = AppIcons.Copy,
                                            contentDescription = stringResource(R.string.action_copy),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }

                                // Compact fingerprint line
                                if (hostState.certFingerprint.isNotBlank()) {
                                    Text(
                                        text = "${stringResource(R.string.host_fingerprint_label)}: ${formatShortFingerprint(hostState.certFingerprint)}",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }

                        Button(
                            onClick = onStopHost,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Rose500,
                                contentColor = androidx.compose.ui.graphics.Color.White
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(46.dp),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.host_stop),
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedTextField(
                                value = portText,
                                onValueChange = { portText = it.filter(Char::isDigit) },
                                label = { Text(stringResource(R.string.host_port_label)) },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedTextField(
                                value = pinText,
                                onValueChange = { pinText = it },
                                label = { Text(stringResource(R.string.host_fixed_pin_label)) },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.weight(1.2f)
                            )
                            OutlinedButton(
                                onClick = { pinText = RcSecurity.generatePin() },
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 12.dp)
                            ) {
                                Text(stringResource(R.string.host_random_pin))
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.label_tls_recommended),
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f)
                            )
                            Switch(checked = useTls, onCheckedChange = { useTls = it })
                        }

                        Text(
                            text = "${stringResource(R.string.label_local_ip, localIp)} · ${formatShortFingerprint(deviceFingerprint)}",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )

                        Button(
                            onClick = {
                                val port = portText.toIntOrNull() ?: RcProtoConstants.DEFAULT_TCP_PORT
                                onStartHost(port, pinText.ifBlank { RcSecurity.generatePin() }, useTls)
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(46.dp),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.host_start),
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.host_boot_title),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = stringResource(R.string.host_boot_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(checked = autoStartOnBoot, onCheckedChange = onToggleAutoStartOnBoot)
                    }

                    hostState.lastError?.let { err ->
                        Text(
                            text = err,
                            style = MaterialTheme.typography.bodySmall,
                            color = Rose500
                        )
                    }
                }
            }
        }

        // Connected controllers card (when active)
        if (hostState.connectedPeers.isNotEmpty()) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.dp, Emerald500.copy(alpha = 0.3f)),
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.host_connected_peers_title, hostState.connectedPeers.size),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        hostState.connectedPeers.forEach { peer ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = peer.deviceName,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = peer.platform.name,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = Cyan400
                                )
                            }
                        }
                    }
                }
            }
        }

        // Permissions Checklist Card
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.host_permissions_title, readyCount),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        StatusPill(
                            text = stringResource(
                                if (readyCount == 6) R.string.host_permissions_ready else R.string.host_permissions_pending
                            ),
                            color = if (readyCount == 6) Emerald500 else Amber400
                        )
                    }

                    if (readyCount < 6) {
                        Button(
                            onClick = onGrantAllPermissions,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(44.dp),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.host_grant_all),
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    } else {
                        FilledTonalButton(
                            onClick = onGrantAllPermissions,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(40.dp),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text(stringResource(R.string.host_recheck_all))
                        }
                    }

                    PermissionChecklistRow(
                        title = stringResource(R.string.host_perm_screen_title),
                        subtitle = stringResource(
                            if (hostState.hasMediaProjection) R.string.host_perm_screen_ok else R.string.host_perm_screen_missing
                        ),
                        granted = hostState.hasMediaProjection,
                        actionLabel = stringResource(
                            if (hostState.hasMediaProjection) R.string.host_btn_refresh else R.string.host_btn_grant
                        ),
                        onAction = onRequestMediaProjection
                    )

                    PermissionChecklistRow(
                        title = stringResource(R.string.host_perm_a11y_title),
                        subtitle = stringResource(
                            if (accessibilityEnabled) R.string.host_perm_a11y_ok else R.string.host_perm_a11y_missing
                        ),
                        granted = accessibilityEnabled,
                        actionLabel = stringResource(R.string.host_btn_open),
                        onAction = onOpenAccessibilitySettings
                    )

                    if (!accessibilityEnabled) {
                        Surface(
                            color = Amber400.copy(alpha = 0.1f),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = stringResource(R.string.host_perm_restricted_title),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = Amber400
                                    )
                                    Text(
                                        text = stringResource(R.string.host_perm_restricted_desc),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                OutlinedButton(
                                    onClick = onOpenAppDetailsSettings,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    Text(
                                        text = stringResource(R.string.host_btn_app_info),
                                        style = MaterialTheme.typography.labelMedium
                                    )
                                }
                            }
                        }
                    }

                    PermissionChecklistRow(
                        title = stringResource(R.string.host_perm_battery_title),
                        subtitle = stringResource(
                            if (permissionsStatus.batteryOptIgnored) R.string.host_perm_battery_ok else R.string.host_perm_battery_missing
                        ),
                        granted = permissionsStatus.batteryOptIgnored,
                        actionLabel = stringResource(R.string.host_btn_open),
                        onAction = onRequestBatteryExemption
                    )

                    PermissionChecklistRow(
                        title = stringResource(R.string.host_perm_storage_title),
                        subtitle = stringResource(
                            if (permissionsStatus.storageGranted) R.string.host_perm_storage_ok else R.string.host_perm_storage_missing
                        ),
                        granted = permissionsStatus.storageGranted,
                        actionLabel = stringResource(R.string.host_btn_grant),
                        onAction = onRequestAllFilesAccess
                    )

                    val notifAndAudio = permissionsStatus.notificationsGranted && permissionsStatus.audioGranted
                    PermissionChecklistRow(
                        title = stringResource(R.string.host_perm_notif_audio_title),
                        subtitle = stringResource(
                            if (notifAndAudio) R.string.host_perm_notif_audio_ok else R.string.host_perm_notif_audio_missing
                        ),
                        granted = notifAndAudio,
                        actionLabel = stringResource(R.string.host_btn_grant),
                        onAction = onGrantAllPermissions
                    )
                }
            }
        }

        item { Spacer(modifier = Modifier.height(8.dp)) }
    }
}

@Composable
private fun PermissionChecklistRow(
    title: String,
    subtitle: String,
    granted: Boolean,
    actionLabel: String,
    onAction: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .background((if (granted) Emerald500 else Amber400).copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = if (granted) Icons.Filled.Check else Icons.Filled.Warning,
                contentDescription = null,
                tint = if (granted) Emerald500 else Amber400,
                modifier = Modifier.size(16.dp)
            )
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = if (granted) Emerald500 else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (!granted) {
            OutlinedButton(
                onClick = onAction,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text(
                    text = actionLabel,
                    style = MaterialTheme.typography.labelMedium
                )
            }
        }
    }
}

private fun formatShortFingerprint(fp: String): String {
    if (fp.length <= 23) return fp
    return "${fp.take(14)}…${fp.takeLast(8)}"
}
