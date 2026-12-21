package com.haligali.messenger.util

/**
 * Small result wrapper for new Kotlin code (P1-02).
 *
 * Why not kotlin.Result:
 * - kotlin.Result has special JVM semantics and is awkward as a general API return type.
 * - We want explicit typed failures (AppException) for XMPP/network/storage flows.
 */
sealed class AppResult<out T> {
    data class Ok<T>(val value: T) : AppResult<T>()
    data class Err(val error: AppException) : AppResult<Nothing>()

    val isOk: Boolean get() = this is Ok
    val isErr: Boolean get() = this is Err

    inline fun <R> map(transform: (T) -> R): AppResult<R> = when (this) {
        is Ok -> Ok(transform(value))
        is Err -> this
    }

    inline fun onOk(block: (T) -> Unit): AppResult<T> {
        if (this is Ok) block(value)
        return this
    }

    inline fun onErr(block: (AppException) -> Unit): AppResult<T> {
        if (this is Err) block(error)
        return this
    }

    companion object {
        fun <T> ok(value: T): AppResult<T> = Ok(value)
        fun err(error: AppException): AppResult<Nothing> = Err(error)
        fun err(message: String, cause: Throwable? = null, code: AppErrorCode = AppErrorCode.UNKNOWN): AppResult<Nothing> =
            Err(AppException(code = code, message = message, cause = cause))
    }
}
