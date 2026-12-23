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
        for (c in listOf("ATE0", "ATL0", "ATS0", "ATH1", "ATAT1", "ATAR", "ATSP6")) command(c)
        var probe = command("0100", 6000)
        if (parse(probe).isEmpty()) {
            // Not the usual Prius protocol (CAN 11-bit 500k): let the adapter search for it.
            command("ATSP0")
            probe = command("0100", 12000)
        }
        if (parse(probe).isEmpty()) {
            throw IllegalStateException(
                "Adapter found, but the car did not answer. Switch the car ON (READY or ignition ON) and try again.\nAdapter said: $probe"
            )
        }
        protocol = command("ATDPN").trim()
        supported = readSupported(probe)
        return adapterVersion
    }

    var protocol = ""
        private set

    /** Mode 01 PIDs that the car's computers say they support (empty if unknown). */
    var supported: Set<String> = emptySet()
        private set

    private var workingGap: String? = null
    /** Candidate hybrid block internal resistance (mΩ), read with the block voltages. */
    var lastResistance: IntArray? = null
        private set

    /**
     * One read-only pass over the given Toyota data blocks. Returns "module:block" → bytes.
     * Used by the Find-changes test.
     */
    fun snapshot(blocks: List<Triple<String, String, List<String>>>): Map<String, IntArray> = synchronized(lock) {
        val out = LinkedHashMap<String, IntArray>()
        try {
            command("ATST19")
            for ((req, reply, pids) in blocks) {
                command("ATSH$req"); command("ATCRA$reply"); pace(req)
                for (p in pids) {
                    val d = request("21$p", 1500)[reply] ?: continue
                    if (d.size >= 2 && d[0] == 0x61) out["$req:21$p"] = d
                }
                command("ATFCSM0")
            }
        } finally {
            command("ATST32")
            restoreDefaults()
        }
        out
    }

    /** Raw adapter text of the last hybrid block request, for troubleshooting. */
    var lastBlocksRaw = ""
        private set

    private fun readSupported(first: String): Set<String> {
        val out = mutableSetOf<String>()
        fun add(raw: String, base: Int): Boolean {
            var more = false
            for ((_, d) in parse(raw)) {
                if (d.size < 6 || d[0] != 0x41 || d[1] != base) continue
                val bits = (d[2].toLong() shl 24) or (d[3].toLong() shl 16) or (d[4].toLong() shl 8) or d[5].toLong()
                for (i in 0 until 32) if ((bits shr (31 - i)) and 1L == 1L) out += "%02X".format(base + i + 1)
                if (bits and 1L == 1L) more = true
            }
            return more
        }
        var base = 0
        var raw = first
        while (add(raw, base) && base < 0xC0) {
            base += 0x20
            raw = command("01%02X".format(base), 4000)
        }
        return out
    }

    /**
     * Read-only vehicle report: adapter identity, protocol, VIN and calibration, and how each
     * Toyota module answers. Only reads (modes 01, 03, 09, 13, 19, 21) — nothing is written,
     * cleared or actuated. The raw replies are what's needed to add Toyota-specific data.
     */
    fun vehicleReport(): String = synchronized(lock) {
        val sb = StringBuilder()
        fun ask(cmd: String, timeout: Long = 4000) {
            val r = command(cmd, timeout).replace("\r", " | ").replace("\n", " | ").trim()
            sb.append(cmd.padEnd(8)).append(" → ").append(r.ifBlank { "(no reply)" }).append('\n')
        }
        sb.append("== Adapter ==\n")
        listOf("ATI", "AT@1", "ATDP", "ATDPN", "ATRV").forEach { ask(it) }
        sb.append("\n== Standard OBD2 (all modules) ==\n")
        listOf("0100", "0120", "0140", "0902", "0904", "090A").forEach { ask(it, 6000) }

        val probes = Obd.toyotaModules.map { Triple(it.name, it.request, it.reply) to listOf("03", "13", "1902FF") } +
            listOf(
                Triple("Hybrid control (HV ECU)", "7E2", "7EA") to listOf("2101", "2181", "2187"),
                Triple("Hybrid battery ECU", "7E3", "7EB") to listOf("2101", "21CE", "21CF", "2181", "2187"),
            )
        try {
            for ((m, cmds) in probes) {
                sb.append("\n== ${m.first} (${m.second} → ${m.third}) ==\n")
                command("ATSH" + m.second)
                command("ATCRA" + m.third)
                if (m.second == "7E2") pace("7E2")
                cmds.forEach { ask(it, 6000) }
                if (m.second == "7E2") command("ATFCSM0")
            }
        } finally {
            restoreDefaults()
        }
        sb.toString()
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
            var present = false
            for ((req, ok) in listOf("03" to 0x43, "13" to 0x53, "1902FF" to 0x59)) {
                // Toyota modules can be slow over Bluetooth LE: wait longer and try twice.
                var d = request(req, 6000)[m.reply]
                if (d == null) d = request(req, 6000)[m.reply]
                if (d == null) continue
                if (d.isNotEmpty()) present = true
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
            ModuleResult(m, false, emptyList(), present)
        } finally {
            restoreDefaults()
        }
    }

    /** Back to broadcast requests with the normal receive filter. */
    private fun restoreDefaults() {
        command("ATFCSM0")
        command("ATCRA")
        command("ATAR")
        command("ATSH7DF")
    }

    /**
     * Ask the ECU to leave a gap between the frames of a long reply. Bluetooth LE adapters
     * can drop frames when an ECU sends them back to back.
     */
    /**
     * Deep scan — read-only. Finds the car's control modules and records every Toyota data
     * block they return, so new readings can be decoded later. Only these requests are sent:
     * standard OBD modes 01 and 09; 3E (tester present: "are you there?"); 21 (read data by
     * local identifier) and 1A (read ECU identification). Nothing is written, cleared,
     * reset or actuated, and no diagnostic session is changed. Takes about 4–6 minutes.
     */
    fun deepScan(progress: (String) -> Unit): String = synchronized(lock) {
        val sb = StringBuilder()
        fun hex(d: IntArray) = d.joinToString("") { "%02X".format(it) }
        try {
            progress("Deep scan 1/3: extra standard data…")
            sb.append("== Extra standard data ==\n")
            for (c in listOf("0160", "0180", "01A0", "0900", "0906", "0908")) {
                val r = command(c, 5000).replace("\r", " | ").replace("\n", " | ").trim()
                sb.append(c.padEnd(6)).append(" → ").append(r.ifBlank { "(no reply)" }).append('\n')
            }

            progress("Deep scan 2/3: looking for control modules (700–7F7)…")
            command("ATST19") // wait at most 100 ms for a module, to keep the scan short
            command("ATCF700"); command("ATCM700") // accept any reply in 700–7FF
            val found = sortedMapOf<Int, String>() // request id → reply header
            sb.append("\n== Modules answering tester-present (3E 00) ==\n")
            for (id in 0x700..0x7F7) {
                if (id == 0x7DF) continue // broadcast address, not a module
                if (id % 0x20 == 0) progress("Modules: checking %03X… found %d".format(id, found.size))
                command("ATSH%03X".format(id))
                for ((h, d) in parse(command("3E00", 1500))) {
                    if (d.isEmpty()) continue
                    found[id] = h
                    sb.append("%03X → %s : %s%s\n".format(id, h, hex(d), if (d[0] == 0x7F) " (refused, but present)" else ""))
                }
            }
            if (found.isEmpty()) sb.append("(none answered)\n")
            command("ATCRA"); command("ATAR")

            // Always include the modules already known to answer, even if 3E was ignored.
            val targets = linkedMapOf(0x7E0 to "7E8", 0x7E2 to "7EA", 0x7B0 to "7B8")
            found.forEach { (id, h) -> if (id !in targets) targets[id] = h }
            var n = 0
            for ((id, reply) in targets) {
                n++
                val req = "%03X".format(id)
                sb.append("\n== Module $req → $reply ==\n")
                command("ATSH$req"); command("ATCRA$reply"); pace(req)
                for (c in listOf("1A80", "1A87", "1A88", "1A8A", "1A90", "1A9A", "1A9B")) {
                    val d = request(c, 1500)[reply]
                    if (d != null && d.isNotEmpty() && d[0] == 0x5A) sb.append("$c → ${hex(d)}\n")
                }
                var positives = 0
                for (pid in 0x01..0xFF) {
                    if (pid % 0x20 == 1) progress("Deep scan 3/3: module $req ($n of ${targets.size}), data block %02X…".format(pid))
                    val d = request("21%02X".format(pid), 1500)[reply] ?: continue
                    if (d.size >= 2 && d[0] == 0x61) { positives++; sb.append("21%02X → %s\n".format(pid, hex(d))) }
                }
                if (positives == 0) sb.append("(no mode 21 data blocks)\n")
                command("ATFCSM0"); command("ATCRA")
            }
            progress("Deep scan finished.")
        } finally {
            command("ATST32")
            restoreDefaults()
        }
        sb.toString()
    }

    private fun pace(requestHeader: String) {
        command("ATFCSH$requestHeader")
        command("ATFCSD300008") // clear to send, no block limit, 8 ms between frames
        command("ATFCSM1")
    }

    /**
     * Hybrid battery block voltages from the hybrid control computer (request 21 81 to 7E2).
     * 3rd-generation Prius: 14 blocks, each (A*256+B) × 79.99 / 65535 volts.
     * Experimental until confirmed on more readings. Returns null if the reply was incomplete.
     */
    fun readHybridBlocks(): DoubleArray? = synchronized(lock) {
        try {
            command("ATSH7E2")
            command("ATCRA7EA")
            // Try gaps between frames until one gets the whole reply through this adapter;
            // remember the one that worked.
            val order = (listOfNotNull(workingGap) + listOf("08", "20", "40", "7F", "00")).distinct()
            for (gap in order) {
                command("ATFCSH7E2"); command("ATFCSD3000$gap"); command("ATFCSM1")
                repeat(2) {
                    val raw = command("2181", 5000)
                    lastBlocksRaw = "gap $gap ms: " + raw.replace("\r", " | ").replace("\n", " | ").trim()
                    val d = parse(raw)["7EA"]
                    if (d != null && d.size >= 30 && d[0] == 0x61 && d[1] == 0x81) {
                        workingGap = gap
                        // Candidate: block internal resistance, one byte per block (mΩ). Unconfirmed.
                        val r = parse(command("2195", 4000))["7EA"]
                        lastResistance = if (r != null && r.size >= 16 && r[0] == 0x61 && r[1] == 0x95) IntArray(14) { r[2 + it] } else null
                        return DoubleArray(14) { i -> (d[2 + i * 2] * 256 + d[3 + i * 2]) * 79.99 / 65535 }
                    }
                }
            }
            null
        } finally {
            restoreDefaults()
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
                        // Consecutive frames must arrive in sequence (1, 2, … F, 0, 1 …).
                        // If one was lost, the reply is incomplete: drop it rather than misread it.
                        var expect = 1
                        var complete = true
                        for (cf in list.drop(1)) {
                            if (cf.isEmpty() || (cf[0] shr 4) != 2) continue
                            if ((cf[0] and 0x0F) != expect) { complete = false; break }
                            cf.drop(1).forEach { data += it }
                            expect = (expect + 1) and 0x0F
                        }
                        if (complete && data.size >= len) result[header] = data.take(len).toIntArray()
                    }
                }
            }
            return result
        }
    }
}
