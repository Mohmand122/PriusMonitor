# Prius Monitor — OBD2 app for a 2014 Toyota Prius

An Android app for the car's Android screen (or any Android phone). It connects to an ELM327 OBD2 adapter and shows:

- **Live data**: speed, engine RPM, hybrid battery level, coolant temperature, 12V battery voltage, engine load, throttle, intake and outside air temperature, and fuel level. Values turn amber or red when something needs attention: overheating above 105 °C, a weak 12V battery, or low hybrid battery.
- **Faults**: reads stored, pending and permanent fault codes from the **engine** and **hybrid system** computers, plus the **ABS / brakes / skid control**, **airbag** and **power steering** computers (experimental: Toyota's own protocol, to be confirmed on the car). Explains common Prius codes in plain words, including wheel speed sensor faults, and clears engine and hybrid codes.
- **Trip recording**: saves every reading to a CSV file you can open in Excel.
- **Console**: send raw ELM327/OBD2 commands, for testing and adding new readings.
- **Demo mode**: try the whole app without a car or an adapter.

The screens are dark with large text for use while driving, and the display stays on while the app is open.

---

## 1. Buy an adapter

On Android car screens, **Wi-Fi or USB adapters work best**. Many car screens don't let apps use their Bluetooth.

| Type | What to look for |
|---|---|
| **Wi-Fi** (recommended) | "ELM327 WiFi" (Vgate iCar Pro Wi-Fi, OBDLink MX Wi-Fi, or similar). Its default address is 192.168.0.10, port 35000. |
| **USB** | "ELM327 USB" with an FTDI or CH340 chip. Plug it into the screen's USB port. |
| Bluetooth | Only if apps on your screen can use Bluetooth. Pair it first (PIN 1234 or 0000). |

Avoid the cheapest "v2.1" clones. They often drop the connection or give wrong data.

The OBD2 port on the Prius is under the dashboard, below the steering wheel.

## 2. Build the app (needs a computer, done once)

1. Install **Android Studio** (free) from developer.android.com/studio.
2. Unzip this folder, then in Android Studio choose **File → Open** and select the `PriusMonitor` folder.
3. Wait for Gradle sync to finish. The first time, it downloads what it needs. If it asks to create or fix the Gradle wrapper, say **Yes**.
4. Choose **Build → Build App Bundle(s) / APK(s) → Build APK(s)**.
5. When it finishes, click **locate**. The file is `app/build/outputs/apk/debug/app-debug.apk`.

## 3. Install it on the car screen

1. Copy `app-debug.apk` to a USB stick and plug it into the car screen.
2. Open it with the screen's **File Manager**.
3. If Android blocks it, allow **Install unknown apps** for the File Manager, then tap the APK again.
4. Open **Prius Monitor** from the app list.

## 4. Use it

1. Plug the adapter into the car and press the car's **POWER** button (READY on, or ignition ON).
2. For Wi-Fi: in the screen's Wi-Fi settings, join the adapter's network (often "WiFi_OBDII").
3. In the app, choose the adapter type at the top and press **Connect**.
   - Wi-Fi: keep 192.168.0.10 / 35000 unless the adapter's box says otherwise.
   - USB: pick 38400 first. If it fails, try 115200.
4. **Live data** starts updating straight away. Press **Record trip** to save a log.
5. **Faults → Scan for faults** reads the codes. **Clear codes** turns off the warning light; do this only when parked.

Trip files are saved in `Android/data/com.prius.monitor/files/trips/` on the screen's storage.

## Limits to know

- **This code has not been compiled or tested on a real car yet.** The first build might need small fixes in Android Studio. The fault-code and reply parsing logic has been checked.
- The ABS, airbag and power-steering checks use Toyota's own addresses and are **experimental**. If a module shows "no reply", use the Console to test commands and the app can be adjusted for your car. Suspension, shock absorber and brake wear can't be measured: the car has no sensors for them.
- **Hybrid battery %** is the car's own reading (standard PID 5B). Per-block battery voltages (for checking weak battery modules) are Toyota-specific. They can be added later using the Console tab, once we see how your car answers.
- If the screen's Wi-Fi joins the adapter but the app can't connect, turn off mobile data or "switch to better network" on the screen, so Android doesn't route around a Wi-Fi network that has no internet.

## Project layout

```
app/src/main/java/com/prius/monitor/
  MainActivity.kt   screens, live polling, fault scan, trip recording
  Elm327.kt         ELM327 commands, setup for the Prius (CAN 500k), reply parsing
  Obd.kt            live readings, fault-code decoding, Prius code descriptions
  Transports.kt     Wi-Fi, USB, Bluetooth and Demo connections
```

To add a reading, add one line to `Obd.livePids`, for example:
`Pid("0B", "Intake pressure", "kPa", 1) { it[0].toDouble() }`
