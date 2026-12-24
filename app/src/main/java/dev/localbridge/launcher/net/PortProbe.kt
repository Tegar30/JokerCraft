package dev.localbridge.launcher.net

import java.net.InetSocketAddress
import java.net.Socket

data class PortsStatus(
    val login3000: Boolean,
    val game4000: Boolean,
    val admin: Boolean,
) {
    val allUp: Boolean get() = login3000 && game4000 && admin
}

object PortProbe {
    // Admin UI port: ACE_ADMIN_PORT env (1-65535) when valid, else 18081.
    // Default avoids port conflicts with other local services.
    val ADMIN_PORT: Int = run {
        val raw = System.getenv("ACE_ADMIN_PORT")?.trim()
        val parsed = raw?.toIntOrNull()
        if (parsed != null && parsed in 1..65535) parsed else 18081
    }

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
            admin = isPortOpen(ADMIN_PORT),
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
