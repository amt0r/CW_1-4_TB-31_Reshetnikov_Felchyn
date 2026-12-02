package com.remotepad.server

import com.remotepad.protocol.AuthRequest
import com.remotepad.protocol.EventType
import com.remotepad.protocol.InputEventPacket
import com.remotepad.protocol.PacketCodec
import com.remotepad.server.auth.PinAuthenticator
import com.remotepad.server.auth.SessionRegistry
import com.remotepad.server.db.HostSettings
import com.remotepad.server.db.ServerDatabase
import com.remotepad.server.db.SessionStore
import com.remotepad.server.input.CursorSmoother
import com.remotepad.server.net.ConnectionState
import com.remotepad.server.net.PacketHandler
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ServerDatabaseTest {
    private lateinit var tempDir: File
    private lateinit var db: ServerDatabase

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("remotepad-db-test").toFile()
        db = ServerDatabase.open(File(tempDir, "test-server.db"))
    }

    @AfterTest
    fun tearDown() {
        db.close()
        tempDir.deleteRecursively()
    }

    @Test
    fun `settings are created with defaults and updated`() {
        val defaults = HostSettings(hostName = "WORK-PC", port = 8080, maxSessions = 3)
        val loaded = db.loadOrCreateSettings(defaults)
        assertEquals(defaults, loaded)

        val updated = defaults.copy(port = 9090, maxSessions = 5, cursorSensitivity = 1.8f)
        db.updateSettings(updated)
        assertEquals(updated, db.loadOrCreateSettings(defaults))
    }

    @Test
    fun `device sessions support open, close and cascade delete`() {
        db.openSessionSync("tok-1", "Pixel 8", "192.168.1.42", "fcm-1", now = 1000L)
        db.openSessionSync("tok-2", "Pixel 8", "192.168.1.42", "fcm-2", now = 2000L)

        val device = db.getDeviceByName("Pixel 8")
        assertNotNull(device)
        assertEquals("fcm-2", device.pushToken)
        assertEquals(1000L, device.firstSeenAt)
        assertEquals(2000L, device.lastSeenAt)

        assertEquals(2, db.activeSessions().size)

        db.closeSessionSync("tok-1", "CLIENT_DISCONNECT", now = 3000L)
        assertEquals(1, db.activeSessions().size)

        val allSessions = db.sessionsForDevice(device.id)
        assertEquals(2, allSessions.size)
        assertFalse(allSessions.first { it.sessionToken == "tok-1" }.isActive)
        assertEquals("CLIENT_DISCONNECT", allSessions.first { it.sessionToken == "tok-1" }.disconnectReason)

        // Видалення пристрою має каскадно видалити всі пов'язані сесії
        db.deleteDevice("Pixel 8")
        assertNull(db.getDeviceByName("Pixel 8"))
        assertTrue(db.sessionsForDevice(device.id).isEmpty())
    }

    @Test
    fun `closeAllActiveSessions marks remaining sessions inactive`() {
        db.openSessionSync("tok-a", "Phone A", "10.0.0.2", null)
        db.openSessionSync("tok-b", "Phone B", "10.0.0.3", null)
        assertEquals(2, db.activeSessions().size)

        db.closeAllActiveSessions("SERVER_STOPPED")
        assertTrue(db.activeSessions().isEmpty())
    }

    @Test
    fun `database creates all expected indexes`() {
        val deviceIndexes = db.indexNames("trusted_devices")
        assertTrue(deviceIndexes.any { it.contains("uq_trusted_devices_name") })
        assertTrue(deviceIndexes.any { it.contains("idx_trusted_devices_last_seen") })

        val sessionIndexes = db.indexNames("device_sessions")
        assertTrue(sessionIndexes.any { it.contains("idx_device_sessions_device_id") })
        assertTrue(sessionIndexes.any { it.contains("idx_device_sessions_active_time") })

        val auditIndexes = db.indexNames("auth_audit_log")
        assertTrue(auditIndexes.any { it.contains("idx_auth_audit_created") })
        assertTrue(auditIndexes.any { it.contains("idx_auth_audit_device_success") })
    }

    @Test
    fun `auth audit log records attempts`() {
        db.recordAuthAttemptSync("Pixel 8", "192.168.1.50", isSuccess = false, failureReason = "Невірний PIN-код")
        db.recordAuthAttemptSync("Pixel 8", "192.168.1.50", isSuccess = true)
        assertEquals(2L, db.auditLogCount())
    }

    @Test
    fun `packet handler forwards session lifecycle to session store`() {
        val events = mutableListOf<String>()
        val spyStore = object : SessionStore {
            override fun recordSessionOpened(
                sessionToken: String,
                deviceName: String,
                remoteAddress: String,
                pushToken: String?
            ) {
                events += "open:$deviceName"
            }

            override fun recordSessionClosed(sessionToken: String, reason: String) {
                events += "close:$reason"
            }

            override fun recordAuthAttempt(
                deviceName: String,
                remoteAddress: String,
                isSuccess: Boolean,
                failureReason: String?
            ) {
                events += "auth:$deviceName:$isSuccess"
            }
        }

        val handler = PacketHandler(
            authenticator = PinAuthenticator("4812"),
            sessions = SessionRegistry(),
            input = FakeInputDevice(),
            smoother = CursorSmoother(),
            hostName = "TEST-PC",
            screenWidth = 1920,
            screenHeight = 1080,
            sessionStore = spyStore
        )

        val state = ConnectionState()
        handler.handle(
            InputEventPacket(
                type = EventType.AUTH_REQUEST,
                text = PacketCodec.encodeAuthRequest(AuthRequest("Galaxy", "10.0.0.5", "0000"))
            ),
            state
        )
        handler.handle(
            InputEventPacket(
                type = EventType.AUTH_REQUEST,
                text = PacketCodec.encodeAuthRequest(AuthRequest("Galaxy", "10.0.0.5", "4812"))
            ),
            state
        )
        handler.onDisconnect(state)

        assertEquals(
            listOf("auth:Galaxy:false", "auth:Galaxy:true", "open:Galaxy", "close:CONNECTION_LOST"),
            events
        )
    }
}
