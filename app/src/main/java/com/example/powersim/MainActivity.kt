package com.example.powersim

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import java.util.Locale

/** Control UI. The BLE work itself lives in [PowerService], so this activity can be closed or recreated freely. */
class MainActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var powerLabel: TextView
    private lateinit var cadenceLabel: TextView
    private lateinit var effectiveLabel: TextView
    private lateinit var toggle: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
        }
        status = TextView(this).apply { textSize = 16f }
        powerLabel = TextView(this).apply { textSize = 20f }
        cadenceLabel = TextView(this).apply { textSize = 20f }
        effectiveLabel = TextView(this).apply { textSize = 16f }
        toggle = Button(this)

        // Initialize widgets from the shared state (the service may already be running)
        val powerBar = SeekBar(this).apply { max = 600; progress = SimState.power }
        val cadenceBar = SeekBar(this).apply { max = 120; progress = SimState.cadence }
        updateLabels()

        powerBar.setOnSeekBarChangeListener(seekListener { SimState.power = it })
        cadenceBar.setOnSeekBarChangeListener(seekListener { SimState.cadence = it })
        toggle.setOnClickListener {
            if (SimState.running) stopService(Intent(this, PowerService::class.java)) else requestAndStart()
        }

        val dynamicSwitch = Switch(this).apply {
            text = "Dynamic mode (adjust power by grade)"
            isChecked = SimState.dynamic
            setOnCheckedChangeListener { _, checked -> SimState.dynamic = checked }
        }

        listOf(status, powerLabel, powerBar, cadenceLabel, cadenceBar, effectiveLabel, toggle, dynamicSwitch)
            .forEach { root.addView(it) }
        numberField("Increase when grade >= (%)", SimState.upGrade, root) { SimState.upGrade = it }
        numberField("Power increase (%)", SimState.upPercent, root) { SimState.upPercent = it }
        numberField("Decrease when grade <= (%)", SimState.downGrade, root) { SimState.downGrade = it }
        numberField("Power decrease (%)", SimState.downPercent, root) { SimState.downPercent = it }
        numberField("Uphill grade multiplier (compensates Zwift scaling)", SimState.upMultiplier, root) { SimState.upMultiplier = it }
        numberField("Downhill grade multiplier (compensates Zwift scaling)", SimState.downMultiplier, root) { SimState.downMultiplier = it }

        setContentView(ScrollView(this).apply { addView(root) })
    }

    override fun onResume() {
        super.onResume()
        SimState.listener = { refresh() }
        refresh()
    }

    override fun onPause() {
        SimState.listener = null
        super.onPause()
    }

    private fun seekListener(onValue: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(s: SeekBar?, p: Int, f: Boolean) { onValue(p); updateLabels() }
        override fun onStartTrackingTouch(s: SeekBar?) {}
        override fun onStopTrackingTouch(s: SeekBar?) {}
    }

    /** Creates a labeled numeric field and adds it to [parent]; [onChange] receives the raw text. */
    private fun numberField(label: String, initial: String, parent: LinearLayout, onChange: (String) -> Unit) {
        parent.addView(TextView(this).apply { text = label; setPadding(0, 24, 0, 0) })
        val field = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
            setText(initial)
            setSingleLine()
        }
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) = onChange(s.toString())
        })
        parent.addView(field)
    }

    private fun updateLabels() {
        powerLabel.text = "Power: ${SimState.power} W"
        cadenceLabel.text = "Cadence: ${SimState.cadence} rpm"
    }

    private fun refresh() {
        status.text = SimState.status
        toggle.text = if (SimState.running) "Stop" else "Start"
        effectiveLabel.text = if (SimState.running)
            String.format(Locale.US, "Sending: %d W | Grade: %.1f%% (adjusted: %.1f%%)",
                SimState.sentWatts, SimState.grade, SimState.adjustedGrade)
        else ""
    }

    // ---------- Permissions and service control ----------
    private fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31)
            arrayOf(Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun requestAndStart() {
        val wanted = requiredPermissions().toMutableList()
        // Notification permission is optional: the service still runs without it, but the notification is hidden
        if (Build.VERSION.SDK_INT >= 33) wanted.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = wanted.filter { !granted(it) }
        if (missing.isEmpty()) startPowerService() else requestPermissions(missing.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(code: Int, p: Array<out String>, r: IntArray) {
        if (requiredPermissions().all { granted(it) }) startPowerService()
        else status.text = "Permissions denied"
    }

    private fun startPowerService() {
        startForegroundService(Intent(this, PowerService::class.java))
    }
}
