package com.sahl.tools

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Single exported receiver dedicated exclusively to Android system boot/upgrade/time broadcasts.
 * Keeps all internal alarm and notification-action receivers (WifiShieldPromptReceiver, FocusAlarm,
 * DigestAlarmReceiver, ThreatFeedReceiver, NoteReminderReceiver) strictly android:exported="false".
 */
class SahlBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val app = context.applicationContext
        when (action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            -> {
                runCatching { WifiShieldPromptReceiver.syncCallback(app) }
                runCatching {
                    if (Focus.running(app) != 0L) {
                        Focus.notify(app)
                        Focus.schedule(app)
                    }
                }
                runCatching { DigestScheduler.scheduleNext(app) }
                runCatching { DigestScheduler.scheduleQuietNightFlush(app) }
                runCatching { ThreatFeedSync.ensureScheduled(app) }
                runCatching { NoteReminders.rescheduleAll(app) }
                runCatching { Updater.scheduleDaily(app) }
            }

            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            -> {
                runCatching { DigestScheduler.scheduleNext(app) }
                runCatching { DigestScheduler.scheduleQuietNightFlush(app) }
                runCatching { NoteReminders.rescheduleAll(app) }
            }
        }
    }
}
