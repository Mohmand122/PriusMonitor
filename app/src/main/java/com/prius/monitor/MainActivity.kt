package com.prius.monitor

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.*
import kotlinx.coroutines.*
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.*

class MainActivity : Activity() {

    // ---- colours (dark, high-contrast for driving) ----
    private val bg = Color.parseColor("#0E1214")
    private val panel = Color.parseColor("#1A2024")
    private val ink = Color.parseColor("#F2F5F6")
    private val muted = Color.parseColor("#8D9AA1")
    private val accent = Color.parseColor("#2EC4B6")
    private val warn = Color.parseColor("#FFB020")
    private val bad = Color.parseColor("#FF5A5F")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var transport: Transport? = null
    private var elm: Elm327? = null
    private var pollJob: Job? = null

    private val prefs by lazy { getSharedPreferences("prius", Context.MODE_PRIVATE) }
    private val modes = listOf("Bluetooth adapter", "Bluetooth LE / MUCAR", "Wi-Fi adapter", "USB adapter", "Demo (no car)")

    // views
    private lateinit var modeSpinner: Spinner
    private lateinit var connectBtn: Button
    private lateinit var statusText: TextView
    private lateinit var content: FrameLayout
    private lateinit var liveView: View
    private lateinit var faultView: View
    private lateinit var consoleView: View
    private val tabButtons = mutableListOf<Button>()
    private lateinit var demoBanner: TextView
    private lateinit var systemsView: View
    private lateinit var systemsList: LinearLayout
    private val moduleStatus = mutableMapOf<String, ModuleResult>()
    private var lastReport = ""
    private val tileValues = mutableMapOf<String, TextView>()
    private val latest = mutableMapOf<String, Double?>()
    private lateinit var recordBtn: Button
    private lateinit var recordInfo: TextView
    private lateinit var faultList: LinearLayout
    private lateinit var faultSummary: TextView
    private lateinit var consoleLog: TextView
    private lateinit var consoleScroll: ScrollView

    // trip recording
    private var logWriter: FileWriter? = null
    private var logFile: File? = null
    private var logRows = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = bg
        setContentView(buildUi())
        showTab(0)
    }

    override fun onDestroy() {
        stopRecording()
        disconnect()
        scope.cancel()
        super.onDestroy()
    }

    // =====================================================================
    // UI
    // =====================================================================

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun text(s: String, size: Float, color: Int = ink, bold: Boolean = false) =
        TextView(this).apply {
            text = s; textSize = size; setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }

    private fun rounded(color: Int, radius: Int = 14) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radius).toFloat()
    }

    private fun button(label: String, color: Int = panel, onClick: () -> Unit) = Button(this).apply {
        text = label; isAllCaps = false; textSize = 17f; setTextColor(ink)
        background = rounded(color, 10)
        minHeight = dp(52); setPadding(dp(18), 0, dp(18), 0)
        setOnClickListener { onClick() }
    }

    private fun lp(w: Int = ViewGroup.LayoutParams.WRAP_CONTENT, h: Int = ViewGroup.LayoutParams.WRAP_CONTENT, weight: Float = 0f, margin: Int = 6) =
        LinearLayout.LayoutParams(w, h, weight).apply { setMargins(dp(margin), dp(margin), dp(margin), dp(margin)) }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(bg); setPadding(dp(10), dp(8), dp(10), dp(8))
        }

        // --- top bar: title, adapter type, connect, status
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(text("PriusMonitor Pro", 22f, ink, true), lp())
        modeSpinner = Spinner(this).apply {
            adapter = object : ArrayAdapter<String>(this@MainActivity, android.R.layout.simple_spinner_item, modes) {
                override fun getView(p: Int, v: View?, g: ViewGroup) =
                    (super.getView(p, v, g) as TextView).apply { setTextColor(ink); textSize = 17f }
                override fun getDropDownView(p: Int, v: View?, g: ViewGroup) =
                    (super.getDropDownView(p, v, g) as TextView).apply { setTextColor(ink); setBackgroundColor(panel); textSize = 18f; setPadding(dp(16), dp(14), dp(16), dp(14)) }
            }
            setSelection(prefs.getInt("mode3", 0))
            background = rounded(panel, 10)
            setPadding(dp(12), 0, dp(12), 0)
        }
        top.addView(modeSpinner, lp(h = dp(52)))
        connectBtn = button("Connect", accent) { if (elm == null) connect() else disconnect() }
        top.addView(connectBtn, lp())
        statusText = text("Not connected", 15f, muted)
        top.addView(statusText, lp(weight = 1f).apply { width = 0 })
        root.addView(top)
        demoBanner = text("DEMO DATA — these readings are simulated, not from your car. Choose Bluetooth, Wi-Fi or USB to read the Prius.", 15f, Color.BLACK, true).apply {
            setBackgroundColor(warn); setPadding(dp(14), dp(8), dp(14), dp(8)); visibility = View.GONE
        }
        root.addView(demoBanner, lp(ViewGroup.LayoutParams.MATCH_PARENT, margin = 4))

        // --- tabs
        val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("Live data", "Faults", "Systems", "Console").forEachIndexed { i, name ->
            val b = button(name) { showTab(i) }
            tabButtons += b
            tabs.addView(b, lp(0, weight = 1f))
        }
        root.addView(tabs)

        content = FrameLayout(this)
        root.addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        liveView = buildLive(); faultView = buildFaults(); systemsView = buildSystems(); consoleView = buildConsole()
        listOf(liveView, faultView, systemsView, consoleView).forEach { content.addView(it) }
        return root
    }

    private fun showTab(i: Int) {
        listOf(liveView, faultView, systemsView, consoleView).forEachIndexed { j, v -> v.visibility = if (i == j) View.VISIBLE else View.GONE }
        tabButtons.forEachIndexed { j, b -> b.background = rounded(if (i == j) Color.parseColor("#2A3439") else panel, 10) }
    }

    private fun buildLive(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val landscape = resources.displayMetrics.widthPixels > resources.displayMetrics.heightPixels
        val perRow = if (landscape) 5 else 2
        var row: LinearLayout? = null
        Obd.livePids.forEachIndexed { i, p ->
            if (i % perRow == 0) {
                row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                col.addView(row)
            }
            val tile = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; background = rounded(panel); setPadding(dp(14), dp(10), dp(14), dp(12))
            }
            tile.addView(text(p.name, 15f, muted))
            val value = text("—", 34f, ink, true)
            tileValues[p.code] = value
            tile.addView(value)
            tile.addView(text(p.unit, 14f, muted))
            row!!.addView(tile, lp(0, weight = 1f, margin = 5))
        }
        // fill the last row so tiles keep equal width
        val rest = (perRow - Obd.livePids.size % perRow) % perRow
        repeat(rest) { row!!.addView(View(this), lp(0, weight = 1f, margin = 5)) }

        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        recordBtn = button("● Record trip", panel) { if (logWriter == null) startRecording() else stopRecording() }
        bar.addView(recordBtn, lp())
        recordInfo = text("Records every reading to a CSV file you can open in Excel.", 14f, muted)
        bar.addView(recordInfo, lp(0, weight = 1f))
        col.addView(bar)
        col.addView(text("“—” means the car did not report that reading. Hybrid battery % is the car's own state-of-charge reading (OBD PID 5B).", 13f, muted), lp())
        return ScrollView(this).apply { addView(col) }
    }

    private fun buildFaults(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bar.addView(button("Scan for faults", accent) { scanFaults() }, lp())
        bar.addView(button("Clear codes", panel) { confirmClear() }, lp())
        col.addView(bar)
        faultSummary = text("Connect, then press Scan. Reads the engine, hybrid system, ABS/brakes, airbag and power-steering computers. Clear codes clears the engine and hybrid codes only.", 16f, muted)
        col.addView(faultSummary, lp())
        faultList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(faultList)
        return ScrollView(this).apply { addView(col) }
    }

    private fun buildConsole(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val input = EditText(this).apply {
            hint = "Command, e.g. 0100 or ATRV"; setHintTextColor(muted); setTextColor(ink); textSize = 18f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            background = rounded(panel, 10); setPadding(dp(14), 0, dp(14), 0); isSingleLine = true
        }
        bar.addView(input, lp(0, dp(52), 1f))
        bar.addView(button("Send", accent) {
            val c = input.text.toString().trim()
            if (c.isNotEmpty()) sendRaw(c)
        }, lp())
        col.addView(bar)
        val reportBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        reportBar.addView(button("Vehicle report", accent) { runReport() }, lp())
        reportBar.addView(button("Copy report") { copyReport() }, lp())
        reportBar.addView(text("Read-only check of your adapter, car and Toyota modules. Send the report to add Toyota-specific data for your car.", 13f, muted), lp(0, weight = 1f))
        col.addView(reportBar)
        consoleLog = text("Send raw ELM327 / OBD2 commands. Useful for testing Prius-specific readings.\n", 14f, ink).apply {
            typeface = Typeface.MONOSPACE; setTextIsSelectable(true)
        }
        consoleScroll = ScrollView(this).apply { addView(consoleLog) }
        col.addView(consoleScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return col
    }

    private fun setStatus(s: String, color: Int = muted) { statusText.text = s; statusText.setTextColor(color) }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun log(s: String) {
        consoleLog.append(s + "\n")
        consoleScroll.post { consoleScroll.fullScroll(View.FOCUS_DOWN) }
    }

    // =====================================================================
    // Connection
    // =====================================================================

    private fun connect() {
        val mode = modeSpinner.selectedItemPosition
        prefs.edit().putInt("mode3", mode).apply()
        when (mode) {
            0 -> pickBluetooth()
            1 -> scanBle()
            2 -> askWifi()
            3 -> askUsb()
            4 -> startConnection(DemoTransport())
        }
    }

    private fun askWifi() {
        val host = EditText(this).apply { setText(prefs.getString("host", "192.168.0.10")); inputType = InputType.TYPE_CLASS_TEXT }
        val port = EditText(this).apply { setText(prefs.getInt("port", 35000).toString()); inputType = InputType.TYPE_CLASS_NUMBER }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0)
            addView(TextView(context).apply { text = "First join the adapter's Wi-Fi (often “WiFi_OBDII”) in the screen's Wi-Fi settings." })
            addView(TextView(context).apply { text = "\nAdapter address" }); addView(host)
            addView(TextView(context).apply { text = "Port" }); addView(port)
        }
        AlertDialog.Builder(this).setTitle("Wi-Fi adapter").setView(box)
            .setPositiveButton("Connect") { _, _ ->
                val h = host.text.toString().trim()
                val p = port.text.toString().toIntOrNull() ?: 35000
                prefs.edit().putString("host", h).putInt("port", p).apply()
                startConnection(WifiTransport(h, p))
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun askUsb() {
        val rates = arrayOf("38400 (most ELM327 cables)", "115200", "9600")
        val values = intArrayOf(38400, 115200, 9600)
        AlertDialog.Builder(this).setTitle("USB adapter speed")
            .setItems(rates) { _, i ->
                prefs.edit().putInt("baud", values[i]).apply()
                startConnection(UsbTransport(this, values[i]))
            }.show()
    }

    @SuppressLint("MissingPermission")
    private fun pickBluetooth() {
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 7)
            return
        }
        val bt = BluetoothAdapter.getDefaultAdapter()
        if (bt == null || !bt.isEnabled) { toast("Turn on Bluetooth first. Note: on many car screens apps can't use Bluetooth — use a Wi-Fi or USB adapter instead."); return }
        val devices = bt.bondedDevices.toList()
        if (devices.isEmpty()) { toast("No paired devices. Pair the OBD2 adapter in Bluetooth settings (PIN 1234 or 0000)."); return }
        val names = devices.map { (it.name ?: "Unknown") + "  " + it.address }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Choose your OBD2 adapter")
            .setItems(names) { _, i -> startConnection(BluetoothTransport(devices[i])) }.show()
    }

    // ---- Bluetooth LE (MUCAR BT200 Max and other BLE adapters) ----

    @SuppressLint("MissingPermission")
    private fun scanBle() {
        val needed = if (Build.VERSION.SDK_INT >= 31)
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= 23 && needed.any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) {
            requestPermissions(needed, 8); return
        }
        val bt = BluetoothAdapter.getDefaultAdapter()
        if (bt == null || !bt.isEnabled) { toast("Turn on Bluetooth first."); return }
        val scanner = bt.bluetoothLeScanner ?: run { toast("This screen does not support Bluetooth LE scanning."); return }

        val found = LinkedHashMap<String, Pair<android.bluetooth.BluetoothDevice, String>>()
        val cb = object : android.bluetooth.le.ScanCallback() {
            override fun onScanResult(type: Int, r: android.bluetooth.le.ScanResult) {
                val n = r.scanRecord?.deviceName ?: r.device.name ?: ""
                found[r.device.address] = r.device to n
            }
            override fun onScanFailed(code: Int) { log("Bluetooth LE scan failed (code $code)") }
        }
        val searching = AlertDialog.Builder(this).setTitle("Searching for Bluetooth LE adapters")
            .setMessage("Plug the adapter in and switch the car ON. Make sure the MUCAR app is closed so it isn't connected to the adapter.\n\nSearching for 10 seconds…")
            .setCancelable(false).show()
        try { scanner.startScan(cb) } catch (e: Exception) { searching.dismiss(); toast("Scan failed: ${e.message}"); return }
        android.os.Handler(mainLooper).postDelayed({
            try { scanner.stopScan(cb) } catch (_: Exception) {}
            searching.dismiss()
            val obdWords = listOf("MUCAR", "BT200", "OBD", "ELM", "LINK", "VGATE", "ICAR", "THINK", "CAR")
            val list = found.values.sortedWith(compareBy<Pair<android.bluetooth.BluetoothDevice, String>>(
                { (_, n) -> if (obdWords.any { n.uppercase().contains(it) }) 0 else if (n.isNotEmpty()) 1 else 2 },
                { (_, n) -> n }))
            log("Bluetooth LE scan: ${list.size} device(s): " + list.joinToString { (d, n) -> "${n.ifEmpty { "unnamed" }} ${d.address}" })
            if (list.isEmpty()) {
                AlertDialog.Builder(this).setTitle("No Bluetooth LE devices found")
                    .setMessage("Check the adapter is plugged in and the car is ON." +
                        (if (Build.VERSION.SDK_INT <= 30) " On this Android version, Location must also be switched ON for Bluetooth LE scanning." else ""))
                    .setPositiveButton("OK", null).show()
                return@postDelayed
            }
            val labels = list.map { (d, n) -> n.ifEmpty { "Unnamed device" } + "   " + d.address }.toTypedArray()
            AlertDialog.Builder(this).setTitle("Choose your OBD2 adapter")
                .setItems(labels) { _, i -> startConnection(BleTransport(applicationContext, list[i].first)) }
                .setNegativeButton("Cancel", null).show()
        }, 10_000)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 7 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) pickBluetooth()
        if (requestCode == 8) {
            if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) scanBle()
            else toast("Bluetooth LE needs the Nearby devices / Location permission to find the adapter.")
        }
    }

    private fun startConnection(t: Transport) {
        setStatus("Connecting to ${t.name}…", warn)
        connectBtn.isEnabled = false
        scope.launch {
            try {
                val version = withContext(Dispatchers.IO) {
                    t.open()
                    val e = Elm327(t)
                    e.initialise()
                    transport = t; elm = e
                    e.adapterVersion
                }
                setStatus("Connected · ${t.name} · $version", accent)
                demoBanner.visibility = if (t is DemoTransport) View.VISIBLE else View.GONE
                refreshSystems()
                connectBtn.text = "Disconnect"
                log("Connected via ${t.name} ($version), protocol ${elm?.protocol}")
                if (t is BleTransport) log(t.profile + "Data channel:\n" + t.channel)
                startPolling()
            } catch (e: UsbPermissionNeeded) {
                withContext(Dispatchers.IO) { t.close() }
                requestUsbPermission(e.device)
                setStatus(e.message ?: "", warn)
            } catch (e: Exception) {
                withContext(Dispatchers.IO) { t.close() }
                setStatus("Connection failed", bad)
                log("Connection failed: ${e.message}")
                AlertDialog.Builder(this@MainActivity).setTitle("Could not connect")
                    .setMessage(e.message ?: e.toString()).setPositiveButton("OK", null).show()
            } finally {
                connectBtn.isEnabled = true
            }
        }
    }

    private fun requestUsbPermission(device: android.hardware.usb.UsbDevice) {
        val manager = getSystemService(Context.USB_SERVICE) as UsbManager
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val intent = Intent("com.prius.monitor.USB_PERMISSION").setPackage(packageName)
        manager.requestPermission(device, PendingIntent.getBroadcast(this, 0, intent, flags))
    }

    private fun disconnect() {
        pollJob?.cancel(); pollJob = null
        stopRecording()
        val t = transport
        transport = null; elm = null
        if (t != null) Thread { t.close() }.start()
        if (::connectBtn.isInitialized) {
            connectBtn.text = "Connect"
            demoBanner.visibility = View.GONE
            refreshSystems()
            setStatus("Not connected")
            tileValues.values.forEach { it.text = "—" }
        }
    }

    private fun lostConnection(e: Exception) {
        log("Connection lost: ${e.message}")
        disconnect()
        setStatus("Connection lost — press Connect", bad)
    }

    // =====================================================================
    // Live data
    // =====================================================================

    private fun startPolling() {
        pollJob?.cancel()
        pollJob = scope.launch {
            val misses = mutableMapOf<String, Int>()
            while (isActive) {
                val e = elm ?: break
                for (p in Obd.livePids) {
                    if ((misses[p.code] ?: 0) >= 3) continue // car doesn't support it; stop asking
                    val v = try {
                        withContext(Dispatchers.IO) { e.readPid(p) }
                    } catch (ex: CancellationException) { throw ex
                    } catch (ex: Exception) { lostConnection(ex); return@launch }
                    if (v == null) misses[p.code] = (misses[p.code] ?: 0) + 1 else misses[p.code] = 0
                    latest[p.code] = v
                    tileValues[p.code]?.text = v?.let { format(it, p.decimals) } ?: "—"
                    colourTile(p.code, v)
                }
                writeLogRow()
                delay(200)
            }
        }
    }

    private fun format(v: Double, decimals: Int) =
        if (decimals == 0) Math.round(v).toString() else String.format(Locale.US, "%.${decimals}f", v)

    /** Warning colours for values worth a driver's attention. */
    private fun colourTile(code: String, v: Double?) {
        val tv = tileValues[code] ?: return
        tv.setTextColor(
            when {
                v == null -> muted
                code == "05" && v >= 105 -> bad            // engine overheating
                code == "42" && v < 12.0 -> bad            // 12V battery low
                code == "42" && v < 12.6 -> warn
                code == "5B" && v < 30 -> warn             // hybrid battery low
                else -> ink
            }
        )
    }

    // ---- trip recording ----

    private fun startRecording() {
        if (elm == null) { toast("Connect first."); return }
        try {
            val dir = File(getExternalFilesDir(null), "trips").apply { mkdirs() }
            val name = "trip_" + SimpleDateFormat("yyyy-MM-dd_HH-mm", Locale.US).format(Date()) + ".csv"
            val f = File(dir, name)
            val w = FileWriter(f)
            w.write("time," + Obd.livePids.joinToString(",") { "${it.name} (${it.unit})" } + "\n")
            logWriter = w; logFile = f; logRows = 0
            recordBtn.text = "■ Stop recording"; recordBtn.background = rounded(bad, 10)
            recordInfo.text = "Recording to ${f.absolutePath}"
        } catch (e: Exception) { toast("Could not start recording: ${e.message}") }
    }

    private fun writeLogRow() {
        val w = logWriter ?: return
        try {
            val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            w.write(time + "," + Obd.livePids.joinToString(",") { p -> latest[p.code]?.let { format(it, maxOf(p.decimals, 1)) } ?: "" } + "\n")
            logRows++
            if (logRows % 10 == 0) { w.flush(); recordInfo.text = "Recording · $logRows rows · ${logFile?.name}" }
        } catch (_: Exception) {}
    }

    private fun stopRecording() {
        val w = logWriter ?: return
        try { w.close() } catch (_: Exception) {}
        logWriter = null
        if (::recordBtn.isInitialized) {
            recordBtn.text = "● Record trip"; recordBtn.background = rounded(panel, 10)
            recordInfo.text = "Saved $logRows rows to ${logFile?.absolutePath}"
        }
    }

    // =====================================================================
    // Faults
    // =====================================================================

    private fun scanFaults() {
        val e = elm ?: run { toast("Connect first."); return }
        faultSummary.text = "Scanning…"; faultSummary.setTextColor(warn)
        faultList.removeAllViews()
        scope.launch {
            try {
                val (std, modules) = withContext(Dispatchers.IO) {
                    val s = e.readDtcs("03", "Stored") + e.readDtcs("07", "Pending") + e.readDtcs("0A", "Permanent")
                    Pair(s, Obd.toyotaModules.map { e.readModuleDtcs(it) })
                }
                val codes = (std + modules.flatMap { it.codes }).distinctBy { it.code + it.ecu + it.kind }
                val time = SimpleDateFormat("HH:mm", Locale.US).format(Date())
                val checked = "Engine & hybrid system: checked\n" + modules.joinToString("\n") { r ->
                    r.module.name + ": " + when {
                        !r.answered -> "no reply (not supported yet on this car)"
                        r.codes.isEmpty() -> "checked, no codes"
                        else -> "${r.codes.size} code${if (r.codes.size > 1) "s" else ""}"
                    }
                }
                faultList.addView(text(checked, 15f, muted), lp(ViewGroup.LayoutParams.MATCH_PARENT))
                modules.forEach { moduleStatus[it.module.name] = it }
                refreshSystems()
                if (codes.isEmpty()) {
                    faultSummary.text = "No fault codes found ($time)."; faultSummary.setTextColor(accent)
                } else {
                    faultSummary.text = "${codes.size} fault code${if (codes.size > 1) "s" else ""} found ($time)."
                    faultSummary.setTextColor(bad)
                    codes.forEach { faultList.addView(faultCard(it), lp(ViewGroup.LayoutParams.MATCH_PARENT)) }
                }
                log("Fault scan: " + if (codes.isEmpty()) "none" else codes.joinToString { "${it.code} (${it.ecu}, ${it.kind})" })
            } catch (ex: Exception) {
                faultSummary.text = "Scan failed: ${ex.message}"; faultSummary.setTextColor(bad)
            }
        }
    }

    private fun faultCard(d: Dtc): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; background = rounded(panel); setPadding(dp(16), dp(12), dp(16), dp(14))
        val head = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(text(d.code, 26f, if (d.kind == "Pending") warn else bad, true), lp(margin = 0))
        head.addView(text("   ${d.ecu} · ${d.kind}", 15f, muted), lp(margin = 0))
        addView(head)
        addView(text(d.description, 17f, ink))
    }

    private fun confirmClear() {
        val e = elm ?: run { toast("Connect first."); return }
        AlertDialog.Builder(this).setTitle("Clear fault codes?")
            .setMessage("This turns off the warning light and erases the stored codes and their freeze-frame data. " +
                "If the problem is still there, the codes will come back.\n\nDo this with the car ON but stopped (parked).")
            .setPositiveButton("Clear") { _, _ ->
                scope.launch {
                    try {
                        val n = withContext(Dispatchers.IO) { e.clearDtcs() }
                        toast(if (n > 0) "Codes cleared ($n module${if (n > 1) "s" else ""} confirmed)." else "The car did not confirm. Make sure it is ON and parked.")
                        log("Clear codes: $n modules confirmed")
                        scanFaults()
                    } catch (ex: Exception) { toast("Clear failed: ${ex.message}") }
                }
            }
            .setNegativeButton("Cancel", null).show()
    }

    // =====================================================================
    // Console
    // =====================================================================

    private fun sendRaw(cmd: String) {
        val e = elm ?: run { toast("Connect first."); return }
        log("> $cmd")
        scope.launch {
            try {
                val r = withContext(Dispatchers.IO) { e.command(cmd.uppercase(), 6000) }
                log(r.ifBlank { "(no reply)" })
            } catch (ex: Exception) { log("Error: ${ex.message}") }
        }
    }

    // =====================================================================
    // Systems: what the app can read on this car, honestly labelled
    // =====================================================================

    private fun buildSystems(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(text("What this app can check on your Prius. A system is marked working only after your car has answered.", 15f, muted), lp())
        systemsList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(systemsList)

        col.addView(text("How to use a fault code", 19f, ink, true), lp())
        col.addView(text(
            "1. Read the codes and note which computer reported them.\n" +
            "2. Compare live readings with normal values (for example coolant 80–100 °C when warm, 12V battery 13.5–14.8 V when READY).\n" +
            "3. Check related systems: a hybrid fault often sets brake codes too, so fix the hybrid (P) code first.\n" +
            "4. A code says what the car detected, not which part is broken. Confirm with a test before replacing parts.\n" +
            "5. After a repair, clear the codes, drive, and scan again to confirm they stay away.", 16f, ink), lp())
        col.addView(text(
            "SAFETY: The orange cables and the hybrid battery carry dangerous high voltage. Never open the battery or disconnect orange cables. " +
            "Airbag codes are never cleared by this app. Leave high-voltage, airbag and brake repairs to a qualified hybrid technician.", 16f, Color.BLACK, true).apply {
            setBackgroundColor(warn); setPadding(dp(14), dp(12), dp(14), dp(12))
        }, lp(ViewGroup.LayoutParams.MATCH_PARENT))
        refreshSystems()
        return ScrollView(this).apply { addView(col) }
    }

    private fun refreshSystems() {
        if (!::systemsList.isInitialized) return
        systemsList.removeAllViews()
        val connected = elm != null && transport !is DemoTransport
        val ok = "Working" to accent
        val std = (if (connected) "Working — standard OBD2" else "Supported — standard OBD2") to (if (connected) accent else ink)
        val enhanced = "Needs Toyota data — run Vehicle report (Console tab)" to warn
        val rows = mutableListOf(
            Triple("Engine & emissions", "Speed, RPM, coolant, load, throttle, air temps, fuel level; engine fault codes.", std),
            Triple("Hybrid system — codes & charge", "Hybrid fault codes and hybrid battery charge % (PID 5B).", std),
            Triple("12V battery", "Charging voltage. Low readings set many false faults — check it first.", std),
        )
        for (m in Obd.toyotaModules) {
            val r = moduleStatus[m.name]
            val st = when {
                r == null -> "Not tested yet — run Scan for faults" to muted
                r.answered -> ok.first + " — fault codes readable" to accent
                else -> "No reply — needs Toyota-specific setup" to warn
            }
            rows += Triple(m.name, m.detail, st)
        }
        rows += listOf(
            Triple("Hybrid battery blocks", "Voltage, temperature and resistance of each block; cooling fan.", enhanced),
            Triple("Inverter & motor-generators", "Inverter temperature and cooling, MG1/MG2 speed and torque.", enhanced),
            Triple("Transaxle, A/C and body", "Transaxle temperature, electric A/C compressor, body computer.", enhanced),
            Triple("Suspension, shocks, brake wear", "No sensors in the car — needs a physical inspection.", "Physical check only" to muted),
        )
        for ((name, detail, st) in rows) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; background = rounded(panel); setPadding(dp(16), dp(10), dp(16), dp(10)); gravity = Gravity.CENTER_VERTICAL
            }
            val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            left.addView(text(name, 18f, ink, true))
            left.addView(text(detail, 14f, muted))
            card.addView(left, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f))
            card.addView(text(st.first, 16f, st.second, true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            systemsList.addView(card, lp(ViewGroup.LayoutParams.MATCH_PARENT, margin = 4))
        }
    }

    // ---- vehicle report ----

    private fun runReport() {
        val e = elm ?: run { toast("Connect first."); return }
        log("\nRunning vehicle report… (about 1 minute; keep the car ON)")
        scope.launch {
            try {
                val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
                val body = withContext(Dispatchers.IO) { e.vehicleReport() }
                val ble = (transport as? BleTransport)?.let { it.profile + "Data channel:\n" + it.channel + "\n" } ?: ""
                val head = "PriusMonitor Pro vehicle report · $stamp\nConnection: ${transport?.name} · protocol ${e.protocol}\n" + ble +
                    (if (transport is DemoTransport) "DEMO — not a real car\n" else "") + "\n"
                lastReport = head + body
                log(lastReport)
                val saved = withContext(Dispatchers.IO) {
                    try {
                        val dir = File(getExternalFilesDir(null), "reports").apply { mkdirs() }
                        File(dir, "report_" + SimpleDateFormat("yyyy-MM-dd_HH-mm", Locale.US).format(Date()) + ".txt")
                            .apply { writeText(lastReport) }.absolutePath
                    } catch (_: Exception) { null }
                }
                log(if (saved != null) "Report saved: $saved\nPress Copy report, or photograph this screen, and send it to Claude." else "Report done (could not save file). Press Copy report.")
            } catch (ex: Exception) { log("Report failed: ${ex.message}") }
        }
    }

    private fun copyReport() {
        if (lastReport.isEmpty()) { toast("Run Vehicle report first."); return }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("PriusMonitor report", lastReport))
        toast("Report copied. Paste it into a message to send it.")
    }
}
