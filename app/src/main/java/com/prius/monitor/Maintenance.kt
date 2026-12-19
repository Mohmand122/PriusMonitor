package com.prius.monitor

import android.content.SharedPreferences
import java.util.Locale

/** One service item. Intervals are editable; 0 means "no limit of that kind". */
class ServiceItem(val id: String, val name: String, val defaultKm: Int, val defaultMonths: Int, val note: String)

enum class Due { UNKNOWN, OK, SOON, OVERDUE }

class ServiceStatus(val item: ServiceItem, val due: Due, val text: String, val intervalKm: Int, val intervalMonths: Int)

/**
 * Service reminders for a 2014 Prius. The car has no sensors for oil condition, brake fluid,
 * or coolant age, so these work from the odometer and the calendar.
 *
 * Default intervals are for hot, dusty conditions (Pakistan counts as "severe" in Toyota's
 * schedule). Check them against the owner's manual or your workshop and edit as needed.
 */
class Maintenance(private val prefs: SharedPreferences, private val lifetimeKm: () -> Double) {

    val items = listOf(
        ServiceItem("oil", "Engine oil & oil filter", 5000, 6, "0W-20 synthetic. Hot, dusty driving counts as severe use."),
        ServiceItem("airfilter", "Engine air filter", 20000, 24, "Check every oil change in dusty conditions."),
        ServiceItem("cabin", "A/C cabin filter", 15000, 12, "Behind the glovebox."),
        ServiceItem("hvfan", "Hybrid battery fan & intake filter clean", 20000, 12, "Intake vent beside the rear seat. A clogged fan overheats the hybrid battery."),
        ServiceItem("brakefluid", "Brake fluid", 40000, 24, "Brake fluid absorbs water over time; replace by time even if the level looks fine."),
        ServiceItem("brakes", "Brake pads & discs — inspect", 20000, 12, "Regenerative braking makes pads last long, but sliders and discs can rust or stick."),
        ServiceItem("tyres", "Tyre rotation & pressure", 10000, 6, "Check pressures monthly (on the driver's door pillar label)."),
        ServiceItem("coolant", "Engine coolant", 80000, 60, "Toyota Super Long Life coolant (pink). First change is often at 160,000 km — check your service history."),
        ServiceItem("invcoolant", "Inverter coolant & pump check", 80000, 60, "Separate cooling loop. A failing pump sets code P0A93."),
        ServiceItem("egr", "EGR valve, cooler & intake clean", 150000, 0, "Known 3rd-generation Prius issue: carbon build-up causes knocking and code P0401."),
        ServiceItem("plugs", "Spark plugs (iridium)", 160000, 0, "Replace earlier if you see misfire codes P0300–P0304."),
        ServiceItem("transaxle", "Transaxle fluid (Toyota WS)", 100000, 0, "Toyota lists it as inspect-only; many owners change it around 100,000 km."),
        ServiceItem("battery12v", "12V battery — test", 0, 12, "A weak 12V battery causes many odd warnings. Typical life 4–5 years."),
        ServiceItem("wipers", "Wiper blades", 0, 12, ""),
    )

    /** Current odometer estimate: the last odometer you entered plus what the app measured since. */
    val odometer: Double?
        get() {
            val base = prefs.getFloat("odoBase", -1f).toDouble()
            if (base < 0) return null
            return base + (lifetimeKm() - prefs.getFloat("odoBaseLife", 0f).toDouble()).coerceAtLeast(0.0)
        }

    fun setOdometer(km: Double) {
        prefs.edit().putFloat("odoBase", km.toFloat()).putFloat("odoBaseLife", lifetimeKm().toFloat()).apply()
    }

    fun intervalKm(i: ServiceItem) = prefs.getInt("${i.id}_ikm", i.defaultKm)
    fun intervalMonths(i: ServiceItem) = prefs.getInt("${i.id}_imo", i.defaultMonths)

    fun setInterval(i: ServiceItem, km: Int, months: Int) {
        prefs.edit().putInt("${i.id}_ikm", km.coerceAtLeast(0)).putInt("${i.id}_imo", months.coerceAtLeast(0)).apply()
    }

    fun markDone(i: ServiceItem, atKm: Double, atTime: Long = System.currentTimeMillis()) {
        prefs.edit().putFloat("${i.id}_km", atKm.toFloat()).putLong("${i.id}_t", atTime).apply()
    }

    fun lastDoneKm(i: ServiceItem): Double? = prefs.getFloat("${i.id}_km", -1f).toDouble().takeIf { it >= 0 }
    fun lastDoneTime(i: ServiceItem): Long? = prefs.getLong("${i.id}_t", -1L).takeIf { it > 0 }

    fun status(i: ServiceItem, now: Long = System.currentTimeMillis()): ServiceStatus {
        val ikm = intervalKm(i); val imo = intervalMonths(i)
        val doneKm = lastDoneKm(i); val doneT = lastDoneTime(i)
        val odo = odometer
        if (doneKm == null && doneT == null) {
            return ServiceStatus(i, Due.UNKNOWN, "Not recorded — tap to enter when it was last done", ikm, imo)
        }
        // Fraction of the interval used, by distance and by time; the larger one decides.
        var worst = 0.0
        val parts = mutableListOf<String>()
        if (ikm > 0 && doneKm != null && odo != null) {
            val left = doneKm + ikm - odo
            worst = maxOf(worst, (odo - doneKm) / ikm)
            parts += if (left >= 0) "${fmt(left)} km left" else "${fmt(-left)} km overdue"
        }
        if (imo > 0 && doneT != null) {
            val days = (now - doneT) / 86_400_000.0
            val limit = imo * 30.44
            worst = maxOf(worst, days / limit)
            val leftDays = limit - days
            parts += if (leftDays >= 0) "${monthsText(leftDays)} left" else "${monthsText(-leftDays)} overdue"
        }
        val due = when {
            parts.isEmpty() -> Due.UNKNOWN
            worst >= 1.0 -> Due.OVERDUE
            worst >= 0.9 -> Due.SOON
            else -> Due.OK
        }
        val text = if (parts.isEmpty()) "Enter your odometer to track this" else parts.joinToString(" · ")
        return ServiceStatus(i, due, text, ikm, imo)
    }

    private fun fmt(v: Double) = String.format(Locale.US, "%,d", Math.round(v))
    private fun monthsText(days: Double): String {
        val m = days / 30.44
        return if (m >= 1.5) "${Math.round(m)} months" else "${Math.round(days)} days"
    }
}
