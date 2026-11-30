package com.pixhawk.gcslab.link

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.hoho.android.usbserial.driver.CdcAcmSerialDriver
import com.hoho.android.usbserial.driver.ProbeTable
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

object UsbDevices {
    private const val ACTION_USB_PERMISSION = "com.pixhawk.gcslab.USB_PERMISSION"

    /** Flight-controller USB IDs that enumerate as CDC-ACM but aren't in the default table. */
    private val fcTable = ProbeTable().apply {
        addProduct(0x26AC, 0x0010, CdcAcmSerialDriver::class.java) // PX4 FMU v1
        addProduct(0x26AC, 0x0011, CdcAcmSerialDriver::class.java) // Pixhawk 1 / 2.4.8 (fmuv2/v3)
        addProduct(0x26AC, 0x0012, CdcAcmSerialDriver::class.java) // fmuv4
        addProduct(0x26AC, 0x0032, CdcAcmSerialDriver::class.java) // fmuv5
        addProduct(0x1209, 0x5740, CdcAcmSerialDriver::class.java) // ArduPilot ChibiOS
        addProduct(0x1209, 0x5741, CdcAcmSerialDriver::class.java) // ArduPilot ChibiOS (composite)
        addProduct(0x2DAE, 0x1011, CdcAcmSerialDriver::class.java) // Cube Black
        addProduct(0x2DAE, 0x1016, CdcAcmSerialDriver::class.java) // Cube Orange
        addProduct(0x35A7, 0x0016, CdcAcmSerialDriver::class.java) // Holybro Pixhawk 6C
    }

    fun findDrivers(context: Context): List<UsbSerialDriver> {
        val manager = context.getSystemService(Context.USB_SERVICE) as UsbManager
        val found = LinkedHashMap<String, UsbSerialDriver>()
        UsbSerialProber(fcTable).findAllDrivers(manager).forEach { found[it.device.deviceName] = it }
        UsbSerialProber.getDefaultProber().findAllDrivers(manager).forEach {
            found.putIfAbsent(it.device.deviceName, it)
        }
        return found.values.toList()
    }

    fun describe(device: UsbDevice): String {
        val name = device.productName ?: device.deviceName
        return "%s (%04X:%04X)".format(name, device.vendorId, device.productId)
    }

    /** Blocks (max 30 s) until the user answers the USB permission dialog. */
    fun requestPermissionBlocking(context: Context, device: UsbDevice): Boolean {
        val manager = context.getSystemService(Context.USB_SERVICE) as UsbManager
        if (manager.hasPermission(device)) return true
        val latch = CountDownLatch(1)
        var granted = false
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                if (intent.action == ACTION_USB_PERMISSION) {
                    granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    latch.countDown()
                }
            }
        }
        ContextCompat.registerReceiver(
            context, receiver, IntentFilter(ACTION_USB_PERMISSION), ContextCompat.RECEIVER_NOT_EXPORTED
        )
        try {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(
                context, 0, Intent(ACTION_USB_PERMISSION).setPackage(context.packageName), flags
            )
            manager.requestPermission(device, pi)
            latch.await(30, TimeUnit.SECONDS)
        } finally {
            runCatching { context.unregisterReceiver(receiver) }
        }
        return granted || manager.hasPermission(device)
    }
}

/** USB OTG serial link built on usb-serial-for-android. */
class UsbSerialLink(private val context: Context, private val config: LinkConfig.Usb) : Link {
    private var port: UsbSerialPort? = null

    override fun open() {
        val drivers = UsbDevices.findDrivers(context)
        if (drivers.isEmpty()) throw IOException("No USB serial device found. Check the OTG cable.")
        val driver = drivers.firstOrNull { it.device.deviceName == config.deviceName } ?: drivers.first()
        if (!UsbDevices.requestPermissionBlocking(context, driver.device)) {
            throw IOException("USB permission denied")
        }
        val manager = context.getSystemService(Context.USB_SERVICE) as UsbManager
        val connection = manager.openDevice(driver.device) ?: throw IOException("Unable to open USB device")
        val p = driver.ports.first()
        p.open(connection)
        try {
            p.setParameters(config.baud, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
        } catch (_: UnsupportedOperationException) {
            // CDC-ACM devices (Pixhawk USB) ignore the baud rate.
        }
        runCatching { p.dtr = true; p.rts = true }
        port = p
    }

    override fun read(buffer: ByteArray): Int {
        val p = port ?: return -1
        return p.read(buffer, 200)
    }

    override fun write(data: ByteArray) {
        val p = port ?: throw IOException("USB port closed")
        synchronized(this) { p.write(data, 500) }
    }

    override fun close() {
        runCatching { port?.close() }
        port = null
    }
}

/** Bluetooth classic RFCOMM/SPP link (HC-05, HC-06, ESP32 BT-serial bridges). */
@SuppressLint("MissingPermission") // callers check BLUETOOTH_CONNECT before connecting
class BluetoothLink(private val context: Context, private val config: LinkConfig.Bluetooth) : Link {
    private var socket: BluetoothSocket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null
    @Volatile private var closed = false

    override fun open() {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            ?: throw IOException("Bluetooth not available")
        if (!adapter.isEnabled) throw IOException("Bluetooth is turned off")
        adapter.cancelDiscovery()
        val device = adapter.getRemoteDevice(config.address)
        val s = try {
            device.createRfcommSocketToServiceRecord(SPP_UUID).also { it.connect() }
        } catch (first: IOException) {
            try {
                device.createInsecureRfcommSocketToServiceRecord(SPP_UUID).also { it.connect() }
            } catch (_: IOException) {
                throw first
            }
        }
        socket = s
        input = s.inputStream
        output = s.outputStream
    }

    override fun read(buffer: ByteArray): Int {
        val inp = input ?: return -1
        return try {
            inp.read(buffer)
        } catch (e: IOException) {
            if (closed) -1 else throw e
        }
    }

    override fun write(data: ByteArray) {
        val out = output ?: throw IOException("Bluetooth socket closed")
        synchronized(this) { out.write(data) }
    }

    override fun close() {
        closed = true
        runCatching { socket?.close() }
        socket = null; input = null; output = null
    }

    companion object {
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }
}

fun createLink(context: Context, config: LinkConfig): Link = when (config) {
    is LinkConfig.Udp -> UdpLink(config)
    is LinkConfig.Tcp -> TcpLink(config)
    is LinkConfig.Usb -> UsbSerialLink(context, config)
    is LinkConfig.Bluetooth -> BluetoothLink(context, config)
}
