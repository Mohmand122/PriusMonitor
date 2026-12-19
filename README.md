# PriusMonitor Pro — 0.5.0

OBD2 diagnostic app for the owner's **2014 Toyota Prius S** (3rd generation, ZVW30 family; exact market and ECU calibration still to be confirmed), built for its Android head unit.

Head unit reported by the owner: Android label `NK 12.0` (not verified as API 31), MCU `1810-WJ_22.10.24__399`, build `NA_2023.08.28.13_3_2224`.

**Download the latest APK:** https://github.com/Mohmand122/PriusMonitor/releases/download/latest/PriusMonitor.apk
Every push to `main` builds it automatically (GitHub Actions, `.github/workflows/build.yml`).

## New in 0.5.0 — Bluetooth LE / MUCAR BT200 Max

Merged from the owner's *MUCAR 0.4.0* preparation build (which noted that the BT200 Max uses Bluetooth Low Energy and does not publish its GATT UUIDs or framing):

- New connection type **Bluetooth LE / MUCAR**: scans for 10 s (Android 9–11 location permission and Android 12+ scan/connect permissions handled), lists adapters with likely OBD names first.
- On connect it records the adapter's **BLE profile** (services, characteristics, properties) and picks a service with a writable and a notifying characteristic — preferring the services common ELM327 BLE adapters use (FFF0, FFE0, 18F0, E7810A71…).
- Only ELM327 text commands are sent, as with any third-party OBD app. If no suitable channel is found, **nothing is sent** and the profile report is shown and logged instead.
- The BLE profile and chosen channel are included in the Vehicle report.
- The BT200 Max's own full-system and bidirectional functions belong to the MUCAR app; this app does not assume access to them. Close the MUCAR app before connecting, as the adapter accepts one app at a time.
- Systems tab: each Toyota module now has its own description.

## What 0.4.0 does

| Screen | What it does |
|---|---|
| **Live data** | Speed, RPM, hybrid battery charge, coolant, 12V voltage, load, throttle, intake/outside air, fuel level. Amber/red warnings. Trip recording to CSV. |
| **Faults** | Stored, pending and permanent codes from the engine and hybrid system, plus ABS/brakes, airbags and power steering (Toyota addresses, experimental). Plain-language Prius code descriptions. Clears engine and hybrid codes only — airbag codes are never cleared. |
| **Systems** | Honest capability map: each system is marked *Working* only after the car has answered; others say what is still needed. Diagnosis method and high-voltage safety guidance. |
| **Console** | Raw ELM327/OBD2 commands, and the **Vehicle report**. |

Connections: **Bluetooth Classic (SPP)**, **Bluetooth LE** (MUCAR BT200 Max and other BLE ELM327 adapters), Wi-Fi and USB ELM327 adapters. **Demo** mode is kept for trying the app, and shows a large *DEMO DATA* banner so simulated values are never mistaken for the car's.

The adapter is set to the Prius protocol (ISO 15765-4 CAN 11-bit 500 kbps); if the car doesn't answer, it falls back to automatic protocol search.

## Vehicle report (validation step)

Console → **Vehicle report** runs a **read-only** check (OBD modes 01, 03, 09, 13, 19, 21 only — nothing is written, cleared or actuated) and records:

- adapter identity, firmware, protocol and battery voltage (`ATI`, `AT@1`, `ATDP`, `ATRV`);
- supported PIDs, VIN and calibration IDs (`0100/0120/0140`, `0902`, `0904`, `090A`);
- how the ABS, airbag and steering computers answer (`03`, `13`, `1902FF`);
- how the hybrid control and hybrid battery computers answer Toyota data requests (`21xx`).

The report is shown on screen, saved to `Android/data/com.prius.monitor/files/reports/`, and can be copied. It is what's needed to add hybrid battery block voltages, inverter data and other Toyota-specific readings for this exact car.

## Roadmap

1. Run the Vehicle report on the car with the real adapter; confirm which Toyota modules answer.
2. Hybrid battery: block voltages, temperatures, internal resistance, fan (read-only).
3. Inverter / MG1 / MG2 temperatures and cooling; ABS wheel speeds and brake pressure.
4. Freeze-frame data for each code.

Out of scope by design: actuator tests, high-voltage commands, and clearing airbag (SRS) codes.

## Limits

A generic OBD2 adapter does not automatically reach every Toyota computer; enhanced data needs verified Toyota addresses and request definitions for this car's market and calibration. A fault code is evidence of a detected condition, not proof that a part is faulty. Wiring, connector, mechanical and high-voltage checks need proper equipment and often a qualified hybrid technician.

## Code

```
app/src/main/java/com/prius/monitor/
  MainActivity.kt   screens: live data, faults, systems, console, trip recording, vehicle report
  Elm327.kt         ELM327 setup, protocol fallback, ISO-TP parsing, Toyota module reads, report probe
  Obd.kt            readings, Toyota module list, fault-code decoding and descriptions
  Transports.kt     Bluetooth Classic, Wi-Fi, USB and Demo connections
  BleTransport.kt   Bluetooth LE connection: GATT profile, channel detection, notifications
```

Build locally: open in Android Studio (JDK 17), sync Gradle, Build → Build APK(s).
