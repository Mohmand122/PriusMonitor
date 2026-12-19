package com.prius.monitor

import android.content.SharedPreferences
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Measures fuel use and distance from live OBD data, independently of the Prius's own display.
 *
 * Fuel flow comes from the engine's mass air flow sensor (PID 10): petrol burned = air ÷ air-fuel
 * ratio, adjusted by the commanded lambda (PID 44) and the fuel trims (PIDs 06, 07). If the car
 * doesn't report airflow, the engine fuel rate (PID 5E) is used. When the engine is stopped
 * (RPM 0 — the Prius runs on electricity), fuel flow is zero.
 *
 * Distance is speed (PID 0D) integrated over time.
 *
 * The fill-up log is the ground truth: litres from the pump and kilometres from the odometer.
 * When the app saw most of that driving, it compares its own estimate and corrects itself.
 */
class FuelTracker(private val prefs: SharedPreferences) {

    // calibration
    var fuelCorrection = prefs.getFloat("fuelCorr", 1f).toDouble(); private set
    var distanceCorrection = prefs.getFloat("distCorr", 1f).toDouble(); private set

    // current trip (since Reset trip)
    var tripKm = prefs.getFloat("tripKm", 0f).toDouble(); private set
    var tripLitres = prefs.getFloat("tripL", 0f).toDouble(); private set
    var tripEvKm = prefs.getFloat("tripEvKm", 0f).toDouble(); private set
    var tripSeconds = prefs.getFloat("tripSec", 0f).toDouble(); private set

    // since the last fill-up (what the app saw)
    var fillKm = prefs.getFloat("fillKm", 0f).toDouble(); private set
    var fillLitres = prefs.getFloat("fillL", 0f).toDouble(); private set
    var lastOdometer = prefs.getFloat("lastOdo", -1f).toDouble(); private set
    /** All distance the app has measured, ever. Used to keep the odometer estimate up to date. */
    var lifetimeKm = prefs.getFloat("lifeKm", 0f).toDouble(); private set
    val history: List<String> get() = prefs.getString("fillHistory", "")!!.split('\n').filter { it.isNotBlank() }

    // live
    var litresPerHour: Double? = null; private set
    var kmPerLitreNow: Double? = null; private set
    var source = "—"; private set
    var engineRunning = false; private set

    private var lastTime = 0L
    private var lastSave = 0L

    val tripKmPerLitre: Double? get() = if (tripLitres > 0.05 && tripKm > 0.5) tripKm / tripLitres else null
    val fillKmPerLitre: Double? get() = if (fillLitres > 0.05 && fillKm > 0.5) fillKm / fillLitres else null
    val evShare: Double? get() = if (tripKm > 0.2) tripEvKm / tripKm * 100 else null

    /** Call after each polling cycle with the newest readings (null = not reported). */
    fun update(now: Long, speed: Double?, rpm: Double?, maf: Double?, lambda: Double?,
               stft: Double?, ltft: Double?, fuelRate: Double?) {
        val previous = lastTime
        lastTime = now
        engineRunning = rpm != null && rpm >= 100

        val rawLph: Double? = when {
            rpm != null && rpm < 100 -> { source = "engine off (electric)"; 0.0 }
            maf != null -> {
                source = "airflow sensor (MAF)"
                val l = if (lambda != null && lambda in 0.6..1.6) lambda else 1.0
                val trim = 1 + ((stft ?: 0.0) + (ltft ?: 0.0)) / 100
                maf / (STOICH * l) * trim * 3600 / PETROL_G_PER_L
            }
            fuelRate != null -> { source = "engine fuel rate (PID 5E)"; fuelRate }
            else -> { source = "not available — the car reports no airflow or fuel rate"; null }
        }
        val lph = rawLph?.times(fuelCorrection)
        litresPerHour = lph
        val v = speed?.times(distanceCorrection)
        kmPerLitreNow = if (v != null && v > 3 && lph != null && lph > 0.05) v / lph else null

        if (previous == 0L) return
        val dt = (now - previous) / 1000.0
        if (dt <= 0 || dt > 5 || v == null) return // a gap in readings: don't guess

        val km = v * dt / 3600
        tripKm += km; fillKm += km; tripSeconds += dt; lifetimeKm += km
        if (lph != null) {
            val litres = lph * dt / 3600
            tripLitres += litres; fillLitres += litres
            if (lph == 0.0 && v > 1) tripEvKm += km
        }
        if (now - lastSave > 15_000) save()
    }

    /** The app missed time (disconnected): start integrating afresh on the next reading. */
    fun pause() { lastTime = 0L; litresPerHour = null; kmPerLitreNow = null; save() }

    fun resetTrip() {
        tripKm = 0.0; tripLitres = 0.0; tripEvKm = 0.0; tripSeconds = 0.0
        save()
    }

    /**
     * Records a fill-up to full. Returns a plain-language result.
     * The first fill-up only sets the starting point.
     */
    fun fillUp(litres: Double, odometer: Double): String {
        val date = SimpleDateFormat("d MMM yyyy", Locale.US).format(Date())
        val result: String
        if (lastOdometer < 0 || odometer <= lastOdometer) {
            result = "Starting point saved at ${fmt(odometer, 0)} km.\n\nFill to full again next time and enter the litres and odometer: the app will then show your real average and calibrate itself."
            addHistory("$date — start at ${fmt(odometer, 0)} km")
        } else {
            val realKm = odometer - lastOdometer
            val real = realKm / litres
            val coverage = fillKm / realKm
            val sb = StringBuilder("Real average: ${fmt(real, 1)} km/L (${fmt(realKm, 0)} km on ${fmt(litres, 1)} L).")
            if (coverage >= 0.9 && fillLitres > 1.0) {
                val appEstimate = fillKm / fillLitres
                // Scale the fuel estimate so it would have matched the pump, within sane limits.
                val ratio = (litres * coverage) / fillLitres
                fuelCorrection = (fuelCorrection * ratio).coerceIn(0.6, 1.6)
                sb.append("\n\nThe app estimated ${fmt(appEstimate, 1)} km/L for the same driving, so it has corrected its fuel calculation by ${fmt((ratio - 1) * 100, 1)}%.")
            } else {
                sb.append("\n\nThe app saw only ${fmt(coverage * 100, 0)}% of this driving, so it did not recalibrate. Keep it connected on every drive between fill-ups for calibration.")
            }
            result = sb.toString()
            addHistory("$date — ${fmt(real, 1)} km/L · ${fmt(realKm, 0)} km · ${fmt(litres, 1)} L")
        }
        lastOdometer = odometer
        fillKm = 0.0; fillLitres = 0.0
        save()
        return result
    }

    /** Correct the distance using a known real distance driven since Reset trip. */
    fun calibrateDistance(realKm: Double): String {
        if (tripKm < 1) return "Drive at least a few kilometres after Reset trip first."
        val ratio = realKm / tripKm
        distanceCorrection = (distanceCorrection * ratio).coerceIn(0.8, 1.2)
        tripKm = realKm
        save()
        return "Distance corrected by ${fmt((ratio - 1) * 100, 1)}%."
    }

    fun resetCalibration() { fuelCorrection = 1.0; distanceCorrection = 1.0; save() }

    private fun addHistory(line: String) {
        val list = (listOf(line) + history).take(20)
        prefs.edit().putString("fillHistory", list.joinToString("\n")).apply()
    }

    fun save() {
        lastSave = System.currentTimeMillis()
        prefs.edit()
            .putFloat("fuelCorr", fuelCorrection.toFloat()).putFloat("distCorr", distanceCorrection.toFloat())
            .putFloat("tripKm", tripKm.toFloat()).putFloat("tripL", tripLitres.toFloat())
            .putFloat("tripEvKm", tripEvKm.toFloat()).putFloat("tripSec", tripSeconds.toFloat())
            .putFloat("fillKm", fillKm.toFloat()).putFloat("fillL", fillLitres.toFloat())
            .putFloat("lastOdo", lastOdometer.toFloat()).putFloat("lifeKm", lifetimeKm.toFloat())
            .apply()
    }

    companion object {
        const val STOICH = 14.7          // air : petrol by mass
        const val PETROL_G_PER_L = 745.0 // density of petrol
        fun fmt(v: Double, d: Int) = String.format(Locale.US, "%.${d}f", v)
    }
}
