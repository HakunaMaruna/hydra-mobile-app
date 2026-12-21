package com.haligali.messenger.util;

import androidx.annotation.NonNull;

import androidx.annotation.Nullable;

/**
 * Simple result type to replace scattered null-checks and swallowed exceptions.
 * Use {@link #success(Object)} or {@link #failure(AppException)}.
 * <p>
 * Example:
 * <pre>
 *   Result&lt;JSONObject&gt; result = fetchBotMetadata(name);
 *   if (result.isSuccess()) { ... result.getData() ... }
 *   else { handleError(result.getError()) }
 * </pre>
 * (section 2.3.1)
 */
public final class Result<T> {

    private final T data;
    private final AppException error;

    private Result(T data, AppException error) {
        this.data = data;
        this.error = error;
    }

    @NonNull public static <T> Result<T> success(@NonNull T data) {
        return new Result<>(data, null);
    }

    @NonNull public static <T> Result<T> failure(@NonNull AppException error) {
        return new Result<>(null, error);
    }

    public boolean isSuccess() {
        return error == null;
    }

    public boolean isFailure() {
        return error != null;
    }

    @Nullable
    public T getData() {
        return data;
    }

    @Nullable
    public AppException getError() {
        return error;
    }

    /**
     * If this result is a failure, return the provided fallback value instead.
     */
    @NonNull public T orElse(@NonNull T fallback) {
        return isSuccess() ? data : fallback;
    }

    /**
     * If this result is a failure, throw the stored exception.
     */
    @NonNull public T orThrow() throws AppException {
        if (error != null) throw error;
        return data;
    }
}
