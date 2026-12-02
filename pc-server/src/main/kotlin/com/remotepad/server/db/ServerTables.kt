package com.remotepad.server.db

import org.jetbrains.exposed.sql.ReferenceOption
import org.jetbrains.exposed.sql.Table

/**
 * Налаштування серверного вузла ПК (порт, ліміт сесій, параметри згладжування курсора).
 */
object HostSettingsTable : Table("host_settings") {
    val id = integer("id")
    val hostName = varchar("host_name", 128)
    val port = integer("port")
    val maxSessions = integer("max_sessions")
    val cursorAlpha = float("cursor_alpha")
    val cursorSensitivity = float("cursor_sensitivity")
    val updatedAt = long("updated_at")

    override val primaryKey = PrimaryKey(id)
}

/**
 * Зареєстровані мобільні пристрої, що підключалися до сервера.
 */
object TrustedDevicesTable : Table("trusted_devices") {
    val id = long("id").autoIncrement()
    val deviceName = varchar("device_name", 128)
    val pushToken = varchar("push_token", 512).nullable()
    val firstSeenAt = long("first_seen_at")
    val lastSeenAt = long("last_seen_at")
    val isBlocked = bool("is_blocked").default(false)

    override val primaryKey = PrimaryKey(id)

    init {
        uniqueIndex("uq_trusted_devices_name", deviceName)
        index("idx_trusted_devices_last_seen", isUnique = false, lastSeenAt)
    }
}

/**
 * Журнал WebSocket-сесій пристроїв із зовнішнім ключем на trusted_devices.
 */
object DeviceSessionsTable : Table("device_sessions") {
    val sessionToken = varchar("session_token", 64)
    val deviceId = long("device_id").references(
        TrustedDevicesTable.id,
        onDelete = ReferenceOption.CASCADE
    )
    val remoteAddress = varchar("remote_address", 64)
    val authTime = long("auth_time")
    val closedAt = long("closed_at").nullable()
    val isActive = bool("is_active").default(true)
    val disconnectReason = varchar("disconnect_reason", 64).nullable()

    override val primaryKey = PrimaryKey(sessionToken)

    init {
        index("idx_device_sessions_device_id", isUnique = false, deviceId)
        index("idx_device_sessions_active_time", isUnique = false, isActive, authTime)
    }
}

/**
 * Аудит-журнал спроб авторизації (успішних та відхилених) для контролю безпеки.
 */
object AuthAuditLogTable : Table("auth_audit_log") {
    val id = long("id").autoIncrement()
    val deviceName = varchar("device_name", 128)
    val remoteAddress = varchar("remote_address", 64)
    val isSuccess = bool("is_success")
    val failureReason = varchar("failure_reason", 256).nullable()
    val createdAt = long("created_at")

    override val primaryKey = PrimaryKey(id)

    init {
        index("idx_auth_audit_created", isUnique = false, createdAt)
        index("idx_auth_audit_device_success", isUnique = false, deviceName, isSuccess)
    }
}
