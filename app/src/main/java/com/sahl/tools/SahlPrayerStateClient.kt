package com.sahl.tools

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import java.util.Calendar
import java.util.concurrent.Executors

/**
 * Lightweight client for SahlAdhan's shared prayer_state provider
 * (`content://com.sahl.adhan.union/prayer_state`).
 *
 * Silently falls back to standalone defaults (`gentleRemembranceEnabled = true`)
 * whenever SahlAdhan is absent, unreachable, or denies access.
 */
object SahlPrayerStateClient {
    const val AUTHORITY = "com.sahl.adhan.union"
    const val PATH_PRAYER_STATE = "prayer_state"
    const val PREF_GENTLE_REMEMBRANCE = "gentle_remembrance_enabled"

    const val COL_GENTLE_REMEMBRANCE_ENABLED = "gentle_remembrance_enabled"
    const val COL_IS_FRIDAY = "is_friday"
    const val COL_TIME_OF_DAY_PERIOD = "time_of_day_period"

    const val AR_FRIDAY = "اللهم صلِّ وسلّم على نبينا محمد"
    const val AR_DEFAULT = "اللهم إني أسألك علماً نافعاً ورزقاً طيباً وعملاً متقبلاً"
    const val EN_FRIDAY = "O Allah, send peace and blessings upon Prophet Muhammad"
    const val EN_DEFAULT = "O Allah, I ask You for beneficial knowledge, pure provision, and accepted deeds"

    val PRAYER_STATE_URI: Uri by lazy {
        Uri.parse("content://$AUTHORITY/$PATH_PRAYER_STATE")
    }

    private val executor by lazy { Executors.newSingleThreadExecutor() }
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    data class PrayerState(
        val gentleRemembranceEnabled: Boolean = true,
        val isFriday: Boolean = false,
        val timeOfDayPeriod: String = "day",
        val connected: Boolean = false,
    )

    fun standaloneFallback(
        dayOfWeek: Int = Calendar.getInstance().get(Calendar.DAY_OF_WEEK),
        hourOfDay: Int = Calendar.getInstance().get(Calendar.HOUR_OF_DAY),
    ): PrayerState = PrayerState(
        gentleRemembranceEnabled = true,
        isFriday = isLocalFriday(dayOfWeek),
        timeOfDayPeriod = localTimeOfDayPeriod(hourOfDay),
        connected = false,
    )

    fun isLocalFriday(dayOfWeek: Int): Boolean = dayOfWeek == Calendar.FRIDAY

    fun localTimeOfDayPeriod(hourOfDay: Int): String = when (hourOfDay) {
        in 4..11 -> "morning"
        in 12..17 -> "afternoon"
        in 18..20 -> "evening"
        else -> "night"
    }

    fun shouldShowGentleRemembrance(localEnabled: Boolean, state: PrayerState): Boolean =
        localEnabled && state.gentleRemembranceEnabled

    fun resolveRemembranceText(isFriday: Boolean, isArabic: Boolean): String = when {
        isArabic && isFriday -> AR_FRIDAY
        isArabic -> AR_DEFAULT
        isFriday -> EN_FRIDAY
        else -> EN_DEFAULT
    }

    fun parseBooleanValue(raw: Int?, fallback: Boolean): Boolean = when (raw) {
        null -> fallback
        0 -> false
        else -> true
    }

    fun isLocalEnabled(context: Context): Boolean =
        Tools.prefs(context).getBoolean(PREF_GENTLE_REMEMBRANCE, true)

    fun setLocalEnabled(context: Context, enabled: Boolean) {
        Tools.prefs(context).edit().putBoolean(PREF_GENTLE_REMEMBRANCE, enabled).apply()
    }

    fun queryBlocking(context: Context): PrayerState {
        val fallback = standaloneFallback()
        return try {
            val projection = arrayOf(
                COL_GENTLE_REMEMBRANCE_ENABLED,
                COL_IS_FRIDAY,
                COL_TIME_OF_DAY_PERIOD,
            )
            context.contentResolver.query(PRAYER_STATE_URI, projection, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return fallback
                val enabledIdx = cursor.getColumnIndex(COL_GENTLE_REMEMBRANCE_ENABLED)
                val fridayIdx = cursor.getColumnIndex(COL_IS_FRIDAY)
                val periodIdx = cursor.getColumnIndex(COL_TIME_OF_DAY_PERIOD)

                val remoteEnabled = if (enabledIdx >= 0 && !cursor.isNull(enabledIdx)) {
                    parseBooleanValue(cursor.getInt(enabledIdx), fallback.gentleRemembranceEnabled)
                } else {
                    fallback.gentleRemembranceEnabled
                }
                val isFriday = if (fridayIdx >= 0 && !cursor.isNull(fridayIdx)) {
                    parseBooleanValue(cursor.getInt(fridayIdx), fallback.isFriday)
                } else {
                    fallback.isFriday
                }
                val period = if (periodIdx >= 0 && !cursor.isNull(periodIdx)) {
                    cursor.getString(periodIdx)?.takeIf { it.isNotBlank() } ?: fallback.timeOfDayPeriod
                } else {
                    fallback.timeOfDayPeriod
                }

                PrayerState(
                    gentleRemembranceEnabled = remoteEnabled,
                    isFriday = isFriday,
                    timeOfDayPeriod = period,
                    connected = true,
                )
            } ?: fallback
        } catch (_: Throwable) {
            fallback
        }
    }

    fun loadAsync(context: Context, onResult: (PrayerState) -> Unit) {
        val appContext = context.applicationContext
        val actRef = (context as? android.app.Activity)?.let { java.lang.ref.WeakReference(it) }
        executor.execute {
            val state = queryBlocking(appContext)
            mainHandler.post {
                val act = actRef?.get()
                if (actRef != null && (act == null || act.isFinishing || act.isDestroyed)) return@post
                onResult(state)
            }
        }
    }
}
