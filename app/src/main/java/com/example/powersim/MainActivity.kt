package com.example.powersim

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.*
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.text.InputType
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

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

@SuppressLint("MissingPermission")
class MainActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var powerLabel: TextView
    private lateinit var cadenceLabel: TextView
    private lateinit var effectiveLabel: TextView
    private lateinit var powerBar: SeekBar
    private lateinit var cadenceBar: SeekBar
    private lateinit var toggle: Button
    private lateinit var dynamicSwitch: Switch
    private lateinit var upGrade: EditText
    private lateinit var upPercent: EditText
    private lateinit var downGrade: EditText
    private lateinit var downPercent: EditText
    private lateinit var upMultiplier: EditText
    private lateinit var downMultiplier: EditText

    private var server: BluetoothGattServer? = null
    private var running = false
    private val handler = Handler(Looper.getMainLooper())
    private val pending = ArrayDeque<BluetoothGattService>()
    private val subs = HashMap<UUID, MutableSet<BluetoothDevice>>()

    private lateinit var cpMeas: BluetoothGattCharacteristic
    private lateinit var bikeData: BluetoothGattCharacteristic
    private lateinit var ftmsCtrl: BluetoothGattCharacteristic

    private var crankRevs = 0
    private var crankTime = 0

    // Current grade (%) received from the client; written on a Binder thread, read on the main thread
    @Volatile private var grade = 0.0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
        }
        status = TextView(this).apply { text = "Stopped"; textSize = 16f }
        powerLabel = TextView(this).apply { textSize = 20f }
        cadenceLabel = TextView(this).apply { textSize = 20f }
        effectiveLabel = TextView(this).apply { textSize = 16f }
        powerBar = SeekBar(this).apply { max = 600; progress = 200 }
        cadenceBar = SeekBar(this).apply { max = 120; progress = 90 }
        toggle = Button(this).apply { text = "Start" }

        val seekListener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, f: Boolean) = updateLabels()
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        }
        powerBar.setOnSeekBarChangeListener(seekListener)
        cadenceBar.setOnSeekBarChangeListener(seekListener)
        toggle.setOnClickListener { if (running) stop() else requestAndStart() }

        dynamicSwitch = Switch(this).apply { text = "Dynamic mode (adjust power by grade)" }
        upGrade = numberField("Increase when grade >= (%)", "3", root, dynamicSwitch)
        upPercent = numberField("Power increase (%)", "10", root, null)
        downGrade = numberField("Decrease when grade <= (%)", "-3", root, null)
        downPercent = numberField("Power decrease (%)", "20", root, null)
        upMultiplier = numberField("Uphill grade multiplier (compensates Zwift scaling)", "1", root, null)
        downMultiplier = numberField("Downhill grade multiplier (compensates Zwift scaling)", "2", root, null)

        // Reorder: main controls first, then the dynamic mode block
        val dynamicViews = (0 until root.childCount).map { root.getChildAt(it) }
        root.removeAllViews()
        listOf(status, powerLabel, powerBar, cadenceLabel, cadenceBar, effectiveLabel, toggle)
            .forEach { root.addView(it) }
        dynamicViews.forEach { root.addView(it) }

        setContentView(ScrollView(this).apply { addView(root) })
        updateLabels()
    }

    /** Creates a labeled numeric field (optionally preceded by [header]) and adds it to [parent]. */
    private fun numberField(label: String, default: String, parent: LinearLayout, header: android.view.View?): EditText {
        header?.let { parent.addView(it) }
        parent.addView(TextView(this).apply { text = label; setPadding(0, 24, 0, 0) })
        val field = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
            setText(default)
            setSingleLine()
        }
        parent.addView(field)
        return field
    }

    private fun updateLabels() {
        powerLabel.text = "Power: ${powerBar.progress} W"
        cadenceLabel.text = "Cadence: ${cadenceBar.progress} rpm"
    }

    private fun number(field: EditText, default: Double): Double =
        field.text.toString().replace(',', '.').toDoubleOrNull() ?: default

    /** Received grade scaled by the uphill/downhill multiplier, to compensate for Zwift's grade scaling. */
    private fun adjustedGrade(): Double {
        val g = grade
        return if (g < 0) g * number(downMultiplier, 2.0) else g * number(upMultiplier, 1.0)
    }

    /** Applies the dynamic mode rules to the base power set with the slider. */
    private fun effectivePower(base: Int): Int {
        if (!dynamicSwitch.isChecked) return base
        val g = adjustedGrade()
        val factor = when {
            g >= number(upGrade, 3.0) -> 1.0 + number(upPercent, 10.0) / 100.0
            g <= number(downGrade, -3.0) -> 1.0 - number(downPercent, 20.0) / 100.0
            else -> 1.0
        }
        return (base * factor).roundToInt().coerceIn(0, 2000)
    }

    private fun requestAndStart() {
        val perms = if (Build.VERSION.SDK_INT >= 31)
            arrayOf(Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (perms.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) start()
        else requestPermissions(perms, 1)
    }

    override fun onRequestPermissionsResult(code: Int, p: Array<out String>, r: IntArray) {
        if (r.isNotEmpty() && r.all { it == PackageManager.PERMISSION_GRANTED }) start()
        else status.text = "Permissions denied"
    }

    // ---------- GATT ----------
    private fun start() {
        val mgr = getSystemService(BluetoothManager::class.java)
        val adapter = mgr.adapter
        if (adapter == null || !adapter.isEnabled) { status.text = "Turn Bluetooth on"; return }
        if (adapter.bluetoothLeAdvertiser == null) { status.text = "BLE advertising not supported on this device"; return }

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
        running = true
        toggle.text = "Stop"
        status.text = "Starting services..."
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
            status.text = "Advertising (CPS + FTMS). Pair in Zwift."
            handler.post(ticker)
        }
        override fun onStartFailure(errorCode: Int) { status.text = "Advertising failed: $errorCode" }
    }

    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(st: Int, service: BluetoothGattService) {
            runOnUiThread { addNextService() }
        }

        override fun onConnectionStateChange(d: BluetoothDevice, st: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_DISCONNECTED) synchronized(subs) { subs.values.forEach { it.remove(d) } }
            runOnUiThread { status.text = if (newState == BluetoothProfile.STATE_CONNECTED) "Connected: ${d.address}" else "Disconnected" }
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
                    grade = raw / 100.0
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
            if (!running) return
            val watts = effectivePower(powerBar.progress)
            effectiveLabel.text = String.format(Locale.US, "Sending: %d W | Grade: %.1f%% (adjusted: %.1f%%)", watts, grade, adjustedGrade())
            sendData(watts, cadenceBar.progress)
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

    private fun stop() {
        running = false
        handler.removeCallbacks(ticker)
        getSystemService(BluetoothManager::class.java).adapter.bluetoothLeAdvertiser?.stopAdvertising(advCallback)
        server?.close(); server = null
        synchronized(subs) { subs.clear() }
        grade = 0.0
        effectiveLabel.text = ""
        toggle.text = "Start"
        status.text = "Stopped"
    }

    override fun onDestroy() { if (running) stop(); super.onDestroy() }
}
