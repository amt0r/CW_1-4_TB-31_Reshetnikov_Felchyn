package com.remotepad.server.db

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.TransactionManager
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update
import java.io.File
import java.sql.Connection

data class HostSettings(
    val hostName: String,
    val port: Int,
    val maxSessions: Int = 3,
    val cursorAlpha: Float = 0.35f,
    val cursorSensitivity: Float = 1.35f
)

data class TrustedDeviceRecord(
    val id: Long,
    val deviceName: String,
    val pushToken: String?,
    val firstSeenAt: Long,
    val lastSeenAt: Long,
    val isBlocked: Boolean
)

data class DeviceSessionRecord(
    val sessionToken: String,
    val deviceId: Long,
    val remoteAddress: String,
    val authTime: Long,
    val closedAt: Long?,
    val isActive: Boolean,
    val disconnectReason: String?
)

/**
 * Локальне сховище сервера на базі SQLite + Exposed ORM.
 * Операції запису під час обробки пакетів делегуються в Dispatchers.IO,
 * щоб не блокувати неблокуючий конвеєр емуляції миші та клавіатури.
 */
class ServerDatabase private constructor(
    private val db: Database,
    private val ioScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) : SessionStore, AutoCloseable {

    init {
        transaction(db) {
            SchemaUtils.create(
                HostSettingsTable,
                TrustedDevicesTable,
                DeviceSessionsTable,
                AuthAuditLogTable
            )
        }
    }

    fun loadOrCreateSettings(defaults: HostSettings): HostSettings = transaction(db) {
        val existing = HostSettingsTable.selectAll()
            .where { HostSettingsTable.id eq 1 }
            .singleOrNull()
        if (existing != null) {
            HostSettings(
                hostName = existing[HostSettingsTable.hostName],
                port = existing[HostSettingsTable.port],
                maxSessions = existing[HostSettingsTable.maxSessions],
                cursorAlpha = existing[HostSettingsTable.cursorAlpha],
                cursorSensitivity = existing[HostSettingsTable.cursorSensitivity]
            )
        } else {
            HostSettingsTable.insert {
                it[id] = 1
                it[hostName] = defaults.hostName
                it[port] = defaults.port
                it[maxSessions] = defaults.maxSessions
                it[cursorAlpha] = defaults.cursorAlpha
                it[cursorSensitivity] = defaults.cursorSensitivity
                it[updatedAt] = System.currentTimeMillis()
            }
            defaults
        }
    }

    fun updateSettings(settings: HostSettings) {
        transaction(db) {
            HostSettingsTable.update({ HostSettingsTable.id eq 1 }) {
                it[hostName] = settings.hostName
                it[port] = settings.port
                it[maxSessions] = settings.maxSessions
                it[cursorAlpha] = settings.cursorAlpha
                it[cursorSensitivity] = settings.cursorSensitivity
                it[updatedAt] = System.currentTimeMillis()
            }
        }
    }

    fun upsertDevice(deviceName: String, pushToken: String?, now: Long = System.currentTimeMillis()): Long =
        transaction(db) {
            val existing = TrustedDevicesTable.selectAll()
                .where { TrustedDevicesTable.deviceName eq deviceName }
                .singleOrNull()
            if (existing != null) {
                val deviceId = existing[TrustedDevicesTable.id]
                TrustedDevicesTable.update({ TrustedDevicesTable.id eq deviceId }) {
                    it[lastSeenAt] = now
                    if (pushToken != null) it[TrustedDevicesTable.pushToken] = pushToken
                }
                deviceId
            } else {
                TrustedDevicesTable.insert {
                    it[TrustedDevicesTable.deviceName] = deviceName
                    it[TrustedDevicesTable.pushToken] = pushToken
                    it[firstSeenAt] = now
                    it[lastSeenAt] = now
                    it[isBlocked] = false
                }[TrustedDevicesTable.id]
            }
        }

    fun getDeviceByName(deviceName: String): TrustedDeviceRecord? = transaction(db) {
        TrustedDevicesTable.selectAll()
            .where { TrustedDevicesTable.deviceName eq deviceName }
            .singleOrNull()
            ?.let {
                TrustedDeviceRecord(
                    id = it[TrustedDevicesTable.id],
                    deviceName = it[TrustedDevicesTable.deviceName],
                    pushToken = it[TrustedDevicesTable.pushToken],
                    firstSeenAt = it[TrustedDevicesTable.firstSeenAt],
                    lastSeenAt = it[TrustedDevicesTable.lastSeenAt],
                    isBlocked = it[TrustedDevicesTable.isBlocked]
                )
            }
    }

    fun deleteDevice(deviceName: String): Int = transaction(db) {
        TrustedDevicesTable.deleteWhere { TrustedDevicesTable.deviceName eq deviceName }
    }

    fun openSessionSync(
        sessionToken: String,
        deviceName: String,
        remoteAddress: String,
        pushToken: String?,
        now: Long = System.currentTimeMillis()
    ) {
        val deviceId = upsertDevice(deviceName, pushToken, now)
        transaction(db) {
            DeviceSessionsTable.insert {
                it[DeviceSessionsTable.sessionToken] = sessionToken
                it[DeviceSessionsTable.deviceId] = deviceId
                it[DeviceSessionsTable.remoteAddress] = remoteAddress
                it[authTime] = now
                it[closedAt] = null
                it[isActive] = true
                it[disconnectReason] = null
            }
        }
    }

    fun closeSessionSync(
        sessionToken: String,
        reason: String,
        now: Long = System.currentTimeMillis()
    ) {
        transaction(db) {
            DeviceSessionsTable.update({ DeviceSessionsTable.sessionToken eq sessionToken }) {
                it[isActive] = false
                it[closedAt] = now
                it[disconnectReason] = reason
            }
        }
    }

    fun closeAllActiveSessions(reason: String, now: Long = System.currentTimeMillis()) {
        transaction(db) {
            DeviceSessionsTable.update({ DeviceSessionsTable.isActive eq true }) {
                it[isActive] = false
                it[closedAt] = now
                it[disconnectReason] = reason
            }
        }
    }

    fun activeSessions(): List<DeviceSessionRecord> = transaction(db) {
        DeviceSessionsTable.selectAll()
            .where { DeviceSessionsTable.isActive eq true }
            .map {
                DeviceSessionRecord(
                    sessionToken = it[DeviceSessionsTable.sessionToken],
                    deviceId = it[DeviceSessionsTable.deviceId],
                    remoteAddress = it[DeviceSessionsTable.remoteAddress],
                    authTime = it[DeviceSessionsTable.authTime],
                    closedAt = it[DeviceSessionsTable.closedAt],
                    isActive = it[DeviceSessionsTable.isActive],
                    disconnectReason = it[DeviceSessionsTable.disconnectReason]
                )
            }
    }

    fun sessionsForDevice(deviceId: Long): List<DeviceSessionRecord> = transaction(db) {
        DeviceSessionsTable.selectAll()
            .where { DeviceSessionsTable.deviceId eq deviceId }
            .map {
                DeviceSessionRecord(
                    sessionToken = it[DeviceSessionsTable.sessionToken],
                    deviceId = it[DeviceSessionsTable.deviceId],
                    remoteAddress = it[DeviceSessionsTable.remoteAddress],
                    authTime = it[DeviceSessionsTable.authTime],
                    closedAt = it[DeviceSessionsTable.closedAt],
                    isActive = it[DeviceSessionsTable.isActive],
                    disconnectReason = it[DeviceSessionsTable.disconnectReason]
                )
            }
    }

    fun recordAuthAttemptSync(
        deviceName: String,
        remoteAddress: String,
        isSuccess: Boolean,
        failureReason: String? = null,
        now: Long = System.currentTimeMillis()
    ) {
        transaction(db) {
            AuthAuditLogTable.insert {
                it[AuthAuditLogTable.deviceName] = deviceName
                it[AuthAuditLogTable.remoteAddress] = remoteAddress
                it[AuthAuditLogTable.isSuccess] = isSuccess
                it[AuthAuditLogTable.failureReason] = failureReason
                it[createdAt] = now
            }
        }
    }

    fun auditLogCount(): Long = transaction(db) {
        AuthAuditLogTable.selectAll().count()
    }

    fun indexNames(tableName: String): List<String> = transaction(db) {
        val names = mutableListOf<String>()
        exec("PRAGMA index_list($tableName);") { rs ->
            while (rs.next()) {
                names += rs.getString("name")
            }
        }
        names
    }

    override fun recordSessionOpened(
        sessionToken: String,
        deviceName: String,
        remoteAddress: String,
        pushToken: String?
    ) {
        ioScope.launch {
            runCatching { openSessionSync(sessionToken, deviceName, remoteAddress, pushToken) }
        }
    }

    override fun recordSessionClosed(sessionToken: String, reason: String) {
        ioScope.launch {
            runCatching { closeSessionSync(sessionToken, reason) }
        }
    }

    override fun recordAuthAttempt(
        deviceName: String,
        remoteAddress: String,
        isSuccess: Boolean,
        failureReason: String?
    ) {
        ioScope.launch {
            runCatching { recordAuthAttemptSync(deviceName, remoteAddress, isSuccess, failureReason) }
        }
    }

    override fun close() {
        ioScope.cancel()
        TransactionManager.closeAndUnregister(db)
    }

    companion object {
        fun open(dbFile: File): ServerDatabase {
            dbFile.parentFile?.mkdirs()
            val database = Database.connect(
                url = "jdbc:sqlite:${dbFile.absolutePath}",
                driver = "org.sqlite.JDBC",
                setupConnection = { conn: Connection ->
                    conn.createStatement().use { stmt ->
                        stmt.execute("PRAGMA foreign_keys = ON;")
                        stmt.execute("PRAGMA journal_mode = WAL;")
                    }
                }
            )
            return ServerDatabase(database)
        }

        fun defaultFile(): File {
            val home = System.getProperty("user.home") ?: "."
            return File(File(home, ".remotepad"), "remotepad-server.db")
        }
    }
}
