package com.remotepad.server.db

/**
 * Абстракція збереження стану сесій та аудиту авторизації.
 * Дозволяє тестувати PacketHandler без дискової БД через NoopSessionStore.
 */
interface SessionStore {
    fun recordSessionOpened(
        sessionToken: String,
        deviceName: String,
        remoteAddress: String,
        pushToken: String?
    )

    fun recordSessionClosed(sessionToken: String, reason: String)

    fun recordAuthAttempt(
        deviceName: String,
        remoteAddress: String,
        isSuccess: Boolean,
        failureReason: String? = null
    )
}

object NoopSessionStore : SessionStore {
    override fun recordSessionOpened(
        sessionToken: String,
        deviceName: String,
        remoteAddress: String,
        pushToken: String?
    ) = Unit

    override fun recordSessionClosed(sessionToken: String, reason: String) = Unit

    override fun recordAuthAttempt(
        deviceName: String,
        remoteAddress: String,
        isSuccess: Boolean,
        failureReason: String?
    ) = Unit
}
