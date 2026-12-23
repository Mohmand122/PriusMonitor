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

/** A Toyota control unit outside the standard OBD2 set, reached on its own CAN address. */
class Module(val name: String, val request: String, val reply: String, val detail: String = "")

/** answered: codes were read. present: the module replied, but refused the requests tried. */
class ModuleResult(val module: Module, val answered: Boolean, val codes: List<Dtc>, val present: Boolean = answered)

object Obd {
    /**
     * Toyota modules that standard OBD2 apps can't see. Addresses are the usual Toyota ones;
     * if one doesn't answer on this car, the Faults screen says so rather than guessing.
     */
    val toyotaModules = listOf(
        Module("ABS / brakes / skid control", "7B0", "7B8", "Fault codes: wheel speed sensors, brake actuator, skid control, regenerative braking."),
        Module("Airbags", "780", "788", "Fault codes: airbag and seat-belt systems. Read-only — never cleared by this app."),
        Module("Power steering", "7A1", "7A9", "Fault codes: electric power steering motor and torque sensor."),
        // Found by the deep scan of this car on 23 Dec 2026; their roles are not confirmed yet.
        Module("Module 712 (hybrid-related, unconfirmed)", "712", "71A", "Answers Toyota data requests; likely hybrid battery or hybrid sub-computer."),
        Module("Module 727 (unconfirmed)", "727", "72F", "Answers Toyota data requests; role still to be identified."),
        Module("Module 784 (unconfirmed)", "784", "78C", "Present on the car network; role still to be identified."),
        Module("Module 7C6 (unconfirmed)", "7C6", "7CE", "Answers Toyota data requests; possibly the dashboard (meter)."),
    )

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
        Pid("31", "Since codes cleared", "km", 2) { (it[0] * 256 + it[1]).toDouble() }, // this Prius does not report fuel level (PID 2F)
    )

    /** Readings used for fuel measurement (not shown as tiles). */
    val maf = Pid("10", "Air flow", "g/s", 2, 2) { (it[0] * 256 + it[1]) / 100.0 }
    val fuelRate = Pid("5E", "Fuel rate", "L/h", 2, 2) { (it[0] * 256 + it[1]) / 20.0 }
    val lambda = Pid("44", "Commanded lambda", "", 2, 3) { 2.0 * (it[0] * 256 + it[1]) / 65536 }
    val stft = Pid("06", "Short-term fuel trim", "%", 1, 1) { (it[0] - 128) * 100 / 128.0 }
    val ltft = Pid("07", "Long-term fuel trim", "%", 1, 1) { (it[0] - 128) * 100 / 128.0 }

    /**
     * Toyota data blocks that this car answered in the deep scan, by module (request → reply).
     * Used by the Find-changes test to see which bytes move when something is switched.
     */
    val knownBlocks: List<Triple<String, String, List<String>>> = listOf(
        Triple("7C6", "7CE", "24 26 29 3C 49 4A 4B 4C 53 82 89 9A".split(" ")),
        Triple("727", "72F", "01 03 04 05 06 07 09 0F 10 11 12 13 14 15 16 17 1C 22".split(" ")),
        Triple("7B0", "7B8", "04 05 06 07 0A 1C 1D 1F 20 3D 3E 47 48 58 5A 5E 5F A0 A1 A2 BF".split(" ")),
        Triple("780", "788", "01 05 06 0A 0B 20 E1 EC".split(" ")),
        Triple("7A1", "7A9", "03 0C 15 22 24 25 27 29 42 44 45 47 48 82 E2".split(" ")),
        Triple("712", "71A", "21 25 26 41 61 62 87 92 C0 E1".split(" ")),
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
        "C0200" to "Front right wheel speed sensor. Check the sensor, its wiring, and the wheel bearing.",
        "C0205" to "Front left wheel speed sensor. Check the sensor, its wiring, and the wheel bearing.",
        "C0210" to "Rear right wheel speed sensor. Check the sensor, its wiring, and the wheel bearing.",
        "C0215" to "Rear left wheel speed sensor. Check the sensor, its wiring, and the wheel bearing.",
        "C1241" to "Low power supply voltage to the brake computer. Usually stored after the 12V battery was weak, flat or disconnected — test the 12V battery. If it is healthy and the code doesn't return after clearing, it was a one-off.",
        "U0073" to "CAN communication bus off: the car's computers briefly lost their network link. Usually set at the same moment as C1241/U0126 by a low 12V voltage event; if it keeps returning, have the 12V battery, earth points and CAN wiring checked.",
        "U0126" to "Lost communication with the steering angle sensor. Together with C1241 this usually comes from a low-voltage event (weak or disconnected 12V battery), not a broken sensor. Clear it and see if it returns.",
        "C1259" to "Hybrid system regenerative braking malfunction. Usually set together with a hybrid (P) code — read those first.",
        "C1310" to "Hybrid system malfunction reported to the brake computer. Read the hybrid (P) codes first.",
    )

    fun describe(code: String): String = known[code] ?: when (code.firstOrNull()) {
        'P' -> "Powertrain code (engine / hybrid system). Search \"$code Prius\" for details."
        'C' -> "Chassis code (brakes, steering, suspension)."
        'B' -> "Body code (airbags, lights, comfort)."
        'U' -> "Network code: modules not communicating."
        else -> ""
    }
}
