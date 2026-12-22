package com.sahl.tools

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException

/**
 * Sahl Tools in-app updater checking GitHub Releases (AliSherif1309/SahlTools).
 * Uses numeric semantic version comparison and a zero-rate-limit fallback via the
 * releases/latest redirect URL when the GitHub API is rate-limited.
 * Opens the APK link in the browser to avoid REQUEST_INSTALL_PACKAGES (Play Protect hygiene).
 */
object Updater {
    internal const val REPO = "AliSherif1309/SahlTools"
    internal const val API_LATEST_URL = "https://api.github.com/repos/$REPO/releases/latest"
    internal const val WEB_LATEST_URL = "https://github.com/$REPO/releases/latest"

    data class Release(val code: Int, val name: String, val apkUrl: String, val notes: String)

    sealed class CheckResult {
        data class UpdateAvailable(val release: Release) : CheckResult()
        data class UpToDate(val currentVersion: String) : CheckResult()
        data class Failed(val reason: String, val statusCode: Int? = null) : CheckResult()
    }

    internal data class HttpResponse(
        val code: Int,
        val body: String = "",
        val location: String? = null,
        val finalUrl: String? = null
    )

    private fun ar(c: Context) = c.resources.configuration.locales[0].language == "ar"
    fun tr(c: Context, en: String, arText: String) = if (ar(c)) arText else en

    internal fun parseVersionSegments(raw: String): List<Int>? {
        val cleaned = raw.trim()
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore('-')
            .substringBefore('+')
            .trim()
        if (cleaned.isEmpty()) return null
        val parts = cleaned.split('.')
        val segments = ArrayList<Int>(parts.size)
        for (p in parts) {
            if (p.isEmpty() || !p.all { it in '0'..'9' }) return null
            segments.add(p.toIntOrNull() ?: return null)
        }
        return segments
    }

    internal fun compareVersionsOrNull(a: String, b: String): Int? {
        val segA = parseVersionSegments(a) ?: return null
        val segB = parseVersionSegments(b) ?: return null
        val maxLen = maxOf(segA.size, segB.size)
        for (i in 0 until maxLen) {
            val va = segA.getOrElse(i) { 0 }
            val vb = segB.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }

    internal fun isNewerVersion(remoteTag: String, currentVersion: String): Boolean {
        val cmp = compareVersionsOrNull(remoteTag, currentVersion) ?: return false
        return cmp > 0
    }

    internal fun versionToCode(tag: String): Int {
        val segs = parseVersionSegments(tag) ?: return 0
        return segs.fold(0) { acc, s -> acc * 100 + s.coerceIn(0, 99) }
    }

    internal fun parseTagFromReleaseUrl(url: String): String? {
        val marker = "/releases/tag/"
        val idx = url.indexOf(marker)
        if (idx < 0) return null
        val raw = url.substring(idx + marker.length)
            .substringBefore('?')
            .substringBefore('#')
            .substringBefore('/')
            .trim()
        return raw.ifEmpty { null }
    }

    internal fun buildDirectApkUrl(tag: String): String =
        "https://github.com/$REPO/releases/download/$tag/SahlTools-$tag.apk"

    private fun describeException(e: Exception): String = when (e) {
        is SocketTimeoutException -> "Timeout"
        is UnknownHostException -> "No connection"
        else -> e.message?.takeIf { it.isNotBlank() }?.take(60) ?: e.javaClass.simpleName
    }

    private fun httpGet(url: String, accept: String?, followRedirects: Boolean, userAgent: String): HttpResponse {
        val con = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 8000
            instanceFollowRedirects = followRedirects
            setRequestProperty("User-Agent", userAgent)
            if (accept != null) setRequestProperty("Accept", accept)
        }
        return try {
            val code = con.responseCode
            val location = con.getHeaderField("Location")
            val body = if (code in 200..299 && accept != null) {
                con.inputStream?.bufferedReader()?.use { it.readText() }.orEmpty()
            } else {
                ""
            }
            HttpResponse(
                code = code,
                body = body,
                location = location,
                finalUrl = con.url?.toString()
            )
        } finally {
            con.disconnect()
        }
    }

    internal data class ParsedLatestRelease(
        val tagName: String,
        val apkUrl: String,
        val notesFirstLine: String
    )

    private fun decodeJsonString(raw: String): String {
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '\\' && i + 1 < raw.length) {
                when (val esc = raw[i + 1]) {
                    '"' -> sb.append('"')
                    '\\' -> sb.append('\\')
                    '/' -> sb.append('/')
                    'b' -> sb.append('\b')
                    'f' -> sb.append('\u000C')
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    'u' -> {
                        if (i + 5 < raw.length) {
                            val hex = raw.substring(i + 2, i + 6)
                            hex.toIntOrNull(16)?.let { sb.append(it.toChar()) }
                            i += 4
                        }
                    }
                    else -> sb.append(esc)
                }
                i += 2
            } else {
                sb.append(ch)
                i++
            }
        }
        return sb.toString()
    }

    private fun extractJsonStringField(obj: String, key: String): String? {
        val rx = Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
        val m = rx.find(obj) ?: return null
        return decodeJsonString(m.groupValues[1])
    }

    internal fun parseLatestReleaseJson(json: String): ParsedLatestRelease? {
        val trimmed = json.trim()
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return null
        val tag = extractJsonStringField(trimmed, "tag_name")?.trim().orEmpty()
        if (tag.isEmpty() || parseVersionSegments(tag) == null) return null

        var apkUrl = ""
        val assetsKeyIdx = trimmed.indexOf("\"assets\"")
        if (assetsKeyIdx >= 0) {
            val arrStart = trimmed.indexOf('[', assetsKeyIdx)
            if (arrStart >= 0) {
                var depth = 0
                var inStr = false
                var esc = false
                var objStart = -1
                for (i in arrStart until trimmed.length) {
                    val ch = trimmed[i]
                    if (inStr) {
                        if (esc) esc = false
                        else if (ch == '\\') esc = true
                        else if (ch == '"') inStr = false
                        continue
                    }
                    when (ch) {
                        '"' -> inStr = true
                        '{' -> {
                            if (depth == 1) objStart = i
                            depth++
                        }
                        '}' -> {
                            depth--
                            if (depth == 1 && objStart >= 0) {
                                val assetObj = trimmed.substring(objStart, i + 1)
                                val name = extractJsonStringField(assetObj, "name").orEmpty()
                                val url = extractJsonStringField(assetObj, "browser_download_url").orEmpty()
                                if (name.endsWith(".apk") && url.isNotEmpty()) {
                                    apkUrl = url
                                    if (!name.contains("debug", ignoreCase = true)) break
                                }
                                objStart = -1
                            }
                        }
                        '[' -> depth++
                        ']' -> {
                            depth--
                            if (depth == 0) break
                        }
                    }
                }
            }
        }
        if (apkUrl.isEmpty()) apkUrl = buildDirectApkUrl(tag)

        val body = extractJsonStringField(trimmed, "body").orEmpty()
        val firstLine = body.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        return ParsedLatestRelease(tagName = tag, apkUrl = apkUrl, notesFirstLine = firstLine)
    }

    /** Blocking — call off the main thread. Never swallows HTTP/network errors as UpToDate. */
    internal fun checkForUpdate(
        currentVersion: String = BuildConfig.VERSION_NAME,
        apiRequest: () -> HttpResponse = {
            httpGet(
                url = API_LATEST_URL,
                accept = "application/vnd.github+json",
                followRedirects = true,
                userAgent = "SahlTools/$currentVersion"
            )
        },
        webLatestRequest: () -> HttpResponse = {
            httpGet(
                url = WEB_LATEST_URL,
                accept = null,
                followRedirects = false,
                userAgent = "SahlTools/$currentVersion"
            )
        }
    ): CheckResult {
        var failureReason: String? = null
        var failureStatus: Int? = null

        try {
            val resp = apiRequest()
            if (resp.code == 200) {
                val parsed = parseLatestReleaseJson(resp.body)
                if (parsed != null) {
                    return if (isNewerVersion(parsed.tagName, currentVersion)) {
                        CheckResult.UpdateAvailable(
                            Release(
                                code = versionToCode(parsed.tagName),
                                name = parsed.tagName,
                                apkUrl = parsed.apkUrl,
                                notes = parsed.notesFirstLine
                            )
                        )
                    } else {
                        CheckResult.UpToDate(currentVersion)
                    }
                } else {
                    failureReason = "Invalid response"
                    failureStatus = 200
                }
            } else {
                failureReason = "HTTP ${resp.code}"
                failureStatus = resp.code
            }
        } catch (e: Exception) {
            failureReason = describeException(e)
            failureStatus = null
        }

        // Zero-rate-limit fallback via github.com/<repo>/releases/latest redirect Location.
        return try {
            val webResp = webLatestRequest()
            val candidateUrl = when {
                webResp.code in 300..399 -> webResp.location
                webResp.code == 200 -> webResp.finalUrl
                else -> null
            }
            val tag = candidateUrl?.let(::parseTagFromReleaseUrl)
            if (tag != null && parseVersionSegments(tag) != null) {
                if (isNewerVersion(tag, currentVersion)) {
                    CheckResult.UpdateAvailable(
                        Release(
                            code = versionToCode(tag),
                            name = tag,
                            apkUrl = buildDirectApkUrl(tag),
                            notes = ""
                        )
                    )
                } else {
                    CheckResult.UpToDate(currentVersion)
                }
            } else {
                val reason = failureReason ?: "HTTP ${webResp.code}"
                val status = failureStatus ?: webResp.code
                CheckResult.Failed(reason, status)
            }
        } catch (e: Exception) {
            CheckResult.Failed(failureReason ?: describeException(e), failureStatus)
        }
    }

    /** Blocking — call off the main thread. Returns a release only if it is newer. */
    fun fetchNewer(): Release? = (checkForUpdate() as? CheckResult.UpdateAvailable)?.release

    /** Opens the APK link in the browser, which downloads it; tap the download to install. */
    fun downloadAndInstall(ctx: Context, r: Release) {
        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(r.apkUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun availableText(c: Context, r: Release) = tr(c, "New version available: ${r.name}", "إصدار جديد متاح: ${r.name}")
    fun upToDateText(c: Context) = tr(c, "You have the latest version (v${BuildConfig.VERSION_NAME})", "لديك آخر إصدار (v${BuildConfig.VERSION_NAME})")
    fun failedText(c: Context, reason: String) = tr(c, "Could not check for updates ($reason)", "تعذّر التحقق من التحديثات ($reason)")
    fun checkingText(c: Context) = tr(c, "Checking…", "جارٍ التحقق…")
    fun checkText(c: Context) = tr(c, "Check for updates", "التحقق من التحديثات")
    fun updateNowText(c: Context) = tr(c, "Update now", "حدّث الآن")
    fun downloadingText(c: Context) = tr(
        c,
        "Downloading in your browser — tap the download when it finishes to install",
        "جارٍ التنزيل في المتصفح — اضغط على الملف بعد انتهاء التنزيل لتثبيته"
    )

    /** Sets a battery-friendly daily alarm (inexact) that checks for updates in the background. */
    fun scheduleDaily(c: Context) {
        runCatching {
            val i = Intent(c, UpdateCheckReceiver::class.java)
            if (PendingIntent.getBroadcast(c, 4501, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE) != null) return@runCatching
            val pi = PendingIntent.getBroadcast(c, 4501, i, PendingIntent.FLAG_IMMUTABLE)
            c.getSystemService(AlarmManager::class.java)?.setInexactRepeating(
                AlarmManager.RTC,
                System.currentTimeMillis() + AlarmManager.INTERVAL_HOUR * 3,
                AlarmManager.INTERVAL_DAY,
                pi
            )
        }
    }

    /** Once a day from the background: post a notification if an update exists (once per version). */
    fun dailyCheck(ctx: Context) {
        val p = ctx.getSharedPreferences("sahl_updates", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - p.getLong("lastUpdateCheck", 0) < 20 * 3600_000L) return
        p.edit().putLong("lastUpdateCheck", now).apply()
        val r = fetchNewer() ?: return
        if (p.getInt("notifiedCode", 0) == r.code) return
        p.edit().putInt("notifiedCode", r.code).apply()
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("updates", checkText(ctx), NotificationManager.IMPORTANCE_DEFAULT))
        val launch = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName) ?: return
        val open = PendingIntent.getActivity(ctx, 5, launch, PendingIntent.FLAG_IMMUTABLE)
        try {
            nm.notify(
                500,
                SahlNotif.apply(ctx, Notification.Builder(ctx, "updates"))
                    .setContentTitle(availableText(ctx, r))
                    .setContentText(r.notes.ifBlank { updateNowText(ctx) })
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .build()
            )
        } catch (_: SecurityException) {
        }
    }
}

/** Fired by the daily alarm; checks GitHub off the main thread. */
class UpdateCheckReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val done = goAsync()
        Thread {
            try {
                Updater.dailyCheck(c.applicationContext)
            } finally {
                done.finish()
            }
        }.start()
    }
}
