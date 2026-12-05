package com.example.powersim

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.*
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelUuid
import android.os.PowerManager
import java.util.UUID

private fun u(short: Int) = UUID.fromString(String.format("%08x-0000-1000-8000-00805f9b34fb", short))

private val CPS = u(0x1818)
private val CP_MEASUREMENT = u(0x2A63)
private val CP_FEATURE = u(0x2A65)
private val SENSOR_LOCATION = u(0x2A5D)
private val FTMS = u(0x1826)
private val FTMS_FEATURE = u(0x2ACC)
private val INDOOR_BIKE_DATA = u(0x2AD2)
private val FTMS_CONTROL_POINT = u(0x2AD9)
private val CCCD = u(0x2902)

// FTMS Control Point opcode: Set Indoor Bike Simulation Parameters
private const val OP_SET_SIM_PARAMS = 0x11

/** Foreground service that hosts the BLE GATT server and keeps broadcasting with the screen off. */
@SuppressLint("MissingPermission")
class PowerService : Service() {

    companion object {
        const val ACTION_STOP = "com.example.powersim.STOP"
        private const val CHANNEL_ID = "powersim"
        private const val NOTIFICATION_ID = 1
    }

    private val handler = Handler(Looper.getMainLooper())
    private var server: BluetoothGattServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val pending = ArrayDeque<BluetoothGattService>()
    private val subs = HashMap<UUID, MutableSet<BluetoothDevice>>()

    private lateinit var cpMeas: BluetoothGattCharacteristic
    private lateinit var bikeData: BluetoothGattCharacteristic
    private lateinit var ftmsCtrl: BluetoothGattCharacteristic

    private var crankRevs = 0
    private var crankTime = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        // Must be called promptly after startForegroundService()
        startInForeground()
        if (!SimState.running) startBle()
        return START_NOT_STICKY
    }

    private fun startInForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "PowerSim", NotificationManager.IMPORTANCE_LOW)
        )
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, PowerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        @Suppress("DEPRECATION")
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("PowerSim")
            .setContentText("Broadcasting simulated power")
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopIntent).build()
            )
            .build()

        if (Build.VERSION.SDK_INT >= 29)
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        else
            startForeground(NOTIFICATION_ID, notification)
    }

    // ---------- GATT ----------
    private fun setStatus(text: String) {
        SimState.status = text
        SimState.notifyChanged()
    }

    private fun startBle() {
        val mgr = getSystemService(BluetoothManager::class.java)
        val adapter = mgr.adapter
        if (adapter == null || !adapter.isEnabled) { setStatus("Turn Bluetooth on"); stopSelf(); return }
        if (adapter.bluetoothLeAdvertiser == null) { setStatus("BLE advertising not supported on this device"); stopSelf(); return }

        // Partial wake lock so the CPU keeps running the 1 s ticker with the screen off (12 h safety timeout)
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "powersim:ble")
            .apply { acquire(12 * 60 * 60 * 1000L) }

        server = mgr.openGattServer(this, gattCallback)

        val rw = BluetoothGattCharacteristic.PERMISSION_READ
        val cccd = { BluetoothGattDescriptor(CCCD, BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE) }

        // Cycling Power Service
        val cps = BluetoothGattService(CPS, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        cpMeas = BluetoothGattCharacteristic(CP_MEASUREMENT, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        cpMeas.addDescriptor(cccd())
        cps.addCharacteristic(cpMeas)
        cps.addCharacteristic(BluetoothGattCharacteristic(CP_FEATURE, BluetoothGattCharacteristic.PROPERTY_READ, rw))
        cps.addCharacteristic(BluetoothGattCharacteristic(SENSOR_LOCATION, BluetoothGattCharacteristic.PROPERTY_READ, rw))

        // Fitness Machine Service
        val ftms = BluetoothGattService(FTMS, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        ftms.addCharacteristic(BluetoothGattCharacteristic(FTMS_FEATURE, BluetoothGattCharacteristic.PROPERTY_READ, rw))
        bikeData = BluetoothGattCharacteristic(INDOOR_BIKE_DATA, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        bikeData.addDescriptor(cccd())
        ftms.addCharacteristic(bikeData)
        ftmsCtrl = BluetoothGattCharacteristic(
            FTMS_CONTROL_POINT,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_INDICATE,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        ftmsCtrl.addDescriptor(cccd())
        ftms.addCharacteristic(ftmsCtrl)

        pending.clear(); pending.add(cps); pending.add(ftms)
        SimState.running = true
        setStatus("Starting services...")
        addNextService()
    }

    // Services must be added one at a time, waiting for onServiceAdded
    private fun addNextService() {
        val next = pending.removeFirstOrNull()
        if (next != null) server?.addService(next) else startAdvertising()
    }

    private fun startAdvertising() {
        val adv = getSystemService(BluetoothManager::class.java).adapter.bluetoothLeAdvertiser
        val settings = AdvertiseSettings.Builder()
            .setConnectable(true)
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .build()
        val data = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(CPS))
            .addServiceUuid(ParcelUuid(FTMS))
            .build()
        val scan = AdvertiseData.Builder().setIncludeDeviceName(true).build()
        adv.startAdvertising(settings, data, scan, advCallback)
    }

    private val advCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(s: AdvertiseSettings?) {
            setStatus("Advertising (CPS + FTMS). Pair in Zwift.")
            handler.post(ticker)
        }
        override fun onStartFailure(errorCode: Int) {
            setStatus("Advertising failed: $errorCode")
            stopSelf()
        }
    }

    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(st: Int, service: BluetoothGattService) {
            handler.post { addNextService() }
        }

        override fun onConnectionStateChange(d: BluetoothDevice, st: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_DISCONNECTED) synchronized(subs) { subs.values.forEach { it.remove(d) } }
            setStatus(if (newState == BluetoothProfile.STATE_CONNECTED) "Connected: ${d.address}" else "Disconnected")
        }

        override fun onCharacteristicReadRequest(d: BluetoothDevice, id: Int, off: Int, c: BluetoothGattCharacteristic) {
            val v = when (c.uuid) {
                CP_FEATURE -> byteArrayOf(0x08, 0, 0, 0)    // crank revolution data
                SENSOR_LOCATION -> byteArrayOf(0x0D)        // rear hub
                // Machine features: cadence + power measurement.
                // Target setting features: indoor bike simulation parameters (bit 13).
                FTMS_FEATURE -> byteArrayOf(0x02, 0x40, 0, 0, 0x00, 0x20, 0, 0)
                else -> byteArrayOf()
            }
            server?.sendResponse(d, id, BluetoothGatt.GATT_SUCCESS, 0, v)
        }

        override fun onDescriptorWriteRequest(d: BluetoothDevice, id: Int, desc: BluetoothGattDescriptor,
                                              prep: Boolean, resp: Boolean, off: Int, value: ByteArray) {
            val on = value.isNotEmpty() && value[0].toInt() != 0
            synchronized(subs) {
                val set = subs.getOrPut(desc.characteristic.uuid) { mutableSetOf() }
                if (on) set.add(d) else set.remove(d)
            }
            if (resp) server?.sendResponse(d, id, BluetoothGatt.GATT_SUCCESS, 0, null)
        }

        override fun onCharacteristicWriteRequest(d: BluetoothDevice, id: Int, c: BluetoothGattCharacteristic,
                                                  prep: Boolean, resp: Boolean, off: Int, value: ByteArray) {
            if (resp) server?.sendResponse(d, id, BluetoothGatt.GATT_SUCCESS, 0, null)
            if (c.uuid == FTMS_CONTROL_POINT && value.isNotEmpty()) {
                // Simulation parameters: [op, wind(2, 0.001 m/s), grade(2, 0.01 %), crr(1), cw(1)]
                if ((value[0].toInt() and 0xFF) == OP_SET_SIM_PARAMS && value.size >= 7) {
                    val raw = ((value[4].toInt() shl 8) or (value[3].toInt() and 0xFF)).toShort()
                    SimState.grade = raw / 100.0
                }
                // Reply "success" to every command (Request Control, Start, Set Target Power, etc.)
                notify(d, ftmsCtrl, byteArrayOf(0x80.toByte(), value[0], 0x01), confirm = true)
            }
        }
    }

    private fun notify(d: BluetoothDevice, c: BluetoothGattCharacteristic, data: ByteArray, confirm: Boolean = false) {
        val s = server ?: return
        if (Build.VERSION.SDK_INT >= 33) s.notifyCharacteristicChanged(d, c, confirm, data)
        else {
            @Suppress("DEPRECATION")
            c.value = data
            @Suppress("DEPRECATION")
            s.notifyCharacteristicChanged(d, c, confirm)
        }
    }

    // ---------- Periodic sending ----------
    private val ticker = object : Runnable {
        override fun run() {
            if (!SimState.running) return
            val watts = SimState.computeEffectivePower()
            SimState.sentWatts = watts
            SimState.adjustedGrade = SimState.computeAdjustedGrade()
            sendData(watts, SimState.cadence)
            SimState.notifyChanged()
            handler.postDelayed(this, 1000)
        }
    }

    private fun le16(v: Int) = byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte())

    private fun sendData(watts: Int, rpm: Int) {
        if (rpm > 0) {
            crankRevs = (crankRevs + 1) and 0xFFFF
            crankTime = (crankTime + 1024 * 60 / rpm) and 0xFFFF
        }
        // CPS: flags 0x0020 (crank data) + power + revolutions + last event time
        val cps = le16(0x0020) + le16(watts) + le16(crankRevs) + le16(crankTime)
        // FTMS Indoor Bike Data: flags 0x0044 (cadence + power) + speed + cadence (0.5 rpm) + power
        val speed = (rpm * 0.3 * 100).toInt()
        val ftms = le16(0x0044) + le16(speed) + le16(rpm * 2) + le16(watts)

        synchronized(subs) {
            subs[CP_MEASUREMENT]?.toList()?.forEach { notify(it, cpMeas, cps) }
            subs[INDOOR_BIKE_DATA]?.toList()?.forEach { notify(it, bikeData, ftms) }
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        SimState.running = false
        runCatching {
            getSystemService(BluetoothManager::class.java).adapter?.bluetoothLeAdvertiser?.stopAdvertising(advCallback)
        }
        server?.close(); server = null
        synchronized(subs) { subs.clear() }
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
        SimState.grade = 0.0
        SimState.adjustedGrade = 0.0
        SimState.sentWatts = 0
        SimState.status = "Stopped"
        SimState.notifyChanged()
        super.onDestroy()
    }
}
