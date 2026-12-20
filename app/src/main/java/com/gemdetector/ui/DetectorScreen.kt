package com.gemdetector.ui

import android.bluetooth.BluetoothDevice
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.gemdetector.ai.ClutterType
import com.gemdetector.ai.MediumType
import com.gemdetector.service.LiveTelemetry
import com.gemdetector.service.ProbeForegroundService

@Composable
fun DetectorScreen(
    devices: List<BluetoothDevice>,
    telemetry: LiveTelemetry,
    onScanBle: () -> Unit,
    onConnectDevice: (BluetoothDevice) -> Unit,
    onStopService: () -> Unit
) {
    var selectedMedium by remember { mutableStateOf(MediumType.MIXED) }
    var targetName by remember { mutableStateOf("GEM_01") }

    val cardColor = when (telemetry.status) {
        "GEM_MATCH" -> Color(0xFFFFE5E5)
        "DEEP_CANDIDATE" -> Color(0xFFFFF4D6)
        "CANDIDATE" -> Color(0xFFE3F2FD)
        "CLUTTER_SUPPRESSED" -> Color(0xFFECEFF1)
        else -> Color(0xFFF7F9FC)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.White)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Gem Probe Detector", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = Color(0xFF111827))

        Card(colors = CardDefaults.cardColors(containerColor = cardColor), modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("BLE: ${if (telemetry.connected) "CONNECTED" else telemetry.status}", fontWeight = FontWeight.SemiBold, color = Color(0xFF111827))
                Text("Status: ${telemetry.status} ${telemetry.label?.let { "($it)" } ?: ""}", color = Color(0xFF1F2937))
                Text("Est. Depth: ${"%.1f".format(telemetry.estDepthCm)} cm | Conf: ${(telemetry.confidence * 100).toInt()}%", color = Color(0xFF374151))
                val (b, c, t) = telemetry.counts
                Text("Trained -> Base: $b | Clutter: $c | Targets: $t", style = MaterialTheme.typography.bodySmall, color = Color(0xFF4B5563))
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onScanBle) { Text("Scan BLE") }
            OutlinedButton(onClick = onStopService) { Text("Stop BG") }
        }

        Text("Medium / Substrate", fontWeight = FontWeight.SemiBold, color = Color(0xFF111827))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
            MediumType.entries.take(3).forEach { m ->
                FilterChip(
                    selected = selectedMedium == m,
                    onClick = { selectedMedium = m; ProbeForegroundService.currentMedium = m },
                    label = { Text(m.labelSi) }
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
            MediumType.entries.drop(3).forEach { m ->
                FilterChip(
                    selected = selectedMedium == m,
                    onClick = { selectedMedium = m; ProbeForegroundService.currentMedium = m },
                    label = { Text(m.labelSi) }
                )
            }
        }

        OutlinedTextField(
            value = targetName,
            onValueChange = { targetName = it },
            label = { Text("Target ID / Name") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Button(onClick = { ProbeForegroundService.trainBaseline() }, modifier = Modifier.weight(1f)) { Text("Train Base") }
            Button(onClick = { ProbeForegroundService.trainTarget(targetName) }, modifier = Modifier.weight(1f)) { Text("Save Tag") }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            ClutterType.entries.forEach { ct ->
                OutlinedButton(onClick = { ProbeForegroundService.trainClutter(ct) }, modifier = Modifier.weight(1f)) {
                    Text(ct.labelSi, maxLines = 1)
                }
            }
        }

        Text("BLE Devices", fontWeight = FontWeight.SemiBold, color = Color(0xFF111827))
        LazyColumn(modifier = Modifier.weight(1f)) {
            items(devices, key = { it.address }) { dev ->
                ListItem(
                    headlineContent = { Text(dev.name ?: "BLE Device") },
                    supportingContent = { Text(dev.address) },
                    trailingContent = { Button(onClick = { onConnectDevice(dev) }) { Text("Connect") } }
                )
            }
        }
    }
}
