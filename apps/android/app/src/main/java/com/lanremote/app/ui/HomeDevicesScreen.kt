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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lanremote.app.R
import com.lanremote.app.controller.SavedDevice
import com.lanremote.app.net.DiscoveredPeer
import com.lanremote.app.proto.RcProtoConstants
import com.lanremote.app.ui.theme.Blue500
import com.lanremote.app.ui.theme.Cyan400
import com.lanremote.app.ui.theme.Emerald500

@Composable
fun HomeDevicesScreen(
    discoveredPeers: List<DiscoveredPeer>,
    savedDevices: List<SavedDevice>,
    localIp: String,
    onConnect: (host: String, port: Int, pin: String, useTls: Boolean, expectedFp: String?) -> Unit
) {
    var hostIp by rememberSaveable { mutableStateOf("") }
    var portText by rememberSaveable { mutableStateOf(RcProtoConstants.DEFAULT_TCP_PORT.toString()) }
    var pinText by rememberSaveable { mutableStateOf("") }
    var useTls by rememberSaveable { mutableStateOf(true) }
    var pinPromptPeer by remember { mutableStateOf<DiscoveredPeer?>(null) }
    var pinPromptDraft by remember { mutableStateOf("") }

    val savedById = remember(savedDevices) { savedDevices.associateBy { it.id } }
    val savedByAddr = remember(savedDevices) { savedDevices.associateBy { "${it.host}:${it.port}" } }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        contentPadding = PaddingValues(top = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.discover_title),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(if (discoveredPeers.isNotEmpty()) Emerald500 else Cyan400)
                        )
                        Text(
                            text = if (discoveredPeers.isEmpty()) {
                                stringResource(R.string.discover_scanning)
                            } else {
                                stringResource(R.string.discover_found_count, discoveredPeers.size)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(999.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.label_local_ip, localIp),
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }
            }
        }

        if (discoveredPeers.isEmpty()) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(22.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(50.dp)
                                .clip(RoundedCornerShape(15.dp))
                                .background(Cyan400.copy(alpha = 0.14f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = AppIcons.Radar,
                                contentDescription = null,
                                tint = Cyan400,
                                modifier = Modifier.size(26.dp)
                            )
                        }
                        Text(
                            text = stringResource(R.string.discover_empty_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = stringResource(R.string.discover_empty_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        } else {
            items(discoveredPeers, key = { it.beacon.deviceId }) { peer ->
                val isWindows = peer.beacon.platform.equals("windows", ignoreCase = true)
                val badgeColor = if (isWindows) Blue500 else Emerald500
                val isSelfIp = peer.ip == localIp
                val savedMatch = savedById[peer.beacon.deviceId]
                    ?: savedByAddr["${peer.ip}:${peer.beacon.tcpPort}"]
                val hasSavedPin = !savedMatch?.pin.isNullOrBlank()

                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .clip(RoundedCornerShape(13.dp))
                                .background(badgeColor.copy(alpha = 0.14f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = if (isWindows) AppIcons.Laptop else AppIcons.Phone,
                                contentDescription = null,
                                tint = badgeColor,
                                modifier = Modifier.size(22.dp)
                            )
                        }

                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = savedMatch?.displayName ?: peer.beacon.deviceName,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                if (isSelfIp) {
                                    StatusPill(
                                        text = stringResource(R.string.label_this_device),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                } else if (hasSavedPin) {
                                    StatusPill(
                                        text = stringResource(R.string.label_saved),
                                        color = Emerald500
                                    )
                                }
                            }
                            Text(
                                text = "${peer.ip}:${peer.beacon.tcpPort}",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        Button(
                            onClick = {
                                if (hasSavedPin) {
                                    onConnect(
                                        peer.ip,
                                        peer.beacon.tcpPort,
                                        savedMatch!!.pin,
                                        savedMatch.useTls,
                                        peer.beacon.certFingerprint.takeIf { it.isNotBlank() }
                                    )
                                } else {
                                    pinPromptDraft = pinText
                                    pinPromptPeer = peer
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.action_connect),
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }
        }

        // Clean Manual Connection Card at bottom of Discover tab
        item {
            Spacer(modifier = Modifier.height(2.dp))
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
                    Text(
                        text = stringResource(R.string.discover_manual_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = hostIp,
                            onValueChange = { hostIp = it },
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

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = pinText,
                            onValueChange = { pinText = it },
                            label = { Text(stringResource(R.string.field_pin)) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f)
                        )
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                text = stringResource(R.string.label_tls),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Switch(checked = useTls, onCheckedChange = { useTls = it })
                        }
                    }

                    Button(
                        onClick = {
                            val port = portText.toIntOrNull() ?: RcProtoConstants.DEFAULT_TCP_PORT
                            onConnect(hostIp.trim(), port, pinText.trim(), useTls, null)
                        },
                        enabled = hostIp.isNotBlank(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(46.dp),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.action_save_connect),
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }
    }

    pinPromptPeer?.let { peer ->
        AlertDialog(
            onDismissRequest = { pinPromptPeer = null },
            title = {
                Text(
                    text = stringResource(R.string.discover_pin_dialog_title, peer.beacon.deviceName),
                    fontWeight = FontWeight.SemiBold
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "${peer.ip}:${peer.beacon.tcpPort}",
                        style = MaterialTheme.typography.labelMedium,
                        fontFamily = FontFamily.Monospace,
                        color = Cyan400
                    )
                    Text(
                        text = stringResource(R.string.discover_pin_dialog_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = pinPromptDraft,
                        onValueChange = { pinPromptDraft = it },
                        label = { Text(stringResource(R.string.field_pin)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val enteredPin = pinPromptDraft.trim()
                        pinPromptPeer = null
                        onConnect(
                            peer.ip,
                            peer.beacon.tcpPort,
                            enteredPin,
                            true,
                            peer.beacon.certFingerprint.takeIf { it.isNotBlank() }
                        )
                    }
                ) {
                    Text(stringResource(R.string.action_connect))
                }
            },
            dismissButton = {
                TextButton(onClick = { pinPromptPeer = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
}
