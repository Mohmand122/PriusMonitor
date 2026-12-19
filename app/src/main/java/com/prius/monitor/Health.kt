package com.prius.monitor

import java.util.ArrayDeque
import java.util.Locale

enum class Rating(val label: String) { WAIT("Collecting data"), GOOD("Good"), WATCH("Watch"), CHECK("Check") }

class HealthResult(val rating: Rating, val text: String)

/** Engine warning light, stored code count and emission self-test (readiness) status — PID 0101. */
class MonitorStatus(val milOn: Boolean, val codeCount: Int, val monitors: List<Triple<String, Boolean, Boolean>>) {
    // Triple: name, supported, complete
    val incomplete get() = monitors.filter { it.second && !it.third }.map { it.first }
    val supportedCount get() = monitors.count { it.second }

    companion object {
        fun parse(replies: Map<String, IntArray>): MonitorStatus? {
            var mil = false; var count = 0; var monitors: List<Triple<String, Boolean, Boolean>>? = null
            for ((header, d) in replies) {
                if (d.size < 6 || d[0] != 0x41 || d[1] != 0x01) continue
                val a = d[2]; val b = d[3]; val c = d[4]; val dd = d[5]
                if (a and 0x80 != 0) mil = true
                count += a and 0x7F
                if (monitors == null || header == "7E8") {
                    val list = mutableListOf(
                        Triple("Misfire", b and 0x01 != 0, b and 0x10 == 0),
                        Triple("Fuel system", b and 0x02 != 0, b and 0x20 == 0),
                        Triple("Components", b and 0x04 != 0, b and 0x40 == 0),
                    )
                    if (b and 0x08 == 0) { // petrol engine monitors
                        val names = listOf("Catalyst", "Heated catalyst", "EVAP system", "Secondary air", "A/C refrigerant", "Oxygen sensor", "Oxygen sensor heater", "EGR / VVT")
                        names.forEachIndexed { i, n -> list += Triple(n, c and (1 shl i) != 0, dd and (1 shl i) == 0) }
                    }
                    monitors = list
                }
            }
            return monitors?.let { MonitorStatus(mil, count, it) }
        }
    }
}

/**
 * Judges how the cooling system and the hybrid battery behave over a drive. These are
 * indicators from standard OBD data, not a diagnosis: a "Check" means have it inspected.
 */
class HealthTracker {
    // cooling
    private var startTime = 0L
    private var startCoolant: Double? = null
    private var engineRunSec = 0.0
    private var warmAtEngineSec: Double? = null
    private var peak: Double? = null
    private var secAbove100 = 0.0
    private var warmMin: Double? = null
    private var warmMax: Double? = null

    // hybrid battery
    private val socWindow = ArrayDeque<Pair<Long, Double>>()
    private var socMin: Double? = null
    private var socMax: Double? = null
    private var biggestSwing = 0.0
    private var socSeconds = 0.0

    private var lastTime = 0L

    fun reset() {
        startTime = 0; startCoolant = null; engineRunSec = 0.0; warmAtEngineSec = null; peak = null
        secAbove100 = 0.0; warmMin = null; warmMax = null
        socWindow.clear(); socMin = null; socMax = null; biggestSwing = 0.0; socSeconds = 0.0; lastTime = 0
    }

    fun update(now: Long, coolant: Double?, rpm: Double?, soc: Double?) {
        val dt = if (lastTime == 0L) 0.0 else ((now - lastTime) / 1000.0).let { if (it in 0.0..5.0) it else 0.0 }
        lastTime = now
        if (startTime == 0L) startTime = now
        val engineOn = rpm != null && rpm >= 100

        if (coolant != null) {
            if (startCoolant == null) startCoolant = coolant
            if (engineOn) engineRunSec += dt
            peak = maxOf(peak ?: coolant, coolant)
            if (coolant >= 100) secAbove100 += dt
            if (warmAtEngineSec == null && coolant >= 80) warmAtEngineSec = engineRunSec
            // Stability is judged only while the engine runs: in electric mode a Prius engine cools a little.
            if (warmAtEngineSec != null && engineOn) {
                warmMin = minOf(warmMin ?: coolant, coolant); warmMax = maxOf(warmMax ?: coolant, coolant)
            }
        }

        if (soc != null) {
            socSeconds += dt
            socMin = minOf(socMin ?: soc, soc); socMax = maxOf(socMax ?: soc, soc)
            socWindow.addLast(now to soc)
            while (socWindow.isNotEmpty() && now - socWindow.first().first > 60_000) socWindow.removeFirst()
            val lo = socWindow.minOf { it.second }; val hi = socWindow.maxOf { it.second }
            biggestSwing = maxOf(biggestSwing, hi - lo)
        }
    }

    fun cooling(): HealthResult {
        val pk = peak ?: return HealthResult(Rating.WAIT, "No coolant readings yet.")
        val cold = (startCoolant ?: 0.0) < 50
        val warmMinutes = warmAtEngineSec?.let { it / 60 }
        val lo = warmMin; val hi = warmMax
        val swing = if (lo != null && hi != null) hi - lo else null
        val facts = mutableListOf("peak ${f(pk)} °C")
        if (cold && warmMinutes != null) facts += "warmed up to 80 °C after ${f(warmMinutes)} min of engine running"
        if (swing != null) facts += "varied ${f(swing)} °C while warm"
        if (secAbove100 > 0) facts += "${f(secAbove100)} s above 100 °C"
        val summary = facts.joinToString(", ")
        return when {
            pk >= 105 || secAbove100 > 120 ->
                HealthResult(Rating.CHECK, "Running too hot ($summary). Check coolant level when cool, radiator fan, water pump and radiator.")
            cold && warmAtEngineSec == null && engineRunSec > 900 ->
                HealthResult(Rating.CHECK, "Not reaching 80 °C after ${f(engineRunSec / 60)} min of engine running — thermostat likely stuck open ($summary).")
            pk >= 100 || secAbove100 > 0 ->
                HealthResult(Rating.WATCH, "Getting warm under load ($summary). Watch it in traffic and with A/C; check coolant level.")
            cold && warmMinutes != null && warmMinutes > 15 ->
                HealthResult(Rating.WATCH, "Slow to warm up ($summary). The thermostat may be weak.")
            swing != null && swing > 15 ->
                HealthResult(Rating.WATCH, "Temperature unsteady while warm ($summary). Possible low coolant or air in the system.")
            warmAtEngineSec != null ->
                HealthResult(Rating.GOOD, "Cooling working normally ($summary).")
            else -> HealthResult(Rating.WAIT, "Engine still warming up ($summary). A rating shows once it reaches 80 °C.")
        }
    }

    fun hybridBattery(): HealthResult {
        val lo = socMin ?: return HealthResult(Rating.WAIT, "No hybrid battery charge readings yet.")
        val hi = socMax!!
        val facts = "charge ranged ${f(lo)}–${f(hi)}%, fastest swing ${f(biggestSwing)}% in a minute"
        if (socSeconds < 600) return HealthResult(Rating.WAIT, "Collecting — needs 10 minutes of driving ($facts).")
        return when {
            lo < 30 || hi > 88 || biggestSwing > 25 ->
                HealthResult(Rating.CHECK, "Charge is swinging widely ($facts). This can mean weak battery blocks — have the hybrid battery tested.")
            lo < 38 || hi > 82 || biggestSwing > 15 ->
                HealthResult(Rating.WATCH, "Charge moves more than usual ($facts). Clean the battery cooling fan and keep watching.")
            else -> HealthResult(Rating.GOOD, "Charge stays in a normal range ($facts).")
        }
    }

    private fun f(v: Double) = String.format(Locale.US, "%.0f", v)
}
