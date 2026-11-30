package com.pixhawk.gcslab.link

import java.io.IOException

/** How the GCS reaches the flight controller. */
sealed interface LinkConfig {
    val label: String

    /**
     * UDP. With [remoteHost] == null the GCS listens on [localPort] and replies to whoever
     * sent the last packet (the usual setup for ESP8266/ESP32 bridges, mavlink-router and SITL
     * `--out udp:<phone>:14550`). With a host set, it sends to [remoteHost]:[remotePort].
     */
    data class Udp(
        val localPort: Int = 14550,
        val remoteHost: String? = null,
        val remotePort: Int = 14550,
    ) : LinkConfig {
        override val label: String
            get() = if (remoteHost.isNullOrBlank()) "UDP :$localPort" else "UDP $remoteHost:$remotePort"
    }

    /** TCP client, e.g. a Raspberry Pi companion (port 5760) or ArduPilot SITL. */
    data class Tcp(val host: String, val port: Int = 5760) : LinkConfig {
        override val label: String get() = "TCP $host:$port"
    }

    /** USB OTG serial: SiK telemetry radio, FTDI cable, or the Pixhawk's own USB port. */
    data class Usb(val deviceName: String? = null, val baud: Int = 57600) : LinkConfig {
        override val label: String get() = "USB ${deviceName ?: "auto"} @ $baud"
    }

    /** Bluetooth classic SPP (HC-05/HC-06 wired to TELEM1/TELEM2). */
    data class Bluetooth(val address: String, val name: String? = null) : LinkConfig {
        override val label: String get() = "BT ${name ?: address}"
    }
}

/** A raw byte transport. Implementations are used from a single reader thread plus writers. */
interface Link {
    /** Opens the transport. Blocking; throws [IOException] on failure. */
    @Throws(IOException::class)
    fun open()

    /**
     * Reads available bytes into [buffer]. Blocks for at most a short timeout.
     * Returns the number of bytes read, 0 on timeout, or -1 when the link is closed for good.
     */
    @Throws(IOException::class)
    fun read(buffer: ByteArray): Int

    /** Writes a complete MAVLink frame. Thread-safe. */
    @Throws(IOException::class)
    fun write(data: ByteArray)

    fun close()
}
