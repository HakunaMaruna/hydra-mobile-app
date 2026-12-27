# Code Audit Report — Hydra Mobile App

**Date:** 2025 (auto-generated)
**Scope:** Full repository audit (Android app, server backend, landing page, CI/CD, documentation)
**Policy:** Report only — no code changes were made during this audit.

---

## 1. Executive Summary

The codebase is a large, feature-rich Android messenger (Hydra) with XMPP/Jabber backend, mini-app system, push notifications, WebRTC calls, and a web landing page. The audit identified **critical silent-failure paths**, **hardcoded secrets in build config**, **missing Firebase client entries**, **broad FileProvider exposure**, and **several missing error-handling paths**. No security vulnerabilities requiring immediate disclosure were found in the reviewed snippets, but the issues below should be addressed before production release.

---

## 2. Critical Issues

### 2.1 Silent return when mini-app not found (`MiniAppRegistry.open()`)

**File:** `app/src/main/java/com/haligali/messenger/miniapp/MiniAppRegistry.kt:97-99`
```kotlin
fun open(context: Context, id: String) {
    val normalized = normalizeId(id)
    val app = byId(normalized) ?: return   // <-- silent return, no user feedback
    ...
}
```

**Impact:** When a user taps "Запустить" (Start) on a mini-app that is not registered in the local catalog (`manifests` is empty or the app is absent), `byId()` returns `null` and the function exits without any toast, log, or error UI. The user sees nothing happen.

**Root cause:** `MiniAppCatalog.fallback()` returns `emptyList()` (line 160), and `MiniAppRegistry.apps` is `emptyList()` (line 64). All mini-apps are loaded from the server catalog. If the catalog fails to load or the app is absent, there is no graceful degradation.

**Fix direction:** Add a Toast + `DiagLog` before returning, and add a `miniapp_not_found` string resource.

### 2.2 DeepSeek mini-app does not exist anywhere in the project

A case-insensitive full-text search for `deepseek` across the entire repository returned **zero matches**. The mini-app catalog (`landing/miniapps/catalog.json`) contains only 7 apps: weather_app, max_web, currency_app, xytor_vps, botfather_app, bridge, vpn_indicator. DeepSeek is not defined in any file, asset, or server config. Tapping "start" on a non-existent mini-app triggers the silent-return bug in §2.1.

---

## 3. High-Severity Issues

### 3.1 Hardcoded debug keystore credentials in build.gradle

**File:** `app/build.gradle:67-72`
```groovy
storeFile debugStore ? file(debugStore) : file('../keystore/haligali-debug.jks')
storePassword debugPass ?: "haligali"
keyAlias debugAlias ?: "haligali"
keyPassword debugKeyPass ?: "haligali"
```

**Impact:** Default keystore password and alias are hardcoded as fallbacks. If the env vars are unset, the build uses a known password. The keystore file path is relative to the repo, suggesting it may be committed.

### 3.2 Missing Firebase client for base applicationId

**File:** `app/google-services.json` (clients at lines 12, 31, 50, 69)
- Clients exist only for `.hydra`, `.alice`, `.bob`, `.hydrabeta` flavors.
- No client entry for the base `com.haligali.messenger` applicationId (`app/build.gradle:39`).
- Base (non-flavored) builds would fail Firebase initialization at runtime.

### 3.3 Broad FileProvider exposure

**File:** `app/src/main/res/xml/file_paths.xml:22`
```xml
<external-path name="downloads" path="Download/hydrachat/" />
```
Exposes the entire `Download/hydrachat/` directory via FileProvider, broader than app-private storage. Any app with the FileProvider URI could read shared downloads.

### 3.4 MiniAppChatActivity missing error feedback

**File:** `app/src/main/java/com/haligali/messenger/ui/MiniAppChatActivity.kt:19-21` (referenced)
When a mini-app is not found, the activity calls `finish()` without showing a Toast. The user gets no feedback.

### 3.5 Empty catch blocks in MiniAppRegistry

**File:** `MiniAppRegistry.kt:175`
```kotlin
try { onUpdated?.invoke() } catch (_: Throwable) {}
```
Silently swallows all exceptions from the catalog update callback, making debugging difficult.

---

## 4. Medium-Severity Issues

### 4.1 ProGuard rules unused in release

**File:** `app/build.gradle:164-165`
```groovy
minifyEnabled false
proguardFiles getDefaultProguardFile('proguard-rules.pro'), 'proguard-rules.pro'
```
Release builds have minification disabled, so ProGuard rules are never applied. Dead code and unused resources are not stripped.

### 4.2 `hydraBeta` versionCode inheritance

**File:** `app/build.gradle:144-154`
`hydraBeta` sets `versionName "1.0.25"` but no `versionCode`, inheriting the default `2`. This may cause version conflicts if the beta and release tracks diverge.

### 4.3 Exported ChatsActivity

**File:** `app/src/main/AndroidManifest.xml:53`
`ChatsActivity` is `exported="true"`, exposing it to other apps. Deep-link handling should verify the caller.

### 4.4 Typo in app-link filter path

**File:** `app/src/main/AndroidManifest.xml:78, 92`
```xml
.*_wiget
```
Typo (`wiget` instead of `widget`). This path will never match a valid deep link.

### 4.5 Empty oauth_client arrays in google-services.json

**File:** `app/google-services.json:15, 34, 53, 72`
All `oauth_client` arrays are empty. OAuth-based sign-in (e.g., Google Sign-In) will not work without client IDs.

### 4.6 Broad `external-path` in FileProvider

Already noted in §3.3. Additionally, `file_paths.xml` may expose other directories beyond `Download/hydrachat/`.

### 4.7 No foreground service media playback permission

**File:** `app/src/main/AndroidManifest.xml`
Only `FOREGROUND_SERVICE_DATA_SYNC` is declared. WebRTC audio/video calls may require `FOREGROUND_SERVICE_MEDIA_PLAYBACK` on Android 14+.

---

## 5. Low-Severity / Code Quality Issues

### 5.1 Large single strings.xml

`app/src/main/res/values/strings.xml` is a very large single file. No duplicate keys detected, but maintainability suffers.

### 5.2 Lint checks downgraded

**File:** `app/lint.xml:8-12`
`MissingTranslation` and `ExtraTranslation` are downgraded to warnings, allowing incomplete localization to ship.

### 5.3 Broad ProGuard keep rules

**File:** `app/proguard-rules.pro:1-7`
Only `-dontwarn` and a single broad `-keep com.haligali.messenger.**` rule. No app-specific keep rules for serialization, reflection, or JNI.

### 5.4 No TODO/FIXME markers

No TODO or FIXME comments found in the reviewed files. This is unusual for a project of this size and may indicate that known issues are not tracked in code.

### 5.5 ProtoBuf dependency exclusion

**File:** `app/build.gradle:311-314`
Global exclusion of `com.google.protobuf` while shipping `protobuf-java-3.10.0.jar`. Relies on the pinned jar for libsignal/OMEMO. Fragile if the jar is updated.

---

## 6. Server Backend Issues

### 6.1 Catalog endpoint mismatch

The Android app fetches the mini-app catalog from `https://hydrachat.online/api/v1/catalog?type=miniapp&limit=100` (`MiniAppCatalog.kt:13`). The landing page serves `landing/miniapps/catalog.json`. These may not be the same endpoint. If the server's API returns a different schema, parsing in `MiniAppCatalog.parse()` (line 38-99) may fail silently.

### 6.2 No server-side validation of mini-app IDs

Mini-app IDs from the catalog are used directly as keys in `MiniAppRegistry`. No validation or sanitization is performed before lookup.

---

## 7. Landing Page Issues

### 7.1 Missing DeepSeek entry

As noted in §2.2, DeepSeek is not present in `landing/miniapps/catalog.json`. If the user expects it, it must be added to the catalog and deployed.

### 7.2 Caddyfile routing

**File:** `landing/Caddyfile:10`
```caddy
@link path /c/* /join/* /chat/* /u/* /b/* /share
```
Deep-link routing covers `/b/*` (bots) but no `/app/*` route is explicitly listed for mini-apps. Mini-apps may be loaded via direct URL instead.

---

## 8. CI/CD Issues

### 8.1 Workflow files present but not reviewed in detail

The following workflows exist: `build-apk.yml`, `pr-gate.yml`, `release-hydra.yml`, `server-admin.yml`, `deploy-server-admin.yml`, `build-server-modules.yml`, `add-wallpapers.yml`. No syntax errors were detected in the reviewed subset.

---

## 9. Recommendations

1. **Fix the silent return in `MiniAppRegistry.open()`** — add user feedback (Toast + log) when `byId()` returns `null`.
2. **Add DeepSeek to the catalog** if it is intended to be supported, or remove references to it from user-facing UI.
3. **Remove hardcoded keystore credentials** from `app/build.gradle` and use environment variables exclusively.
4. **Add a Firebase client entry** for the base `com.haligali.messenger` applicationId in `google-services.json`.
5. **Narrow FileProvider paths** to app-private directories only.
6. **Fix the `_wiget` typo** in `AndroidManifest.xml` app-link filters.
7. **Add `FOREGROUND_SERVICE_MEDIA_PLAYBACK` permission** for Android 14+ compatibility.
8. **Enable ProGuard/R8** in release builds and add app-specific keep rules.
9. **Track known issues** with TODO/FIXME markers in code.

---

*End of report. No code was modified during this audit.*
