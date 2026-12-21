package com.haligali.messenger.util

/**
 * Typed error code for new Kotlin code (P1-02).
 * Keep codes stable; UI/logging can map them to messages.
 */
enum class AppErrorCode {
    UNKNOWN,
    NETWORK,
    AUTH,
    TIMEOUT,
    XMPP,
    OMEMO,
    STORAGE,
    VALIDATION,
    PERMISSION,
    NOT_FOUND
}

/**
 * App-level exception with a stable code.
 * Prefer returning [AppResult.Err] over throwing in new code.
 */
class AppException(
    val code: AppErrorCode = AppErrorCode.UNKNOWN,
    override val message: String,
    override val cause: Throwable? = null
) : Exception(message, cause)
