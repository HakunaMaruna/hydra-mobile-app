package com.haligali.messenger.util;

import androidx.annotation.Nullable;

/**
 * Unified application exception with error codes.
 * Replaces scattered {@code catch (Throwable ignored)} blocks with explicit,
 * categorized error handling across the codebase (section 2.3.4).
 */
public class AppException extends Exception {

    public enum Code {
        NETWORK,      // connectivity failure
        SERVER,       // server returned error status
        PARSE,        // JSON/XML parsing failure
        AUTH,         // authentication/authorisation failure
        FORBIDDEN,    // resource exists but access denied
        NOT_FOUND,    // resource does not exist (404)
        TIMEOUT,      // connect/read timeout
        STORAGE,      // Room/SharedPreferences/file failure
        XMPP,         // XMPP/Smack protocol or connection-layer failure
        OMEMO,        // OMEMO/encryption failure
        VALIDATION,   // input/data validation failure
        PERMISSION,   // missing permission / not allowed
        UNKNOWN       // unexpected
    }

    private final Code code;

    public AppException(Code code, String message) {
        super(message);
        this.code = code;
    }

    public AppException(Code code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    @Nullable public Code getCode() {
        return code;
    }

    @Override
    public String toString() {
        return "AppException{" + code + ": " + getMessage() + "}";
    }
}
