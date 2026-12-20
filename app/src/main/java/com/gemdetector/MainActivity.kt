package com.gemdetector

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import com.gemdetector.service.ProbeForegroundService
import com.gemdetector.ui.DetectorScreen

class MainActivity : ComponentActivity() {
    private val devicesState = mutableStateListOf<BluetoothDevice>()
    private var telemetryState by mutableStateOf(ProbeForegroundService.latestTelemetry)
    private val handler = Handler(Looper.getMainLooper())
    private var scanning = false

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { startBleScan() }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val d = result.device
            if (devicesState.none { it.address == d.address }) devicesState.add(d)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ProbeForegroundService.onTelemetry = { t -> telemetryState = t }

        setContent {
            DetectorScreen(
                devices = devicesState,
                telemetry = telemetryState,
                onScanBle = { ensurePermissionsAndScan() },
                onConnectDevice = { dev -> startProbeService(dev.address) },
                onStopService = { stopService(Intent(this, ProbeForegroundService::class.java)) }
            )
        }
    }

    private fun ensurePermissionsAndScan() {
        val perms = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_SCAN)
                add(Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.toTypedArray()
        permLauncher.launch(perms)
    }

    private fun startBleScan() {
        val adapter: BluetoothAdapter? = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
        val scanner = adapter?.bluetoothLeScanner ?: return
        if (scanning) return
        devicesState.clear()
        scanning = true
        try {
            scanner.startScan(scanCallback)
            handler.postDelayed({
                try { scanner.stopScan(scanCallback) } catch (_: SecurityException) {}
                scanning = false
            }, 6000L)
        } catch (_: SecurityException) {
            scanning = false
        }
    }

    private fun startProbeService(address: String) {
        val intent = Intent(this, ProbeForegroundService::class.java).apply {
            putExtra(ProbeForegroundService.EXTRA_DEVICE_ADDRESS, address)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent)
        else startService(intent)
    }
}
