package com.prius.monitor

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Bluetooth Low Energy ELM327 adapters, such as the MUCAR BT200 Max, Vgate iCar Pro BLE 4.0
 * and OBDLink CX. These adapters don't publish their data channel, so after connecting the app
 * reads the adapter's GATT profile and picks a service that has both a writable and a
 * notifying characteristic — the same way general-purpose OBD apps do.
 *
 * Only ELM327 text commands are ever sent (the same as any third-party OBD app). If no
 * suitable channel is found, nothing is sent and the profile report is shown instead.
 */
@SuppressLint("MissingPermission")
class BleTransport(private val context: Context, private val device: BluetoothDevice) : Transport {
    override val name = "Bluetooth LE ${device.name ?: device.address}"

    /** Human-readable GATT profile: services, characteristics and their properties. */
    var profile = ""
        private set
    var channel = ""
        private set

    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private val rx = LinkedBlockingQueue<ByteArray>()
    private var leftover: ByteArray? = null

    private val connected = CountDownLatch(1)
    private val discovered = CountDownLatch(1)
    private val descriptorDone = CountDownLatch(1)
    @Volatile private var writeDone: CountDownLatch? = null
    @Volatile private var failure: String? = null

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                connected.countDown()
            } else {
                failure = "Bluetooth LE connection closed (status $status)."
                connected.countDown(); discovered.countDown(); descriptorDone.countDown()
                writeDone?.countDown()
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = discovered.countDown()

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) =
            descriptorDone.countDown()

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            writeDone?.countDown()
        }

        // Android 12 and older
        @Deprecated("Used on Android 12 and older")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            c.value?.let { rx.offer(it.copyOf()) }
        }

        // Android 13 and newer
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            rx.offer(value.copyOf())
        }
    }

    override fun open() {
        val g = if (Build.VERSION.SDK_INT >= 23)
            device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        else device.connectGatt(context, false, callback)
        gatt = g
        if (!connected.await(15, TimeUnit.SECONDS) || failure != null) {
            throw IllegalStateException(
                (failure ?: "The adapter did not accept the Bluetooth LE connection.") +
                    "\n\nCheck that it is plugged in, the car is ON, and no other app (such as the MUCAR app) is connected to it."
            )
        }
        Thread.sleep(400)
        g.discoverServices()
        discovered.await(10, TimeUnit.SECONDS)
        failure?.let { throw IllegalStateException(it) }

        profile = describe(g)
        val (write, notify) = pickChannel(g)
            ?: throw IllegalStateException(
                "Connected, but no ELM327 data channel was found on this adapter. No commands were sent.\n\n$profile"
            )
        writeChar = write
        channel = "service ${write.service.uuid}\nwrite ${write.uuid}\nnotify ${notify.uuid}"

        g.setCharacteristicNotification(notify, true)
        val cccd = notify.getDescriptor(CCCD)
        if (cccd != null) {
            val value = if (notify.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0)
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(cccd, value)
            } else {
                @Suppress("DEPRECATION")
                cccd.value = value
                @Suppress("DEPRECATION")
                g.writeDescriptor(cccd)
            }
            descriptorDone.await(5, TimeUnit.SECONDS)
        }
        failure?.let { throw IllegalStateException(it) }
    }

    override fun write(data: ByteArray) {
        failure?.let { throw IllegalStateException(it) }
        val g = gatt ?: throw IllegalStateException("Not connected")
        val c = writeChar ?: throw IllegalStateException("Not connected")
        val type = if (c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0)
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        var i = 0
        while (i < data.size) {
            val chunk = data.copyOfRange(i, minOf(data.size, i + 20)) // fits the default BLE packet size
            val latch = CountDownLatch(1)
            writeDone = latch
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeCharacteristic(c, chunk, type)
            } else {
                c.writeType = type
                @Suppress("DEPRECATION")
                c.value = chunk
                @Suppress("DEPRECATION")
                g.writeCharacteristic(c)
            }
            latch.await(2, TimeUnit.SECONDS)
            i += 20
        }
    }

    override fun read(buf: ByteArray, timeoutMs: Int): Int {
        failure?.let { throw IllegalStateException(it) }
        val packet = leftover ?: rx.poll(timeoutMs.toLong(), TimeUnit.MILLISECONDS) ?: return 0
        leftover = null
        val n = minOf(packet.size, buf.size)
        System.arraycopy(packet, 0, buf, 0, n)
        if (packet.size > n) leftover = packet.copyOfRange(n, packet.size)
        return n
    }

    override fun close() {
        try { gatt?.disconnect() } catch (_: Exception) {}
        try { gatt?.close() } catch (_: Exception) {}
        gatt = null; writeChar = null
    }

    companion object {
        private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        /** Services used by common BLE ELM327 adapters, tried first. */
        private val preferred = listOf("0000fff0", "0000ffe0", "000018f0", "e7810a71", "0000ae30", "0000ffb0")

        /** Generic Bluetooth services that never carry OBD data. */
        private val generic = listOf("00001800", "00001801", "0000180a", "0000180f")

        private fun flags(c: BluetoothGattCharacteristic): String {
            val p = c.properties
            return listOfNotNull(
                "READ".takeIf { p and BluetoothGattCharacteristic.PROPERTY_READ != 0 },
                "WRITE".takeIf { p and BluetoothGattCharacteristic.PROPERTY_WRITE != 0 },
                "WRITE_NO_RESPONSE".takeIf { p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0 },
                "NOTIFY".takeIf { p and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0 },
                "INDICATE".takeIf { p and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0 },
            ).joinToString(",")
        }

        fun describe(g: BluetoothGatt): String {
            val sb = StringBuilder("BLE PROFILE (${g.device.name ?: "unnamed"} ${g.device.address})\n")
            for (s in g.services) {
                sb.append("SERVICE ").append(s.uuid).append('\n')
                for (c in s.characteristics) sb.append("  CHAR ").append(c.uuid).append(" [").append(flags(c)).append("]\n")
            }
            return sb.toString()
        }

        private fun pickChannel(g: BluetoothGatt): Pair<BluetoothGattCharacteristic, BluetoothGattCharacteristic>? {
            val services = g.services.filter { s -> generic.none { s.uuid.toString().startsWith(it) } }
                .sortedBy { s -> preferred.indexOfFirst { s.uuid.toString().startsWith(it) }.let { if (it < 0) 99 else it } }
            for (s in services) {
                val w = s.characteristics.firstOrNull {
                    it.properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
                }
                val n = s.characteristics.firstOrNull {
                    it.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
                }
                if (w != null && n != null) return w to n
            }
            return null
        }
    }
}
