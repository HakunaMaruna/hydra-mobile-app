package com.haligali.messenger.util

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

/**
 * Synchronous client for the account-security endpoints.
 * All methods must be called from a background thread.
 * Never logs passwords, codes or secrets.
 */
object AccountSecurityApi {

    data class Result(
        @JvmField val ok: Boolean,
        @JvmField val status: Int,
        @JvmField val error: String?,
        @JvmField val json: JSONObject?
    )

    private fun request(
        method: String,
        url: String,
        basicUser: String?,
        basicPass: String?,
        body: JSONObject?
    ): Result {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.requestMethod = method
            conn.connectTimeout = 15000
            conn.readTimeout = 15000
            conn.setRequestProperty("Accept", "application/json")
            if (basicUser != null) {
                val creds = "$basicUser:${basicPass ?: ""}"
                val enc = android.util.Base64.encodeToString(
                    creds.toByteArray(StandardCharsets.UTF_8),
                    android.util.Base64.NO_WRAP
                )
                conn.setRequestProperty("Authorization", "Basic $enc")
            }
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { os ->
                    os.write(body.toString().toByteArray(StandardCharsets.UTF_8))
                }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(StandardCharsets.UTF_8)?.readText() ?: ""
            val json = try {
                if (text.isNotEmpty()) JSONObject(text) else null
            } catch (t: Throwable) {
                null
            }
            Result(code in 200..299, code, json?.optString("error"), json)
        } catch (t: Throwable) {
            Result(false, 0, "network", null)
        } finally {
            try { conn?.disconnect() } catch (t: Throwable) { }
        }
    }

    // ---- panel (authenticated) ----

    @JvmStatic
    fun getSecurity(panelBase: String, username: String, password: String): Result =
        request("GET", "$panelBase/api/me/security", username, password, null)

    @JvmStatic
    fun getEmailReceive(panelBase: String, username: String, password: String): Result =
        request("GET", "$panelBase/api/me/security/email-receive", username, password, null)

    @JvmStatic
    fun setEmailReceive(panelBase: String, username: String, password: String, enabled: Boolean): Result {
        val b = JSONObject()
        b.put("enabled", enabled)
        return request("POST", "$panelBase/api/me/security/email-receive", username, password, b)
    }

    @JvmStatic
    fun changePassword(panelBase: String, username: String, password: String,
                       currentPassword: String, newPassword: String): Result {
        val b = JSONObject()
        b.put("currentPassword", currentPassword)
        b.put("newPassword", newPassword)
        return request("POST", "$panelBase/api/me/security/password/change", username, password, b)
    }

    @JvmStatic
    fun emailSend(panelBase: String, username: String, password: String, email: String): Result {
        val b = JSONObject()
        b.put("email", email)
        return request("POST", "$panelBase/api/me/security/email/send", username, password, b)
    }

    @JvmStatic
    fun emailVerify(panelBase: String, username: String, password: String, code: String): Result {
        val b = JSONObject()
        b.put("code", code)
        return request("POST", "$panelBase/api/me/security/email/verify", username, password, b)
    }

    @JvmStatic
    fun totpSetup(panelBase: String, username: String, password: String): Result =
        request("POST", "$panelBase/api/me/security/totp/setup", username, password, JSONObject())

    @JvmStatic
    fun totpEnable(panelBase: String, username: String, password: String, code: String): Result {
        val b = JSONObject()
        b.put("code", code)
        return request("POST", "$panelBase/api/me/security/totp/enable", username, password, b)
    }

    @JvmStatic
    fun totpDisable(panelBase: String, username: String, password: String,
                    pwd: String, code: String): Result {
        val b = JSONObject()
        b.put("password", pwd)
        b.put("code", code)
        return request("POST", "$panelBase/api/me/security/totp/disable", username, password, b)
    }

    @JvmStatic
    fun backupCodesRegenerate(panelBase: String, username: String, password: String, pwd: String): Result {
        val b = JSONObject()
        b.put("password", pwd)
        return request("POST", "$panelBase/api/me/security/backup-codes/regenerate", username, password, b)
    }

    // ---- public auth ----

    @JvmStatic
    fun loginCheck(publicBase: String, username: String, password: String): Result {
        val b = JSONObject()
        b.put("username", username)
        b.put("password", password)
        return request("POST", "$publicBase/api/auth/login/check", null, null, b)
    }

    @JvmStatic
    fun loginVerify(publicBase: String, username: String, password: String, code: String): Result {
        val b = JSONObject()
        b.put("username", username)
        b.put("password", password)
        b.put("code", code)
        return request("POST", "$publicBase/api/auth/login/verify", null, null, b)
    }

    @JvmStatic
    fun forgotPassword(publicBase: String, identifier: String): Result {
        val b = JSONObject()
        b.put("identifier", identifier)
        return request("POST", "$publicBase/api/auth/password/forgot", null, null, b)
    }

    @JvmStatic
    fun resetPassword(publicBase: String, identifier: String, code: String, newPassword: String): Result {
        val b = JSONObject()
        b.put("identifier", identifier)
        b.put("code", code)
        b.put("newPassword", newPassword)
        return request("POST", "$publicBase/api/auth/password/reset", null, null, b)
    }
}
