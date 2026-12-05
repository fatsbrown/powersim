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
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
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

@SuppressLint("MissingPermission")
class MainActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var powerLabel: TextView
    private lateinit var cadenceLabel: TextView
    private lateinit var powerBar: SeekBar
    private lateinit var cadenceBar: SeekBar
    private lateinit var toggle: Button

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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
        }
        status = TextView(this).apply { text = "Parado"; textSize = 16f }
        powerLabel = TextView(this).apply { textSize = 20f }
        cadenceLabel = TextView(this).apply { textSize = 20f }
        powerBar = SeekBar(this).apply { max = 600; progress = 200 }
        cadenceBar = SeekBar(this).apply { max = 120; progress = 90 }
        toggle = Button(this).apply { text = "Iniciar" }

        val l = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, f: Boolean) = updateLabels()
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        }
        powerBar.setOnSeekBarChangeListener(l)
        cadenceBar.setOnSeekBarChangeListener(l)
        toggle.setOnClickListener { if (running) stop() else requestAndStart() }

        listOf(status, powerLabel, powerBar, cadenceLabel, cadenceBar, toggle).forEach { root.addView(it) }
        setContentView(root)
        updateLabels()
    }

    private fun updateLabels() {
        powerLabel.text = "Potência: ${powerBar.progress} W"
        cadenceLabel.text = "Cadência: ${cadenceBar.progress} rpm"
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
        else status.text = "Permissões negadas"
    }

    // ---------- GATT ----------
    private fun start() {
        val mgr = getSystemService(BluetoothManager::class.java)
        val adapter = mgr.adapter
        if (adapter == null || !adapter.isEnabled) { status.text = "Ligue o Bluetooth"; return }
        if (adapter.bluetoothLeAdvertiser == null) { status.text = "Aparelho sem suporte a advertising BLE"; return }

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
        toggle.text = "Parar"
        status.text = "Iniciando serviços..."
        addNextService()
    }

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
            status.text = "Anunciando (CPS + FTMS). Pareie no Zwift."
            handler.post(ticker)
        }
        override fun onStartFailure(errorCode: Int) { status.text = "Falha no advertising: $errorCode" }
    }

    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(st: Int, service: BluetoothGattService) {
            runOnUiThread { addNextService() }
        }

        override fun onConnectionStateChange(d: BluetoothDevice, st: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_DISCONNECTED) synchronized(subs) { subs.values.forEach { it.remove(d) } }
            runOnUiThread { status.text = if (newState == BluetoothProfile.STATE_CONNECTED) "Conectado: ${d.address}" else "Desconectado" }
        }

        override fun onCharacteristicReadRequest(d: BluetoothDevice, id: Int, off: Int, c: BluetoothGattCharacteristic) {
            val v = when (c.uuid) {
                CP_FEATURE -> byteArrayOf(0x08, 0, 0, 0)               // crank revolution data
                SENSOR_LOCATION -> byteArrayOf(0x0D)                    // rear hub
                FTMS_FEATURE -> byteArrayOf(0x02, 0x40, 0, 0, 0, 0, 0, 0) // cadência + potência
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
                // Responde "sucesso" a qualquer comando (Request Control, Start, Set Target Power etc.)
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

    // ---------- Envio periódico ----------
    private val ticker = object : Runnable {
        override fun run() {
            if (!running) return
            sendData(powerBar.progress, cadenceBar.progress)
            handler.postDelayed(this, 1000)
        }
    }

    private fun le16(v: Int) = byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte())

    private fun sendData(watts: Int, rpm: Int) {
        if (rpm > 0) {
            crankRevs = (crankRevs + 1) and 0xFFFF
            crankTime = (crankTime + 1024 * 60 / rpm) and 0xFFFF
        }
        // CPS: flags 0x0020 (crank data) + potência + revoluções + último evento
        val cps = le16(0x0020) + le16(watts) + le16(crankRevs) + le16(crankTime)
        // FTMS Indoor Bike Data: flags 0x0044 (cadência + potência) + velocidade + cadência(0,5 rpm) + potência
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
        toggle.text = "Iniciar"
        status.text = "Parado"
    }

    override fun onDestroy() { if (running) stop(); super.onDestroy() }
}
