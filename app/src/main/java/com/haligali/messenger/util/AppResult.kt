package com.haligali.messenger.util

/**
 * Small result wrapper for new Kotlin code (P1-02).
 *
 * Uses existing [AppException] (Java) so we don't duplicate error types.
 * kotlin.Result is avoided (awkward JVM semantics for general API return types).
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
        @JvmStatic
        fun <T> ok(value: T): AppResult<T> = Ok(value)

        @JvmStatic
        fun err(error: AppException): AppResult<Nothing> = Err(error)

        @JvmStatic
        @JvmOverloads
        fun err(
            message: String,
            cause: Throwable? = null,
            code: AppException.Code = AppException.Code.UNKNOWN
        ): AppResult<Nothing> = Err(AppException(code, message, cause))
    }
}
