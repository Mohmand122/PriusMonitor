package com.prius.monitor

/** One live reading (standard OBD2 mode 01 PID). */
class Pid(
    val code: String,
    val name: String,
    val unit: String,
    val bytes: Int,
    val decimals: Int = 0,
    val calc: (IntArray) -> Double,
)

class Dtc(val code: String, val ecu: String, val kind: String) {
    val description: String get() = Obd.describe(code)
}

object Obd {
    /** Readings shown on the Live screen, in this order. */
    val livePids = listOf(
        Pid("0D", "Speed", "km/h", 1) { it[0].toDouble() },
        Pid("0C", "Engine RPM", "rpm", 2) { (it[0] * 256 + it[1]) / 4.0 },
        Pid("5B", "Hybrid battery", "%", 1) { it[0] * 100 / 255.0 },
        Pid("05", "Coolant temp", "°C", 1) { it[0] - 40.0 },
        Pid("42", "12V battery", "V", 2, 1) { (it[0] * 256 + it[1]) / 1000.0 },
        Pid("04", "Engine load", "%", 1) { it[0] * 100 / 255.0 },
        Pid("11", "Throttle", "%", 1) { it[0] * 100 / 255.0 },
        Pid("0F", "Intake air", "°C", 1) { it[0] - 40.0 },
        Pid("46", "Outside air", "°C", 1) { it[0] - 40.0 },
        Pid("2F", "Fuel level", "%", 1) { it[0] * 100 / 255.0 },
    )

    /** Which control unit answered, by its CAN reply address (2014 Prius). */
    fun ecuName(header: String): String = when (header.uppercase()) {
        "7E8" -> "Engine"
        "7E9" -> "Transmission"
        "7EA" -> "Hybrid system"
        "7EB" -> "Hybrid battery"
        else -> "Module $header"
    }

    fun decodeDtc(a: Int, b: Int): String {
        val letter = "PCBU"[(a shr 6) and 3]
        return letter + ((a shr 4) and 3).toString() + "%X".format(a and 0xF) + "%02X".format(b)
    }

    /** Common 2010–2015 Prius codes, in plain words. */
    private val known = mapOf(
        "P0A80" to "Replace hybrid battery pack: one or more battery blocks are weak.",
        "P3000" to "Hybrid battery control system malfunction. Usually read together with P0A80.",
        "P0A7F" to "Hybrid battery pack has deteriorated.",
        "P0A93" to "Inverter cooling system performance. Often the inverter coolant pump has failed — common on the 2010–2015 Prius. Get it checked soon to protect the inverter.",
        "P0A94" to "DC/DC converter performance problem.",
        "P0AA6" to "High-voltage insulation fault: possible leak from the high-voltage system to the body. Have it checked by a hybrid specialist.",
        "P0AA1" to "Hybrid battery positive contactor stuck closed.",
        "P0A1F" to "Hybrid battery control module (battery ECU) problem.",
        "P0A0F" to "Engine failed to start.",
        "P3190" to "Poor engine power. Check fuel level, air filter and ignition.",
        "P3191" to "Engine does not start. Check fuel level and fuel supply.",
        "P0401" to "EGR flow insufficient. Common on the 2010–2015 Prius: the EGR valve, cooler and intake are clogged with carbon and need cleaning.",
        "P0420" to "Catalytic converter efficiency below threshold.",
        "P0300" to "Random or multiple cylinder misfire. Check spark plugs and ignition coils.",
        "P0301" to "Cylinder 1 misfire.",
        "P0302" to "Cylinder 2 misfire.",
        "P0303" to "Cylinder 3 misfire.",
        "P0304" to "Cylinder 4 misfire.",
        "P0171" to "Fuel system too lean. Possible air leak, dirty MAF sensor or weak fuel supply.",
        "P0128" to "Coolant temperature stays below the thermostat's regulating temperature.",
        "P0011" to "Camshaft timing over-advanced.",
        "P0135" to "Front oxygen sensor heater circuit.",
        "P0441" to "EVAP system incorrect purge flow.",
        "P0455" to "EVAP system large leak. Check that the fuel cap is tight.",
        "P0505" to "Idle control system.",
        "U0100" to "Lost communication with the engine computer.",
    )

    fun describe(code: String): String = known[code] ?: when (code.firstOrNull()) {
        'P' -> "Powertrain code (engine / hybrid system). Search \"$code Prius\" for details."
        'C' -> "Chassis code (brakes, steering, suspension)."
        'B' -> "Body code (airbags, lights, comfort)."
        'U' -> "Network code: modules not communicating."
        else -> ""
    }
}
