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

/** Toyota-specific hybrid block reads; off until shown not to disturb the car's network. */
private const val HV_BLOCKS_ENABLED = false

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
    private lateinit var fuelView: View
    private val fuel by lazy { FuelTracker(getSharedPreferences("fuel", Context.MODE_PRIVATE)) }
    private val fuelValues = mutableMapOf<String, TextView>()
    private lateinit var fuelInfo: TextView
    private lateinit var fuelHistory: TextView
    private lateinit var serviceView: View
    private lateinit var serviceList: LinearLayout
    private lateinit var odoText: TextView
    private lateinit var healthText: TextView
    private val maint by lazy { Maintenance(getSharedPreferences("service", Context.MODE_PRIVATE)) { fuel.lifetimeKm } }
    private var coolantMax: Double? = null
    private var voltMin: Double? = null
    private var lastServiceRefresh = 0L
    private val health = HealthTracker()
    private var monitor: MonitorStatus? = null
    private var firstCodeCount: Int? = null
    private var lastStatusRead = 0L
    private var lastBlocksRead = 0L
    @Volatile private var pollPaused = false
    private val demoText = "DEMO DATA — these readings are simulated, not from your car. Choose Bluetooth, Wi-Fi or USB to read the Prius."
    private var finderJob: Job? = null
    private var blocks: DoubleArray? = null
    private var blockFailures = 0
    private val blockViews = mutableListOf<TextView>()
    private lateinit var blockSummary: TextView
    private lateinit var alertBanner: TextView
    private val activeAlerts = mutableSetOf<String>()
    private val snoozedUntil = mutableMapOf<String, Long>()
    private val tone by lazy { try { android.media.ToneGenerator(android.media.AudioManager.STREAM_NOTIFICATION, 90) } catch (_: Exception) { null } }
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
        demoBanner = text(demoText, 15f, Color.BLACK, true).apply {
            setBackgroundColor(warn); setPadding(dp(14), dp(8), dp(14), dp(8)); visibility = View.GONE
        }
        root.addView(demoBanner, lp(ViewGroup.LayoutParams.MATCH_PARENT, margin = 4))
        alertBanner = text("", 18f, Color.WHITE, true).apply {
            setBackgroundColor(bad); setPadding(dp(14), dp(10), dp(14), dp(10)); visibility = View.GONE
            setOnClickListener {
                val until = System.currentTimeMillis() + 10 * 60_000
                activeAlerts.forEach { snoozedUntil[it] = until }
                visibility = View.GONE
                toast("Warnings hidden for 10 minutes.")
            }
        }
        root.addView(alertBanner, lp(ViewGroup.LayoutParams.MATCH_PARENT, margin = 4))

        // --- tabs
        val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("Live data", "Fuel", "Service", "Faults", "Systems", "Console").forEachIndexed { i, name ->
            val b = button(name) { showTab(i) }
            tabButtons += b
            tabs.addView(b, lp(0, weight = 1f))
        }
        root.addView(tabs)

        content = FrameLayout(this)
        root.addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        liveView = buildLive(); fuelView = buildFuel(); serviceView = buildService(); faultView = buildFaults(); systemsView = buildSystems(); consoleView = buildConsole()
        listOf(liveView, fuelView, serviceView, faultView, systemsView, consoleView).forEach { content.addView(it) }
        return root
    }

    private fun showTab(i: Int) {
        if (i == 2) refreshService()
        listOf(liveView, fuelView, serviceView, faultView, systemsView, consoleView).forEachIndexed { j, v -> v.visibility = if (i == j) View.VISIBLE else View.GONE }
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
        col.addView(text("Hybrid battery blocks (experimental)", 18f, ink, true), lp())
        blockSummary = text(if (HV_BLOCKS_ENABLED) "Connect to read the 14 block voltages from the hybrid computer."
            else "Paused for safety: reading these Toyota blocks needs more testing on this car.", 14f, muted)
        col.addView(blockSummary, lp())
        for (r in 0 until 2) {
            val br = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (c in 0 until 7) {
                val n = r * 7 + c + 1
                val t = text("B$n\n—", 15f, ink, true).apply {
                    gravity = Gravity.CENTER; background = rounded(panel, 8); setPadding(dp(4), dp(6), dp(4), dp(6))
                }
                blockViews += t
                br.addView(t, lp(0, weight = 1f, margin = 3))
            }
            col.addView(br)
        }
        col.addView(text("“—” means the car did not report that reading. Hybrid battery % is the car's own state-of-charge reading (OBD PID 5B). " +
            "Block voltages are read every 10 seconds; what matters is how far apart they are, not the exact values.", 13f, muted), lp())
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

        reportBar.addView(button("Share report") { shareReport() }, lp())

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
                health.reset(); monitor = null; firstCodeCount = null; lastStatusRead = 0L
                blocks = null; blockFailures = 0; lastBlocksRead = 0L
                activeAlerts.clear(); snoozedUntil.clear()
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
        finderJob?.cancel(); finderJob = null
        pollJob?.cancel(); pollJob = null
        fuel.pause()
        stopRecording()
        val t = transport
        transport = null; elm = null
        if (t != null) Thread { t.close() }.start()
        if (::connectBtn.isInitialized) {
            connectBtn.text = "Connect"
            demoBanner.visibility = View.GONE
            alertBanner.visibility = View.GONE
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
            val missSince = mutableMapOf<String, Long>()
            log("Car reports these live readings: " + e0supported())
            // Speed, RPM and fuel flow every cycle (for accurate distance and fuel);
            // the other readings take turns, two per cycle.
            val fastCodes = setOf("0D", "0C")
            val fast = Obd.livePids.filter { it.code in fastCodes } + listOf(Obd.maf, Obd.fuelRate)
            val slow = Obd.livePids.filter { it.code !in fastCodes } + listOf(Obd.lambda, Obd.stft, Obd.ltft)
            var turn = 0
            suspend fun readOne(e: Elm327, p: Pid): Boolean {
                // Readings the car says it supports are always asked for: a missed answer over
                // Bluetooth is only late, not unsupported. Unknown ones are retried every minute.
                val sup = e.supported
                if (sup.isNotEmpty() && p.code !in sup) { latest[p.code] = null; tileValues[p.code]?.text = "—"; return true }
                if (sup.isEmpty() && (misses[p.code] ?: 0) >= 3) {
                    if (System.currentTimeMillis() - (missSince[p.code] ?: 0L) < 60_000) { latest[p.code] = null; return true }
                    misses[p.code] = 0
                }
                val v = try {
                    withContext(Dispatchers.IO) { e.readPid(p) }
                } catch (ex: CancellationException) { throw ex
                } catch (ex: Exception) { lostConnection(ex); return false }
                if (v == null) {
                    misses[p.code] = (misses[p.code] ?: 0) + 1
                    if (misses[p.code] == 3) missSince[p.code] = System.currentTimeMillis()
                    if (p.code in e.supported && (misses[p.code] ?: 0) < 3) return true // keep the last value briefly
                } else misses[p.code] = 0
                latest[p.code] = v
                tileValues[p.code]?.text = v?.let { format(it, p.decimals) } ?: "—"
                colourTile(p.code, v)
                return true
            }
            while (isActive) {
                if (pollPaused) { delay(500); continue }
                val e = elm ?: break
                for (p in fast) if (!readOne(e, p)) return@launch
                repeat(2) { if (!readOne(e, slow[turn++ % slow.size])) return@launch }
                fuel.update(System.currentTimeMillis(), latest["0D"], latest["0C"], latest["10"],
                    latest["44"], latest["06"], latest["07"], latest["5E"])
                val now = System.currentTimeMillis()
                health.update(now, latest["05"], latest["0C"], latest["5B"])
                // Hybrid block reads are paused until they are proven safe on this car (see README).
                if (HV_BLOCKS_ENABLED && now - lastBlocksRead > 10_000 && blockFailures < 6) {
                    lastBlocksRead = now
                    val b = try { withContext(Dispatchers.IO) { e.readHybridBlocks() } }
                        catch (ex: CancellationException) { throw ex } catch (ex: Exception) { lostConnection(ex); return@launch }
                    if (b != null) { blocks = b; blockFailures = 0 } else {
                        blockFailures++
                        if (blockFailures == 1 || blockFailures == 6) log("Hybrid block read incomplete (attempt $blockFailures). Adapter replied: ${e.lastBlocksRaw.take(400)}")
                    }
                    updateBlocks()
                    refreshSystems()
                }
                if (now - lastStatusRead > 30_000) {
                    lastStatusRead = now
                    val st = try { withContext(Dispatchers.IO) { MonitorStatus.parse(e.request("0101")) } }
                        catch (ex: CancellationException) { throw ex } catch (ex: Exception) { lostConnection(ex); return@launch }
                    if (st != null) { monitor = st; if (firstCodeCount == null) firstCodeCount = st.codeCount }
                }
                checkAlerts()
                updateFuelView()
                writeLogRow()
                delay(50)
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
            w.write("time," + Obd.livePids.joinToString(",") { "${it.name} (${it.unit})" } + ",Air flow (g/s),Fuel flow (L/h),km/L now\n")
            logWriter = w; logFile = f; logRows = 0
            recordBtn.text = "■ Stop recording"; recordBtn.background = rounded(bad, 10)
            recordInfo.text = "Recording to ${f.absolutePath}"
        } catch (e: Exception) { toast("Could not start recording: ${e.message}") }
    }

    private fun writeLogRow() {
        val w = logWriter ?: return
        try {
            val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            w.write(time + "," + Obd.livePids.joinToString(",") { p -> latest[p.code]?.let { format(it, maxOf(p.decimals, 1)) } ?: "" } +
                "," + (latest["10"]?.let { format(it, 2) } ?: "") + "," + (fuel.litresPerHour?.let { format(it, 2) } ?: "") +
                "," + (fuel.kmPerLitreNow?.let { format(it, 1) } ?: "") + "\n")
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
                        !r.answered && r.present -> "responds, but refuses the fault-code requests tried (not readable yet)"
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
                log("Fault scan: " + (if (codes.isEmpty()) "none" else codes.joinToString { "${it.code} (${it.ecu}, ${it.kind})" }) + "\n" + checked)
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
                r.present -> "Responds — fault codes need a different request" to warn
                else -> "No reply — needs Toyota-specific setup" to warn
            }
            rows += Triple(m.name, m.detail, st)
        }
        rows += listOf(
            Triple("Hybrid battery blocks", "Voltage of each of the 14 blocks (temperatures and resistance still to come).",
                if (blocks != null) "Working — block voltages (experimental)" to accent else if (blockFailures >= 6) "Not readable on this connection" to warn else enhanced),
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

    // =====================================================================
    // Fuel
    // =====================================================================

    private fun numberInput(hint: String, value: String = "") = EditText(this).apply {
        this.hint = hint; setText(value); textSize = 18f
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
    }

    private fun dialogBox(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0); views.forEach { addView(it) }
    }

    private fun buildFuel(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val tiles = listOf(
            "now" to "km/L now", "flow" to "Fuel flow L/h", "trip" to "Trip km/L",
            "tripkm" to "Trip distance km", "tripl" to "Trip fuel L", "ev" to "Electric driving %",
            "fill" to "Since fill-up km/L", "fillkm" to "Since fill-up km", "filll" to "Since fill-up fuel L", "time" to "Trip time",
        )
        var row: LinearLayout? = null
        tiles.forEachIndexed { i, (key, label) ->
            if (i % 5 == 0) { row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }; col.addView(row) }
            val tile = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = rounded(panel); setPadding(dp(14), dp(10), dp(14), dp(12)) }
            tile.addView(text(label, 15f, muted))
            val v = text("—", 34f, if (key == "now" || key == "fill") accent else ink, true)
            fuelValues[key] = v; tile.addView(v)
            row!!.addView(tile, lp(0, weight = 1f, margin = 5))
        }
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bar.addView(button("Fill-up", accent) { askFillUp() }, lp())
        bar.addView(button("Reset trip") {
            AlertDialog.Builder(this).setTitle("Reset trip?").setMessage("Sets trip distance, fuel and time to zero. Fill-up figures and calibration are kept.")
                .setPositiveButton("Reset") { _, _ -> fuel.resetTrip(); updateFuelView() }.setNegativeButton("Cancel", null).show()
        }, lp())
        bar.addView(button("Calibrate distance") { askDistance() }, lp())
        col.addView(bar)
        fuelInfo = text("", 14f, muted); col.addView(fuelInfo, lp())
        col.addView(text(
            "How it works: fuel is calculated from the engine's airflow sensor, and distance from road speed — not from the Prius display. " +
            "For real accuracy, fill the tank to full and press Fill-up with the litres and odometer each time. From the second fill-up, " +
            "the app shows your true km/L and corrects itself, as long as it was connected for most of the driving in between.", 14f, muted), lp())
        col.addView(text("Fill-up history", 18f, ink, true), lp())
        fuelHistory = text("", 15f, ink); col.addView(fuelHistory, lp())
        updateFuelView()
        return ScrollView(this).apply { addView(col) }
    }

    private fun updateFuelView() {
        if (!::fuelInfo.isInitialized) return
        fun f(v: Double?, d: Int = 1) = v?.let { format(it, d) } ?: "—"
        val moving = (latest["0D"] ?: 0.0) > 3
        fuelValues["now"]?.text = when {
            elm == null -> "—"
            moving && fuel.litresPerHour == 0.0 -> "EV"
            else -> f(fuel.kmPerLitreNow)
        }
        fuelValues["flow"]?.text = f(fuel.litresPerHour, 2)
        fuelValues["trip"]?.text = f(fuel.tripKmPerLitre)
        fuelValues["tripkm"]?.text = f(fuel.tripKm)
        fuelValues["tripl"]?.text = f(fuel.tripLitres, 2)
        fuelValues["ev"]?.text = f(fuel.evShare, 0)
        fuelValues["fill"]?.text = f(fuel.fillKmPerLitre)
        fuelValues["fillkm"]?.text = f(fuel.fillKm)
        fuelValues["filll"]?.text = f(fuel.fillLitres, 2)
        val sec = fuel.tripSeconds.toLong()
        fuelValues["time"]?.text = String.format(Locale.US, "%d:%02d", sec / 3600, (sec % 3600) / 60)
        fuelInfo.text = "Fuel source: ${if (elm == null) "not connected" else fuel.source} · " +
            "fuel calibration ${format((fuel.fuelCorrection - 1) * 100, 1)}% · distance calibration ${format((fuel.distanceCorrection - 1) * 100, 1)}%"
        fuelHistory.text = fuel.history.joinToString("\n").ifEmpty { "No fill-ups recorded yet." }

        // health tracking for the Service tab
        latest["05"]?.let { c -> coolantMax = maxOf(coolantMax ?: c, c) }
        latest["42"]?.let { v -> if ((latest["0C"] ?: 0.0) >= 0 && v > 5) voltMin = minOf(voltMin ?: v, v) }
        if (::healthText.isInitialized && serviceView.visibility == View.VISIBLE) {
            healthText.text = healthReport()
            if (System.currentTimeMillis() - lastServiceRefresh > 30_000) refreshService()
        }
    }

    private fun askFillUp() {
        val litres = numberInput("Litres added (tank filled to full)")
        val odo = numberInput("Odometer (km)", maint.odometer?.let { Math.round(it).toString() } ?: "")
        AlertDialog.Builder(this).setTitle("Fill-up")
            .setView(dialogBox(TextView(this).apply { text = "Fill the tank to full (until the pump clicks off), then enter:" }, litres, odo))
            .setPositiveButton("Save") { _, _ ->
                val l = litres.text.toString().toDoubleOrNull()
                val o = odo.text.toString().toDoubleOrNull()
                if (l == null || o == null || l <= 0 || o <= 0) { toast("Enter both the litres and the odometer."); return@setPositiveButton }
                val msg = fuel.fillUp(l, o)
                maint.setOdometer(o)
                updateFuelView(); refreshService()
                AlertDialog.Builder(this).setTitle("Fill-up saved").setMessage(msg).setPositiveButton("OK", null).show()
            }.setNegativeButton("Cancel", null).show()
    }

    private fun askDistance() {
        val real = numberInput("Real distance (km)")
        AlertDialog.Builder(this).setTitle("Calibrate distance")
            .setView(dialogBox(TextView(this).apply {
                text = "Press Reset trip, drive a distance you know exactly (for example between motorway kilometre markers, at least 10 km), then enter it here.\n\nApp measured: ${format(fuel.tripKm, 2)} km"
            }, real))
            .setPositiveButton("Calibrate") { _, _ ->
                val r = real.text.toString().toDoubleOrNull() ?: return@setPositiveButton
                toast(fuel.calibrateDistance(r)); updateFuelView()
            }
            .setNeutralButton("Reset calibration") { _, _ -> fuel.resetCalibration(); updateFuelView(); toast("Calibration reset.") }
            .setNegativeButton("Cancel", null).show()
    }

    // =====================================================================
    // Service: maintenance reminders and health checks
    // =====================================================================

    private fun buildService(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        bar.addView(button("Update odometer", accent) { askOdometer() }, lp())
        odoText = text("", 17f, ink, true); bar.addView(odoText, lp(0, weight = 1f))
        col.addView(bar)

        col.addView(text("Health checks (live, while connected)", 19f, ink, true), lp())
        healthText = text("", 16f, ink).apply { background = rounded(panel); setPadding(dp(16), dp(12), dp(16), dp(12)) }
        col.addView(healthText, lp(ViewGroup.LayoutParams.MATCH_PARENT))

        col.addView(text("Service reminders — tap an item to record a service or change its interval", 19f, ink, true), lp())
        serviceList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(serviceList)
        col.addView(text(
            "The Prius has no sensors for oil condition, brake fluid or coolant age, so these reminders work from your odometer and the calendar. " +
            "Default intervals are for hot, dusty conditions; check them against your owner's manual or workshop and adjust. " +
            "Also check fluid levels by eye once a month: engine oil (dipstick), engine and inverter coolant, brake fluid and washer fluid.", 14f, muted), lp())
        refreshService()
        return ScrollView(this).apply { addView(col) }
    }

    private fun healthReport(): String {
        if (elm == null) return "Connect to the car to check the 12V battery, cooling system and engine fuel mixture."
        val lines = mutableListOf<String>()
        val v = latest["42"]
        lines += when {
            v == null -> "12V battery: no reading."
            v < 12.0 -> "12V battery: ${format(v, 1)} V — LOW. Have the 12V battery tested soon."
            v < 13.2 -> "12V battery: ${format(v, 1)} V — charging looks weak (normal when READY is 13.5–14.8 V)."
            v > 15.0 -> "12V battery: ${format(v, 1)} V — too high; have the charging system checked."
            else -> "12V battery: ${format(v, 1)} V — OK."
        }
        val m = monitor
        lines.add(0, when {
            m == null -> "Check-engine light: reading…"
            m.milOn -> "Check-engine light: ON — ${m.codeCount} code(s) stored. Open Faults → Scan for faults."
            m.codeCount > 0 -> "Check-engine light: off, but ${m.codeCount} code(s) stored. Open Faults → Scan for faults."
            else -> "Check-engine light: off, no codes stored."
        })
        if (m != null) lines += if (m.incomplete.isEmpty()) "Emission self-tests: all ${m.supportedCount} complete — ready for inspection."
            else "Emission self-tests: ${m.supportedCount - m.incomplete.size} of ${m.supportedCount} complete. Not yet: ${m.incomplete.joinToString()}. Normal after clearing codes or a battery disconnect; they complete with a few days of mixed driving."
        val cool = health.cooling()
        lines += "Cooling performance — ${cool.rating.label.uppercase()}: ${cool.text}"
        val st = latest["06"]; val lt = latest["07"]
        if (st != null || lt != null) {
            val total = (st ?: 0.0) + (lt ?: 0.0)
            lines += when {
                total > 15 -> "Fuel mixture: trims +${format(total, 0)}% — engine is running lean. Possible air leak, dirty airflow sensor or weak fuel supply."
                total < -15 -> "Fuel mixture: trims ${format(total, 0)}% — engine is running rich. Possible leaking injector or sensor fault."
                else -> "Fuel mixture: trims ${if (total >= 0) "+" else ""}${format(total, 0)}% — OK (within ±15%)."
            }
        } else lines += "Fuel mixture: shows once the engine has run."
        blocks?.let { b ->
            val spread = b.max() - b.min()
            val low = b.indexOfFirst { it == b.min() } + 1
            lines += "Hybrid battery blocks — " + when {
                spread > 0.6 -> "CHECK: ${format(spread, 2)} V between blocks (block $low lowest). A weak block — have the hybrid battery tested."
                spread > 0.3 -> "WATCH: ${format(spread, 2)} V between blocks (block $low lowest). Compare again under acceleration; above 0.6 V needs attention."
                else -> "GOOD: blocks within ${format(spread, 2)} V of each other."
            }
        }
        val hv = health.hybridBattery()
        lines += "Hybrid battery behaviour — ${hv.rating.label.uppercase()}: ${hv.text}"
        return lines.joinToString("\n")
    }

    private fun refreshService() {
        if (!::serviceList.isInitialized) return
        lastServiceRefresh = System.currentTimeMillis()
        odoText.text = maint.odometer?.let { "Odometer about ${String.format(Locale.US, "%,d", Math.round(it))} km" }
            ?: "Enter your odometer to start tracking"
        healthText.text = healthReport()
        serviceList.removeAllViews()
        val order = listOf(Due.OVERDUE, Due.SOON, Due.UNKNOWN, Due.OK)
        for (st in maint.items.map { maint.status(it) }.sortedBy { order.indexOf(it.due) }) {
            val (label, colour) = when (st.due) {
                Due.OVERDUE -> "OVERDUE" to bad
                Due.SOON -> "DUE SOON" to warn
                Due.OK -> "OK" to accent
                Due.UNKNOWN -> "NOT SET" to muted
            }
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; background = rounded(panel); setPadding(dp(16), dp(10), dp(16), dp(10)); gravity = Gravity.CENTER_VERTICAL
                setOnClickListener { editService(st.item) }
            }
            val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            left.addView(text(st.item.name, 18f, ink, true))
            val every = listOfNotNull(
                st.intervalKm.takeIf { it > 0 }?.let { String.format(Locale.US, "%,d km", it) },
                st.intervalMonths.takeIf { it > 0 }?.let { "$it months" }).joinToString(" or ")
            left.addView(text("Every $every · ${st.text}", 14f, muted))
            card.addView(left, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            card.addView(text(label, 17f, colour, true))
            serviceList.addView(card, lp(ViewGroup.LayoutParams.MATCH_PARENT, margin = 4))
        }
    }

    private fun askOdometer() {
        val odo = numberInput("Odometer (km)", maint.odometer?.let { Math.round(it).toString() } ?: "")
        AlertDialog.Builder(this).setTitle("Odometer")
            .setView(dialogBox(TextView(this).apply { text = "Enter the reading from the dashboard. The app then adds the distance it measures while connected; update it now and then to stay exact." }, odo))
            .setPositiveButton("Save") { _, _ ->
                odo.text.toString().toDoubleOrNull()?.let { maint.setOdometer(it); refreshService() }
            }.setNegativeButton("Cancel", null).show()
    }

    private fun editService(item: ServiceItem) {
        val km = numberInput("Done at odometer (km)", (maint.lastDoneKm(item) ?: maint.odometer)?.let { Math.round(it).toString() } ?: "")
        val daysAgo = numberInput("How many days ago (0 = today)", maint.lastDoneTime(item)?.let { ((System.currentTimeMillis() - it) / 86_400_000).toString() } ?: "0")
        val ikm = numberInput("Interval km (0 = none)", maint.intervalKm(item).toString())
        val imo = numberInput("Interval months (0 = none)", maint.intervalMonths(item).toString())
        AlertDialog.Builder(this).setTitle(item.name)
            .setView(ScrollView(this).apply { addView(dialogBox(
                TextView(this@MainActivity).apply { text = item.note.ifEmpty { "Record when this was last done." } },
                TextView(this@MainActivity).apply { text = "\nLast done" }, km, daysAgo,
                TextView(this@MainActivity).apply { text = "\nRepeat every" }, ikm, imo)) })
            .setPositiveButton("Save") { _, _ ->
                val k = km.text.toString().toDoubleOrNull()
                val d = daysAgo.text.toString().toDoubleOrNull() ?: 0.0
                if (k != null) maint.markDone(item, k, System.currentTimeMillis() - (d * 86_400_000).toLong())
                maint.setInterval(item, ikm.text.toString().toIntOrNull() ?: maint.intervalKm(item), imo.text.toString().toIntOrNull() ?: maint.intervalMonths(item))
                refreshService()
            }
            .setNegativeButton("Cancel", null).show()
    }

    // =====================================================================
    // Warnings while driving
    // =====================================================================

    private fun checkAlerts() {
        if (transport is DemoTransport || elm == null) { alertBanner.visibility = View.GONE; return }
        val now = System.currentTimeMillis()
        val alerts = linkedMapOf<String, String>()
        latest["05"]?.let { if (it >= 105) alerts["hot"] = "ENGINE OVERHEATING ${format(it, 0)} °C — stop safely, switch off, let it cool, check coolant." }
        latest["42"]?.let { if (it in 5.0..12.0) alerts["12v"] = "12V battery low: ${format(it, 1)} V — have the 12V battery and charging tested." }
        latest["5B"]?.let { if (it < 25) alerts["hv"] = "Hybrid battery charge very low: ${format(it, 0)}% — drive gently; have the hybrid battery checked if it repeats." }
        monitor?.let { m ->
            if (m.milOn) alerts["mil"] = "Check-engine light is ON (${m.codeCount} code${if (m.codeCount == 1) "" else "s"}). Open Faults → Scan for faults."
            val first = firstCodeCount
            if (first != null && m.codeCount > first) alerts["new"] = "New fault code detected while driving. Open Faults → Scan for faults."
        }
        val shown = alerts.filterKeys { (snoozedUntil[it] ?: 0L) < now }
        if (shown.isEmpty()) { alertBanner.visibility = View.GONE; activeAlerts.clear(); return }
        val isNew = shown.keys.any { it !in activeAlerts }
        activeAlerts.clear(); activeAlerts.addAll(shown.keys)
        alertBanner.text = "⚠ " + shown.values.joinToString("\n⚠ ") + "\n(tap to hide for 10 minutes)"
        alertBanner.visibility = View.VISIBLE
        if (isNew) try { tone?.startTone(android.media.ToneGenerator.TONE_PROP_BEEP2, 600) } catch (_: Exception) {}
    }

    private fun updateBlocks() {
        val b = blocks
        if (b == null) {
            blockSummary.text = if (blockFailures >= 6) "The hybrid computer's block voltages could not be read completely over this adapter connection."
                else "Reading block voltages…"
            return
        }
        val mn = b.min(); val mx = b.max(); val spread = mx - mn
        blockSummary.text = "Total ${format(b.sum(), 0)} V · lowest ${format(mn, 2)} V · highest ${format(mx, 2)} V · spread ${format(spread, 2)} V " +
            when { spread > 0.6 -> "— CHECK"; spread > 0.3 -> "— WATCH"; else -> "— good" }
        elm?.lastResistance?.let { r ->
            blockSummary.append("\nInternal resistance (candidate, unconfirmed): ${r.min()}–${r.max()} mΩ across blocks")
        }
        blockSummary.setTextColor(when { spread > 0.6 -> bad; spread > 0.3 -> warn; else -> muted })
        b.forEachIndexed { i, v ->
            val t = blockViews.getOrNull(i) ?: return@forEachIndexed
            t.text = "B${i + 1}\n${format(v, 2)}"
            t.setTextColor(when {
                spread > 0.3 && v == mn -> if (spread > 0.6) bad else warn
                else -> ink
            })
        }
    }

    // ---- deep scan & sharing ----

    private fun confirmDeepScan() {
        if (elm == null) { toast("Connect first."); return }
        AlertDialog.Builder(this).setTitle("Deep scan (read-only)")
            .setMessage("The app asks every computer in the car which data it can provide and records the answers, so new readings can be added to the app.\n\n" +
                "It only reads: nothing is changed, cleared or switched on.\n\n" +
                "Takes about 4–6 minutes. Park, keep the car in READY, and don't leave this screen. Live data pauses during the scan.")
            .setPositiveButton("Start") { _, _ -> runDeepScan() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun runDeepScan() {
        val e = elm ?: return
        showTab(5)
        log("\nDeep scan started…")
        scope.launch {
            try {
                val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
                val body = withContext(Dispatchers.IO) { e.deepScan { msg -> runOnUiThread { setStatus(msg, warn) } } }
                lastReport = "PriusMonitor Pro deep scan · $stamp\nConnection: ${transport?.name} · protocol ${e.protocol}\n" +
                    "RPM ${latest["0C"]?.let { format(it, 0) } ?: "?"} · coolant ${latest["05"]?.let { format(it, 0) } ?: "?"} °C · " +
                    "speed ${latest["0D"]?.let { format(it, 0) } ?: "?"} km/h · hybrid charge ${latest["5B"]?.let { format(it, 0) } ?: "?"}%\n\n" + body
                log(lastReport)
                val saved = withContext(Dispatchers.IO) {
                    try {
                        val dir = File(getExternalFilesDir(null), "reports").apply { mkdirs() }
                        File(dir, "deepscan_" + SimpleDateFormat("yyyy-MM-dd_HH-mm", Locale.US).format(Date()) + ".txt")
                            .apply { writeText(lastReport) }.absolutePath
                    } catch (_: Exception) { null }
                }
                log("Deep scan saved: ${saved ?: "(could not save file)"}\nPress Share report to send it to your phone, then send it to Claude.")
                setStatus("Connected · ${transport?.name} · deep scan done", accent)
            } catch (ex: Exception) {
                log("Deep scan stopped: ${ex.message}")
                setStatus("Deep scan stopped", bad)
            }
        }
    }

    private fun shareReport() {
        if (lastReport.isEmpty()) { toast("Run Vehicle report or Deep scan first."); return }
        try {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "PriusMonitor Pro report")
                putExtra(Intent.EXTRA_TEXT, lastReport)
            }
            startActivity(Intent.createChooser(send, "Send report with…"))
        } catch (ex: Exception) {
            toast("No app available to share. Use Copy report instead.")
        }
    }

    private fun e0supported(): String = elm?.supported?.sorted()?.joinToString(" ")?.ifEmpty { "(unknown)" } ?: "(not connected)"

    // ---- Find changes: guided, read-only test to identify what each data byte means ----

    private val finderSteps = listOf(
        "Leave everything as it is",
        "Apply the parking brake (foot pedal)",
        "Release the parking brake",
        "Press and hold the brake pedal",
        "Release the brake pedal",
        "Turn the headlights ON",
        "Turn the headlights OFF",
        "Turn the A/C ON",
        "Turn the A/C OFF",
        "Open the driver's door",
        "Close the driver's door",
        "Turn the steering wheel fully left",
        "Turn the steering wheel back to the centre",
        "Fasten the driver's seat belt",
        "Unfasten the seat belt",
    )

    private fun confirmFinder() {
        if (elm == null || transport is DemoTransport) { toast("Connect to the car first."); return }
        AlertDialog.Builder(this).setTitle("Find changes (read-only)")
            .setMessage("Park with the car in READY (gear P). The app will show one simple action at a time in a yellow banner — for example \"Apply the parking brake\". " +
                "Do it, then wait until the banner changes (about 25 seconds per step, ${finderSteps.size} steps, about 6–7 minutes).\n\n" +
                "The app only reads data while you do this. When it finishes, tap Share report and send it to Claude.")
            .setPositiveButton("Start") { _, _ -> runFinder() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun runFinder() {
        val e = elm ?: return
        showTab(5)
        finderJob?.cancel()
        finderJob = scope.launch {
            pollPaused = true
            val sb = StringBuilder("PriusMonitor Pro find-changes test · " +
                SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date()) + "\nConnection: ${transport?.name}\n")
            fun note(line: String) { sb.append(line).append('\n'); log(line) }
            var prev: Map<String, IntArray>? = null
            val t0 = System.currentTimeMillis()
            try {
                finderSteps.forEachIndexed { i, step ->
                    demoBanner.text = "STEP ${i + 1} of ${finderSteps.size}: ${step.uppercase()}"
                    demoBanner.visibility = View.VISIBLE
                    try { tone?.startTone(android.media.ToneGenerator.TONE_PROP_ACK, 300) } catch (_: Exception) {}
                    note("\n--- STEP ${i + 1}: $step (t=${(System.currentTimeMillis() - t0) / 1000}s)")
                    val end = System.currentTimeMillis() + 25_000
                    while (System.currentTimeMillis() < end) {
                        val snap = withContext(Dispatchers.IO) { e.snapshot(Obd.knownBlocks) }
                        val t = (System.currentTimeMillis() - t0) / 1000
                        val p = prev
                        if (p == null) {
                            note("t=${t}s baseline: ${snap.size} data blocks read")
                            snap.forEach { (k, v) -> sb.append("  $k = ${v.joinToString("") { "%02X".format(it) }}\n") }
                        } else {
                            for ((k, v) in snap) {
                                val old = p[k] ?: continue
                                val diffs = (2 until maxOf(v.size, old.size)).filter { v.getOrNull(it) != old.getOrNull(it) }
                                if (diffs.isNotEmpty()) note("t=${t}s $k: " + diffs.joinToString(", ") { b ->
                                    "byte ${b - 1} %s→%s".format(old.getOrNull(b)?.let { "%02X".format(it) } ?: "--", v.getOrNull(b)?.let { "%02X".format(it) } ?: "--")
                                })
                            }
                        }
                        prev = snap
                    }
                }
                note("\nFind-changes test finished.")
            } catch (ex: CancellationException) { note("Stopped."); throw ex
            } catch (ex: Exception) { note("Stopped: ${ex.message}")
            } finally {
                demoBanner.visibility = View.GONE
                demoBanner.text = demoText
                pollPaused = false
                lastReport = sb.toString()
                try {
                    val dir = File(getExternalFilesDir(null), "reports").apply { mkdirs() }
                    File(dir, "changes_" + SimpleDateFormat("yyyy-MM-dd_HH-mm", Locale.US).format(Date()) + ".txt").writeText(lastReport)
                } catch (_: Exception) {}
                log("Tap Share report to send this test to Claude.")
            }
        }
    }
}
