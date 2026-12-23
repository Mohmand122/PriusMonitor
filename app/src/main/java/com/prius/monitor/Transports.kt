package com.prius.monitor

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.hardware.usb.UsbManager
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID

/** A byte pipe to an ELM327 adapter. All calls are blocking: use from a background thread. */
interface Transport {
    val name: String
    fun open()
    fun write(data: ByteArray)
    /** Reads what is available within [timeoutMs]. Returns 0 if nothing arrived. */
    fun read(buf: ByteArray, timeoutMs: Int): Int
    fun close()
}

/** Shared code for adapters that give an InputStream / OutputStream (Wi-Fi and Bluetooth). */
abstract class StreamTransport : Transport {
    protected var input: InputStream? = null
    protected var output: OutputStream? = null

    override fun write(data: ByteArray) {
        val out = output ?: throw IllegalStateException("Not connected")
        out.write(data)
        out.flush()
    }

    override fun read(buf: ByteArray, timeoutMs: Int): Int {
        val inp = input ?: throw IllegalStateException("Not connected")
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            val avail = inp.available()
            if (avail > 0) return inp.read(buf, 0, minOf(avail, buf.size))
            Thread.sleep(10)
        }
        return 0
    }
}

/** Wi-Fi ELM327: connect the car screen to the adapter's Wi-Fi first (usually "WiFi_OBDII"). */
class WifiTransport(private val host: String, private val port: Int) : StreamTransport() {
    private var socket: Socket? = null
    override val name = "Wi-Fi $host:$port"

    override fun open() {
        val s = Socket()
        s.connect(InetSocketAddress(host, port), 5000)
        s.tcpNoDelay = true
        socket = s
        input = s.getInputStream()
        output = s.getOutputStream()
    }

    override fun close() {
        try { socket?.close() } catch (_: Exception) {}
        socket = null; input = null; output = null
    }
}

/** Bluetooth Classic ELM327 (SPP). Pair it in the screen's Bluetooth settings first (PIN 1234 or 0000). */
@SuppressLint("MissingPermission")
class BluetoothTransport(private val device: BluetoothDevice) : StreamTransport() {
    private var socket: android.bluetooth.BluetoothSocket? = null
    override val name = "Bluetooth ${device.name ?: device.address}"

    override fun open() {
        val spp = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        val s = try {
            device.createRfcommSocketToServiceRecord(spp).also { it.connect() }
        } catch (e: Exception) {
            device.createInsecureRfcommSocketToServiceRecord(spp).also { it.connect() }
        }
        socket = s
        input = s.inputStream
        output = s.outputStream
    }

    override fun close() {
        try { socket?.close() } catch (_: Exception) {}
        socket = null; input = null; output = null
    }
}

/** USB ELM327 cable. Android asks for permission the first time it is plugged in. */
class UsbTransport(private val context: Context, private val baud: Int) : Transport {
    private var port: UsbSerialPort? = null
    override val name = "USB ($baud baud)"

    override fun open() {
        val manager = context.getSystemService(Context.USB_SERVICE) as UsbManager
        val driver = UsbSerialProber.getDefaultProber().findAllDrivers(manager).firstOrNull()
            ?: throw IllegalStateException("No USB OBD2 adapter found. Plug it in and try again.")
        if (!manager.hasPermission(driver.device)) {
            throw UsbPermissionNeeded(driver.device)
        }
        val conn = manager.openDevice(driver.device)
            ?: throw IllegalStateException("Could not open the USB adapter.")
        val p = driver.ports[0]
        p.open(conn)
        p.setParameters(baud, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
        port = p
    }

    override fun write(data: ByteArray) {
        (port ?: throw IllegalStateException("Not connected")).write(data, 1000)
    }

    override fun read(buf: ByteArray, timeoutMs: Int): Int {
        return (port ?: throw IllegalStateException("Not connected")).read(buf, timeoutMs)
    }

    override fun close() {
        try { port?.close() } catch (_: Exception) {}
        port = null
    }
}

class UsbPermissionNeeded(val device: android.hardware.usb.UsbDevice) :
    Exception("Allow USB access for Prius Monitor, then press Connect again.")

/**
 * Demo adapter: pretends to be an ELM327 in a 2014 Prius, so the app can be tried without
 * a car. It goes through the same parsing code as a real adapter.
 */
class DemoTransport : Transport {
    override val name = "Demo car"
    private var pending = StringBuilder()
    private var codesCleared = false
    private val t0 = System.currentTimeMillis()

    override fun open() {}
    override fun close() {}

    override fun write(data: ByteArray) {
        val cmd = String(data).trim().uppercase().replace(" ", "")
        pending.append(reply(cmd)).append("\r\r>")
    }

    override fun read(buf: ByteArray, timeoutMs: Int): Int {
        if (pending.isEmpty()) { Thread.sleep(timeoutMs.toLong()); return 0 }
        Thread.sleep(25)
        val bytes = pending.toString().toByteArray()
        val n = minOf(bytes.size, buf.size)
        System.arraycopy(bytes, 0, buf, 0, n)
        pending = StringBuilder(String(bytes, n, bytes.size - n))
        return n
    }

    private fun frame(header: String, vararg payload: Int): String {
        val sb = StringBuilder(header)
        sb.append("%02X".format(payload.size))
        payload.forEach { sb.append("%02X".format(it)) }
        return sb.toString()
    }

    private var header = "7DF"

    private fun reply(cmd: String): String {
        if (cmd.startsWith("ATSH")) { header = cmd.substring(4); return "OK" }
        if (cmd == "ATDPN") return "A6"
        if (cmd == "ATDP") return "ISO 15765-4 (CAN 11/500)"
        if (cmd == "ATRV") return "14.1V"
        if (cmd.startsWith("AT")) return if (cmd == "ATZ" || cmd == "ATI") "ELM327 v1.5 (DEMO)" else "OK"
        if (header == "7B0") return if (cmd == "03") frame("7B8", 0x43, 0x01, 0x42, 0x05) else "NO DATA" // C0205
        if (header == "7E2" && cmd == "2181") {
            val v = IntArray(14) { ((16.7 + (if (it == 9) -0.25 else 0.0) + 0.03 * Math.sin(it + System.currentTimeMillis() / 1000.0)) * 65535 / 79.99).toInt() }
            val bytes = mutableListOf(0x61, 0x81)
            v.forEach { bytes += it shr 8; bytes += it and 0xFF }
            repeat(5) { bytes += 0 }
            val lines = mutableListOf("7EA10%02X".format(bytes.size) + bytes.take(6).joinToString("") { "%02X".format(it) })
            var i = 6; var seq = 1
            while (i < bytes.size) {
                val chunk = bytes.subList(i, minOf(bytes.size, i + 7)).toMutableList()
                while (chunk.size < 7) chunk += 0
                lines += "7EA2%X".format(seq) + chunk.joinToString("") { "%02X".format(it) }
                i += 7; seq = (seq + 1) and 0xF
            }
            return lines.joinToString("\r")
        }
        if (header != "7DF") return "NO DATA"
        val s = (System.currentTimeMillis() - t0) / 1000.0
        val speed = (45 + 35 * Math.sin(s / 9)).toInt().coerceAtLeast(0)
        val engineOn = Math.sin(s / 6) > -0.2
        val rpm = if (engineOn) (1100 + 900 * Math.abs(Math.sin(s / 4))).toInt() else 0
        return when (cmd) {
            "0100" -> frame("7E8", 0x41, 0x00, 0xBE, 0x3F, 0xA8, 0x13)
            "010D" -> frame("7E8", 0x41, 0x0D, speed)
            "010C" -> { val v = rpm * 4; frame("7E8", 0x41, 0x0C, v shr 8, v and 0xFF) }
            "015B" -> frame("7EA", 0x41, 0x5B, (150 + 20 * Math.sin(s / 15)).toInt())
            "0105" -> frame("7E8", 0x41, 0x05, 40 + minOf(88, 60 + (s / 4).toInt()))
            "0142" -> { val mv = 13900 + (Math.sin(s) * 200).toInt(); frame("7E8", 0x41, 0x42, mv shr 8, mv and 0xFF) }
            "0104" -> frame("7E8", 0x41, 0x04, if (engineOn) 90 + (s.toInt() % 60) else 0)
            "0111" -> frame("7E8", 0x41, 0x11, if (engineOn) 40 + (s.toInt() % 50) else 20)
            "010F" -> frame("7E8", 0x41, 0x0F, 40 + 34)
            "0146" -> frame("7E8", 0x41, 0x46, 40 + 29)
            "012F" -> "NO DATA"
            "0110" -> { val g = if (engineOn) (300 + 900 * Math.abs(Math.sin(s / 4))).toInt() else 0; frame("7E8", 0x41, 0x10, g shr 8, g and 0xFF) }
            "0144" -> frame("7E8", 0x41, 0x44, 0x80, 0x00)
            "0106" -> frame("7E8", 0x41, 0x06, 130)
            "0107" -> frame("7E8", 0x41, 0x07, 126)
            "015E" -> "NO DATA"
            "0131" -> frame("7E8", 0x41, 0x31, 0x00, 0x2A)
            "0101" -> frame("7E8", 0x41, 0x01, if (codesCleared) 0x00 else 0x81, 0x07, 0x65, if (codesCleared) 0x65 else 0x04)
            "03" -> if (codesCleared) frame("7E8", 0x43, 0x00)
                    else frame("7E8", 0x43, 0x01, 0x04, 0x01) + "\r" + frame("7EA", 0x43, 0x01, 0x0A, 0x93)
            "07" -> frame("7E8", 0x47, 0x00)
            "0A" -> frame("7E8", 0x4A, 0x00)
            "04" -> { codesCleared = true; frame("7E8", 0x44) + "\r" + frame("7EA", 0x44) }
            else -> "NO DATA"
        }
    }
}
