# PriusMonitor Pro — 0.10.1

OBD2 diagnostic app for the owner's **2014 Toyota Prius S** (3rd generation, ZVW30 family; exact market and ECU calibration still to be confirmed), built for its Android head unit.

Head unit reported by the owner: Android label `NK 12.0` (not verified as API 31), MCU `1810-WJ_22.10.24__399`, build `NA_2023.08.28.13_3_2224`.

**Download the latest APK:** https://github.com/Mohmand122/PriusMonitor/releases/download/latest/PriusMonitor.apk
Every push to `main` builds it automatically (GitHub Actions, `.github/workflows/build.yml`).

## 0.10.1 — SAFETY ROLLBACK (23 Dec 2026)

After the Deep scan, the car showed LOW ENGINE OIL PRESSURE, red brake, ABS, skid-control and master warnings at once — the pattern of a disturbed CAN network, most likely from the scan sending tester-present frames to every ID 700–7F7 plus long request sweeps. Removed/disabled:
- Deep scan and Find-changes buttons (code kept, not reachable).
- Fault-code requests to the newly found modules 712/727/784/7C6.
- Periodic hybrid block reads (21 81 with custom flow control) — `HV_BLOCKS_ENABLED = false`.

Remaining Toyota-specific traffic: only when the user taps Scan for faults (ABS 7B0, airbag 780, steering 7A1) or Vehicle report. Live data uses standard OBD2 requests only.

Rule going forward: no address sweeps; new Toyota requests only one at a time, to known diagnostic addresses, after a single manual test.

## New in 0.10.0 — from the first Deep scan (23 Dec 2026, 17:57, READY, engine off, coolant 34 °C, SOC 63%)

Modules answering tester-present: 712→71A, 727→72F, 780→788, 784→78C, 7A1→7A9, 7C6→7CE, 7E0→7E8, 7E2→7EA (all refuse 3E itself with 7F 3E 11/12, which proves presence). 0906 CVN from 7EA. Mode 21 blocks returned: see `Obd.knownBlocks` and the raw report.

Unconfirmed candidates:
- 7E2 21 95 → 14 bytes, all 0x13 → hybrid block internal resistance (mΩ)? Shown as "candidate" under the block voltages.
- 712 21 61 → 42 41 42 7F FF and 21 62 → 3F 3F 3F 80 00 → battery temperatures (A−40 → 26/25/26 °C and 23 °C)? Not shown yet.
- 7E2 21 81 (block voltages) did not arrive complete during the scan.

Changes:
- **Find changes** (Console): guided read-only test, 15 steps × 25 s (parking brake, brake pedal, headlights, A/C, door, steering, seat belt). Reads every known block of 7C6, 727, 7B0, 780, 7A1, 712 repeatedly and logs which bytes change at each step; live polling pauses. Purpose: identify the parking-brake signal and other body data.
- Fault scan now also tries modules 712, 727, 784 and 7C6 (03 / 13 / 19).
- Hybrid block read tries frame gaps 8, 32, 64, 127 and 0 ms (`ATFCSD3000xx`) and keeps the one that works; also reads the 21 95 resistance candidate.

## New in 0.9.1

- Live readings now follow the car's own supported-PID bitmaps (01 00/20/40/…, read at connect). Supported readings are never dropped after missed answers (Bluetooth LE replies can be late); unsupported ones are skipped. Without bitmaps, missed readings are retried every minute. The supported list is logged in the Console.
- Hybrid block reads log the adapter's raw reply on the 1st and 6th failure, to diagnose lost frames.
- U0073 description.

## New in 0.9.0 — Deep scan and Share report

- **Deep scan** (Console, ~4–6 min, read-only): extra standard data (0160/0180/01A0, 0900/0906/0908); module discovery by tester-present (3E 00) on 700–7F7 with a 700–7FF receive filter and 100 ms timeout; then for each found module plus 7E0/7E2/7B0: ECU identification (1A 80/87/88/8A/90/9A/9B) and every Toyota data block 21 01–FF, with paced flow control. Only positive replies are recorded. No session changes, writes, clears or actuations. Live readings at the time of the scan are stamped at the top, so the raw blocks can be matched to known values.
- **Share report**: sends the last Vehicle report or Deep scan through Android's share sheet (WhatsApp, email, Bluetooth…).
- Not covered yet: Toyota body modules that use CAN extended addressing (750 + address byte).

## New in 0.8.0 — from the first real Vehicle report (23 Dec 2026)

What the car answered (adapter: ELM327 v1.4b over Bluetooth LE, "OBDII to Bluetooth Interpreter (dnd.cn)"; ISO 15765-4 CAN 11/500):
- Engine ECU 7E8 "ECM-EngineControl" and hybrid ECU 7EA "HPCM-HybridEtCtrl". VIN (0902) not reported. Supported: 7E8 01–20: 01 03–07 0B–11 13 15 1C 1F 20; 21–40: 21 24 2C 2E 30 31 33 34 3C 3E 40; 41–60: 42–45 47 4C–4E. 7EA: 21 30 31 33 40 42 46 49 4A 4D 4E 51 5B 60. **No fuel level (2F) or fuel rate (5E).**
- ABS 7B0/7B8: mode 03 and 19 refused (7F 11); **mode 13 works** — returned C1241 and U0126.
- Airbag 780/788 and steering 7A1/7A9: present but refuse 03/19; 13 not answered.
- Hybrid ECU 7E2/7EA, request 21 81: 35-byte reply; 14 × 2-byte block voltages, scale × 79.99/65535 (≈16.7 V each). Three consecutive frames were lost over BLE. 7E3/7EB battery ECU: no reply.

Changes:
- Receive filter reset with `ATAR` (and at start-up); Toyota module requests wait 6 s and retry once; modules that reply but refuse are shown as *present* rather than *no reply*; fault scan logs each module's status.
- ISO-TP: consecutive frames are checked for sequence; incomplete replies are discarded instead of misread.
- Long replies from the hybrid ECU are paced with custom flow control (`ATFCSH7E2`, `ATFCSD300008`, `ATFCSM1`; reset with `ATFCSM0`).
- **Hybrid battery blocks** on the Live tab every 10 s: 14 voltages, total, spread, lowest block; spread rating in Service health (≤0.3 V good, 0.3–0.6 watch, >0.6 check). Experimental.
- Fuel level tile replaced by *Distance since codes cleared* (PID 31). Plain-language C1241 and U0126.

## New in 0.7.0 — Health ratings and driving warnings

- **Cooling performance** (Good / Watch / Check): warm-up time to 80 °C, peak under load, time above 100 °C, stability while warm with the engine running. Detects overheating, a stuck-open thermostat, low coolant or air in the system. Coolant *condition* (corrosion protection) still needs a test strip, so it stays a time-based reminder.
- **Hybrid battery behaviour** (Good / Watch / Check): range of the charge level (PID 5B) and the fastest swing within one minute, after 10 minutes of driving. An early indicator of weak blocks, not a diagnosis; thresholds to be tuned once real data from this car is seen.
- **Check-engine light & readiness** (PID 0101, every 30 s): warning light, stored-code count and each emission self-test's status.
- **Warnings while driving**: red banner on every tab plus a beep for overheating (≥105 °C), 12V below 12.0 V, hybrid charge below 25%, check-engine light on, or a new fault code appearing. Tap to hide for 10 minutes. Never shown in Demo mode.

## New in 0.6.0 — Fuel and Service

**Fuel tab** — independent of the Prius's own (optimistic) display:
- Fuel flow from the mass air flow sensor (PID 10) ÷ air-fuel ratio, corrected by commanded lambda (PID 44) and fuel trims (PIDs 06/07); engine fuel rate (PID 5E) as fallback; zero when the engine is stopped (electric driving).
- Distance from road speed (PID 0D) integrated over time. Speed, RPM and airflow are now read every polling cycle; other readings take turns, so integration stays accurate.
- km/L now, fuel flow, trip km/L, distance, fuel, electric-driving share, trip time; since-fill-up totals.
- **Fill-up**: litres (tank filled to full) and odometer → true km/L from the pump and odometer. When the app saw ≥90% of that driving, it rescales its fuel calculation to match the pump.
- **Calibrate distance** against a known distance. Trip CSV now includes air flow, fuel flow and km/L.

**Service tab** — the car has no sensors for oil condition, brake fluid or coolant age, so:
- Service reminders for 14 items (oil, filters, hybrid battery fan, brake fluid, brakes, tyres, engine and inverter coolant, EGR clean, plugs, transaxle fluid, 12V battery, wipers), with editable km/month intervals set for hot, dusty conditions. Status: OK / Due soon / Overdue / Not set.
- Odometer estimate = last entered odometer (or fill-up) + distance measured since.
- Live health checks: 12V charging voltage, coolant temperature (overheating, thermostat stuck open), fuel trims (lean/rich), hybrid battery charge.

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
  Fuel.kt           fuel flow, distance, trip and fill-up totals, calibration
  Maintenance.kt    service items, intervals, odometer tracking, due status
  Health.kt         cooling and hybrid battery ratings, readiness (PID 0101) parsing
```

Build locally: open in Android Studio (JDK 17), sync Gradle, Build → Build APK(s).
