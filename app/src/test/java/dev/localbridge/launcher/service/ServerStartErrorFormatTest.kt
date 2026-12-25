package dev.localbridge.launcher.service

import org.junit.Assert.assertTrue
import org.junit.Test

class ServerStartErrorFormatTest {

    @Test
    fun formatStartFailureMessage_includesSpecificPortOnAddressInUse() {
        val msg3000 = ServerForegroundService.formatStartFailureMessage(
            "OSError: [Errno 98] Address already in use ('127.0.0.1', 3000)",
            adminPort = 18081,
        )
        assertTrue(msg3000.contains("3000"))
        assertTrue(msg3000.contains("already in use", ignoreCase = true))

        val msg18081 = ServerForegroundService.formatStartFailureMessage(
            "EADDRINUSE: bind failed on :18081",
            adminPort = 18081,
        )
        assertTrue(msg18081.contains("18081"))
        assertTrue(msg18081.contains("Close any other app", ignoreCase = true))

        val msgCustom = ServerForegroundService.formatStartFailureMessage(
            "Address already in use on port 19090",
            adminPort = 19090,
        )
        assertTrue(msgCustom.contains("19090"))

        val msg18082 = ServerForegroundService.formatStartFailureMessage(
            "EADDRINUSE: bind failed on 127.0.0.1:18082",
            adminPort = 18081,
            cdnPort = 18082,
        )
        assertTrue(msg18082.contains("18082"))
        assertTrue(msg18082.contains("Close any other app", ignoreCase = true))
    }

    @Test
    fun formatStartFailureMessage_listsAllPortsWhenPortNotInError() {
        val msg = ServerForegroundService.formatStartFailureMessage(
            "OSError: [Errno 98] Address already in use",
            adminPort = 18081,
            cdnPort = 18082,
        )
        assertTrue(msg.contains("3000"))
        assertTrue(msg.contains("4000"))
        assertTrue(msg.contains("18081"))
        assertTrue(msg.contains("18082"))
    }

    @Test
    fun formatPortUnavailableMessage_namesFailedPorts() {
        val msg = ServerForegroundService.formatPortUnavailableMessage(listOf(4000, 18081, 18082))
        assertTrue(msg.contains("4000"))
        assertTrue(msg.contains("18081"))
        assertTrue(msg.contains("18082"))
        assertTrue(msg.contains("Close any other app", ignoreCase = true))
    }
}
