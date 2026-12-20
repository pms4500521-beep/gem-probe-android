package com.gemdetector.service

import android.app.*
import android.bluetooth.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.*
import androidx.core.app.NotificationCompat
import com.gemdetector.ai.*
import java.util.UUID

data class ProbeFrame(
    val features: FloatArray,
    val deepPeak: Float,
    val deepEnergy: Float,
    val deepTofUs: Float
)

data class LiveTelemetry(
    val connected: Boolean = false,
    val status: String = "IDLE",
    val label: String? = null,
    val confidence: Float = 0f,
    val estDepthCm: Float = 0f,
    val lastFrame: ProbeFrame? = null,
    val counts: Triple<Int, Int, Int> = Triple(0, 0, 0)
)

class BleLineParser {
    private val sb = StringBuilder()

    fun feed(chunk: ByteArray, onFrame: (ProbeFrame) -> Unit) {
        sb.append(chunk.decodeToString())
        while (true) {
            val idx = sb.indexOf("\n")
            if (idx < 0) break
            val line = sb.substring(0, idx).trim()
            sb.delete(0, idx + 1)
            parseLine(line)?.let(onFrame)
        }
    }

    private fun parseLine(line: String): ProbeFrame? {
        val p = line.split(",")
        if (p.size != 11) return null
        return try {
            val f = floatArrayOf(
                p[0].toFloat(), p[1].toFloat(), p[2].toFloat(), p[3].toFloat(),
                p[4].toFloat(), p[5].toFloat(), p[6].toFloat(), p[7].toFloat()
            )
            ProbeFrame(f, p[8].toFloat(), p[9].toFloat(), p[10].toFloat())
        } catch (_: NumberFormatException) {
            null
        }
    }
}

enum class AlertPattern { GEM_MATCH, DEEP_CANDIDATE, CANDIDATE, DISCONNECTED }

class AlertVibrator(private val vibrator: Vibrator) {
    private var lastVibeMs = 0L

    fun trigger(pattern: AlertPattern, cooldownMs: Long = 3000L) {
        val now = System.currentTimeMillis()
        if (pattern != AlertPattern.DISCONNECTED && now - lastVibeMs < cooldownMs) return
        lastVibeMs = now

        val (timings, amps) = when (pattern) {
            AlertPattern.GEM_MATCH ->
                longArrayOf(0, 220, 90, 220, 90, 400) to intArrayOf(0, 255, 0, 255, 0, 255)
            AlertPattern.DEEP_CANDIDATE ->
                longArrayOf(0, 450, 220, 450) to intArrayOf(0, 190, 0, 190)
            AlertPattern.CANDIDATE ->
                longArrayOf(0, 140, 120, 140) to intArrayOf(0, 150, 0, 150)
            AlertPattern.DISCONNECTED ->
                longArrayOf(0, 80) to intArrayOf(0, 70)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(VibrationEffect.createWaveform(timings, amps, -1))
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(timings, -1)
        }
    }
}

class ProbeForegroundService : Service() {
    companion object {
        const val EXTRA_DEVICE_ADDRESS = "extra_device_address"
        private val NUS_TX_UUID = UUID.fromString("6E400003-B5A3-F393-E0A9-E50E24DCCA9E")
        private val CCCD_UUID   = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        private var instance: ProbeForegroundService? = null
        @Volatile var currentMedium: MediumType = MediumType.MIXED
        @Volatile var latestTelemetry: LiveTelemetry = LiveTelemetry()
        var onTelemetry: ((LiveTelemetry) -> Unit)? = null

        fun trainBaseline() = instance?.trainer?.let { t ->
            val f = latestTelemetry.lastFrame?.features ?: return
            t.trainMediumBaseline(FeatureSample(currentMedium, f))
            publishCounts()
        }

        fun trainClutter(type: ClutterType) = instance?.trainer?.let { t ->
            val f = latestTelemetry.lastFrame?.features ?: return
            t.trainClutter(type, f)
            publishCounts()
        }

        fun trainTarget(name: String) = instance?.trainer?.let { t ->
            val f = latestTelemetry.lastFrame?.features ?: return
            t.trainTarget(name, currentMedium, f)
            publishCounts()
        }

        private fun publishCounts() {
            val c = instance?.trainer?.counts() ?: return
            latestTelemetry = latestTelemetry.copy(counts = c)
            onTelemetry?.invoke(latestTelemetry)
        }
    }

    private lateinit var trainer: LocalTrainerEngine
    private lateinit var alertVibrator: AlertVibrator
    private val parser = BleLineParser()
    private val handler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var gatt: BluetoothGatt? = null
    private var targetAddress: String? = null
    private var stopping = false

    override fun onCreate() {
        super.onCreate()
        instance = this
        trainer = LocalTrainerEngine(this)

        val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            getSystemService(VibratorManager::class.java).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
        alertVibrator = AlertVibrator(vib)

        val chId = "gem_probe_bg"
        val mgr = getSystemService(NotificationManager::class.java)
        mgr.createNotificationChannel(
            NotificationChannel(chId, "Gem Probe BLE", NotificationManager.IMPORTANCE_LOW)
        )
        val notif = NotificationCompat.Builder(this, chId)
            .setContentTitle("Gem Probe Active")
            .setContentText("Background BLE scanning enabled")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(101, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(101, notif)
        }

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GemProbe:Wake")
            .apply { acquire(6 * 60 * 60 * 1000L) }

        latestTelemetry = latestTelemetry.copy(counts = trainer.counts())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        intent?.getStringExtra(EXTRA_DEVICE_ADDRESS)?.let {
            targetAddress = it
            connectBle(it)
        }
        return START_STICKY
    }

    private fun connectBle(addr: String) {
        if (stopping) return
        val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        val dev = adapter?.getRemoteDevice(addr) ?: return
        gatt?.close()
        gatt = try {
            dev.connectGatt(this, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (_: SecurityException) { null }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                latestTelemetry = latestTelemetry.copy(connected = true, status = "CONNECTED")
                onTelemetry?.invoke(latestTelemetry)
                try { g.discoverServices() } catch (_: SecurityException) {}
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED && !stopping) {
                latestTelemetry = latestTelemetry.copy(connected = false, status = "RECONNECTING")
                onTelemetry?.invoke(latestTelemetry)
                alertVibrator.trigger(AlertPattern.DISCONNECTED, 15000L)
                handler.postDelayed({ targetAddress?.let(::connectBle) }, 2500L)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val ch = g.services.flatMap { it.characteristics }.firstOrNull { it.uuid == NUS_TX_UUID } ?: return
            try {
                g.setCharacteristicNotification(ch, true)
                ch.getDescriptor(CCCD_UUID)?.let { d ->
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        g.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    } else {
                        @Suppress("DEPRECATION")
                        d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        @Suppress("DEPRECATION")
                        g.writeDescriptor(d)
                    }
                }
            } catch (_: SecurityException) {}
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            if (ch.uuid == NUS_TX_UUID) {
                @Suppress("DEPRECATION")
                handleBytes(ch.value ?: return)
            }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
            if (ch.uuid == NUS_TX_UUID) handleBytes(value)
        }
    }

    private fun handleBytes(bytes: ByteArray) {
        parser.feed(bytes) { frame ->
            val res = trainer.evaluate(FeatureSample(currentMedium, frame.features), frame.deepPeak, frame.deepEnergy)
            val tofUs = if (res.isDeep) frame.deepTofUs else frame.features.getOrElse(7) { 0f }
            val estCm = ((tofUs - 90f) * 0.075f).coerceIn(0f, 65f)

            latestTelemetry = LiveTelemetry(
                connected = true,
                status = res.status,
                label = res.label,
                confidence = res.confidence,
                estDepthCm = estCm,
                lastFrame = frame,
                counts = trainer.counts()
            )
            handler.post { onTelemetry?.invoke(latestTelemetry) }

            if (res.shouldVibrate) {
                val pat = when (res.status) {
                    "GEM_MATCH" -> AlertPattern.GEM_MATCH
                    "DEEP_CANDIDATE" -> AlertPattern.DEEP_CANDIDATE
                    else -> AlertPattern.CANDIDATE
                }
                alertVibrator.trigger(pat)
            }
        }
    }

    override fun onDestroy() {
        stopping = true
        instance = null
        handler.removeCallbacksAndMessages(null)
        try { gatt?.close() } catch (_: SecurityException) {}
        if (wakeLock?.isHeld == true) wakeLock?.release()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
