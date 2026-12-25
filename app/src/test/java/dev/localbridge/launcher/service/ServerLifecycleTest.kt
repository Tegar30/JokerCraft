package dev.localbridge.launcher.service

import dev.localbridge.launcher.net.PortsStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ServerLifecycleTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun buildFailedPortsListIncludesOnlyDownPorts() {
        val allDown = PortsStatus(login3000 = false, game4000 = false, admin = false, cdn = false)
        assertEquals(
            listOf(3000, 4000, 18081, 18082),
            ServerLifecycle.buildFailedPortsList(allDown, adminPort = 18081, cdnPort = 18082),
        )

        val partial = PortsStatus(login3000 = true, game4000 = false, admin = true, cdn = false)
        assertEquals(
            listOf(4000, 18082),
            ServerLifecycle.buildFailedPortsList(partial, adminPort = 18081, cdnPort = 18082),
        )

        val allUp = PortsStatus(login3000 = true, game4000 = true, admin = true, cdn = true)
        assertTrue(ServerLifecycle.buildFailedPortsList(allUp, adminPort = 18081, cdnPort = 18082).isEmpty())
    }

    @Test
    fun readAndClearLastStartErrorHandlesMissingBlankAndPopulatedFile() {
        val userDataDir = tempFolder.newFolder("user_data")
        assertNull(ServerLifecycle.readLastStartError(userDataDir))

        val errorFile = File(userDataDir, ServerForegroundService.LAST_START_ERROR_FILE)
        errorFile.writeText("   \n  ", Charsets.UTF_8)
        assertNull(ServerLifecycle.readLastStartError(userDataDir))

        errorFile.writeText("  Port 18081 is already in use  \n", Charsets.UTF_8)
        assertEquals("Port 18081 is already in use", ServerLifecycle.readLastStartError(userDataDir))

        ServerLifecycle.clearLastStartError(userDataDir)
        assertFalse(errorFile.exists())
        assertNull(ServerLifecycle.readLastStartError(userDataDir))
    }

    @Test
    fun resolveStartOutcomePrioritizesStartErrorOverPorts() {
        val allUp = PortsStatus(login3000 = true, game4000 = true, admin = true, cdn = true)
        val okOutcome = ServerLifecycle.resolveStartOutcome(allUp, null, adminPort = 18081, cdnPort = 18082)
        assertTrue(okOutcome.ok)
        assertTrue(okOutcome.message.contains("Offline server is running"))

        val withErrorFile = ServerLifecycle.resolveStartOutcome(
            allUp,
            "Custom start failure",
            adminPort = 18081,
            cdnPort = 18082,
        )
        assertFalse(withErrorFile.ok)
        assertEquals("Custom start failure", withErrorFile.message)

        val partial = PortsStatus(login3000 = true, game4000 = false, admin = true, cdn = false)
        val partialOutcome = ServerLifecycle.resolveStartOutcome(partial, null, adminPort = 18081, cdnPort = 18082)
        assertFalse(partialOutcome.ok)
        assertTrue(partialOutcome.message.contains("4000, 18082"))
    }

    @Test
    fun resolveStopOutcomeReportsAllDownVsPartial() {
        val allDown = PortsStatus(login3000 = false, game4000 = false, admin = false, cdn = false)
        val stopped = ServerLifecycle.resolveStopOutcome(allDown)
        assertTrue(stopped.allDown)
        assertEquals("Offline server stopped.", stopped.message)

        val stillUp = PortsStatus(login3000 = false, game4000 = true, admin = false, cdn = false)
        val stopping = ServerLifecycle.resolveStopOutcome(stillUp)
        assertFalse(stopping.allDown)
        assertTrue(stopping.message.contains("still shutting down"))
    }
}
