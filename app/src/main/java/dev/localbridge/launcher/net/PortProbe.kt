package dev.localbridge.launcher.net

import java.net.InetSocketAddress
import java.net.Socket

data class PortsStatus(
    val login3000: Boolean,
    val game4000: Boolean,
    val admin8080: Boolean,
) {
    val allUp: Boolean get() = login3000 && game4000 && admin8080
}

object PortProbe {
    val REQUIRED_PORTS = intArrayOf(3000, 4000, 8080)

    fun isPortOpen(port: Int, host: String = "127.0.0.1", timeoutMs: Int = 250): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    fun checkAll(): PortsStatus {
        return PortsStatus(
            login3000 = isPortOpen(3000),
            game4000 = isPortOpen(4000),
            admin8080 = isPortOpen(8080),
        )
    }

    fun waitForAllPorts(timeoutMs: Long = 10_000L, pollIntervalMs: Long = 250L): PortsStatus {
        val deadline = System.currentTimeMillis() + timeoutMs
        var latest = checkAll()
        while (!latest.allUp && System.currentTimeMillis() < deadline) {
            Thread.sleep(pollIntervalMs)
            latest = checkAll()
        }
        return latest
    }
}
