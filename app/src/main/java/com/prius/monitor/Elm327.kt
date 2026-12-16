package com.prius.monitor

/**
 * Talks to an ELM327 OBD2 adapter. Every call blocks, so call from a background thread.
 * Calls are serialised, so live polling and a fault scan can safely overlap.
 */
class Elm327(private val transport: Transport) {
    private val lock = Any()
    var adapterVersion = ""
        private set

    /** Sends one command and returns the raw text the adapter printed before its '>' prompt. */
    fun command(cmd: String, timeoutMs: Long = 3000): String = synchronized(lock) {
        // Throw away anything left over from an earlier, timed-out command.
        val junk = ByteArray(256)
        while (transport.read(junk, 5) > 0) { /* drain */ }

        transport.write((cmd + "\r").toByteArray(Charsets.US_ASCII))
        val sb = StringBuilder()
        val buf = ByteArray(512)
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            val n = transport.read(buf, 100)
            if (n > 0) {
                sb.append(String(buf, 0, n, Charsets.ISO_8859_1))
                if (sb.indexOf(">") >= 0) break
            }
        }
        sb.toString().replace(">", "").replace("\u0000", "").trim()
    }

    /** Sets the adapter up for a 2014 Prius (CAN 11-bit, 500 kbps) and checks the car answers. */
    fun initialise(): String {
        adapterVersion = command("ATZ", 4000).lines().lastOrNull { it.isNotBlank() }?.trim() ?: ""
        Thread.sleep(300)
        for (c in listOf("ATE0", "ATL0", "ATS0", "ATH1", "ATAT1", "ATSP6")) command(c)
        val probe = command("0100", 6000)
        if (parse(probe).isEmpty()) {
            throw IllegalStateException(
                "Adapter found, but the car did not answer. Switch the car ON (READY or ignition ON) and try again.\nAdapter said: $probe"
            )
        }
        return adapterVersion
    }

    /**
     * Sends an OBD request and returns each responding module's payload, keyed by its CAN
     * reply address (e.g. "7E8" engine, "7EA" hybrid). Multi-frame (ISO-TP) replies are joined.
     */
    fun request(cmd: String, timeoutMs: Long = 3000): Map<String, IntArray> = parse(command(cmd, timeoutMs))

    fun readPid(p: Pid): Double? {
        val pid = p.code.toInt(16)
        for ((_, d) in request("01" + p.code)) {
            if (d.size >= 2 + p.bytes && d[0] == 0x41 && d[1] == pid) {
                return p.calc(d.copyOfRange(2, 2 + p.bytes))
            }
        }
        return null
    }

    /** mode "03" stored, "07" pending, "0A" permanent. */
    fun readDtcs(mode: String, kind: String): List<Dtc> {
        val expect = mode.toInt(16) + 0x40
        val out = mutableListOf<Dtc>()
        for ((header, d) in request(mode, 5000)) {
            if (d.isEmpty() || d[0] != expect) continue
            var i = 2 // byte 1 is the number of codes on CAN cars
            while (i + 1 < d.size) {
                if (d[i] != 0 || d[i + 1] != 0) {
                    out += Dtc(Obd.decodeDtc(d[i], d[i + 1]), Obd.ecuName(header), kind)
                }
                i += 2
            }
        }
        return out
    }

    /**
     * Reads fault codes from a Toyota module on its own address. Tries the standard request,
     * then Toyota's own (KWP 0x13), then UDS (0x19). Experimental until tested on the car.
     * Holds the lock throughout so live polling can't run with the changed header.
     */
    fun readModuleDtcs(m: Module): ModuleResult = synchronized(lock) {
        try {
            command("ATSH" + m.request)
            command("ATCRA" + m.reply)
            for ((req, ok) in listOf("03" to 0x43, "13" to 0x53, "1902FF" to 0x59)) {
                val d = request(req, 4000)[m.reply] ?: continue
                if (d.isEmpty() || d[0] != ok) continue
                val codes = mutableListOf<Dtc>()
                if (ok == 0x59) {
                    var i = 3 // 59 02 <mask>, then 4-byte records: 3 DTC bytes + status
                    while (i + 3 < d.size) {
                        if (d[i] != 0 || d[i + 1] != 0) {
                            val sub = if (d[i + 2] != 0) "-%02X".format(d[i + 2]) else ""
                            codes += Dtc(Obd.decodeDtc(d[i], d[i + 1]) + sub, m.name, "Stored")
                        }
                        i += 4
                    }
                } else {
                    var i = 2
                    while (i + 1 < d.size) {
                        if (d[i] != 0 || d[i + 1] != 0) codes += Dtc(Obd.decodeDtc(d[i], d[i + 1]), m.name, "Stored")
                        i += 2
                    }
                }
                return ModuleResult(m, true, codes)
            }
            ModuleResult(m, false, emptyList())
        } finally {
            command("ATCRA")
            command("ATSH7DF")
        }
    }

    /** Clears stored codes and turns off the check-engine light. Returns how many modules confirmed. */
    fun clearDtcs(): Int = request("04", 6000).count { (_, d) -> d.isNotEmpty() && d[0] == 0x44 }

    companion object {
        private val hex = Regex("^[0-9A-Fa-f]+$")

        fun parse(raw: String): Map<String, IntArray> {
            val frames = LinkedHashMap<String, MutableList<IntArray>>()
            for (line in raw.split('\r', '\n')) {
                val l = line.trim().replace(" ", "")
                if (l.length < 5 || l.length % 2 == 0 || !hex.matches(l)) continue
                val header = l.substring(0, 3).uppercase()
                val body = l.substring(3)
                val bytes = IntArray(body.length / 2) { body.substring(it * 2, it * 2 + 2).toInt(16) }
                frames.getOrPut(header) { mutableListOf() }.add(bytes)
            }
            val result = LinkedHashMap<String, IntArray>()
            for ((header, list) in frames) {
                val first = list.first()
                if (first.isEmpty()) continue
                val pci = first[0]
                when (pci shr 4) {
                    0 -> { // single frame
                        val len = pci and 0x0F
                        result[header] = first.copyOfRange(1, minOf(first.size, 1 + len))
                    }
                    1 -> { // first frame of a multi-frame reply
                        if (first.size < 2) continue
                        val len = ((pci and 0x0F) shl 8) or first[1]
                        val data = ArrayList<Int>()
                        first.drop(2).forEach { data += it }
                        list.drop(1).filter { it.isNotEmpty() && (it[0] shr 4) == 2 }
                            .forEach { cf -> cf.drop(1).forEach { data += it } }
                        result[header] = data.take(len).toIntArray()
                    }
                }
            }
            return result
        }
    }
}
