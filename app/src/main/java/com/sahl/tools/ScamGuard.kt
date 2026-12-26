package com.sahl.tools

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.service.notification.StatusBarNotification
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date
import java.util.Locale

object ArabicTextNormalizer {
    private val diacritics = Regex("[\u064B-\u065F\u0670\u0640]")

    fun normalize(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input.replace(diacritics, "").lowercase(Locale.US)) {
            sb.append(
                when (ch) {
                    'أ', 'إ', 'آ' -> 'ا'
                    'ة' -> 'ه'
                    'ى' -> 'ي'
                    '٠' -> '0'; '١' -> '1'; '٢' -> '2'; '٣' -> '3'; '٤' -> '4'
                    '٥' -> '5'; '٦' -> '6'; '٧' -> '7'; '٨' -> '8'; '٩' -> '9'
                    else -> ch
                }
            )
        }
        return sb.toString()
    }
}

data class MessageInput(
    val senderTitle: String,
    val senderPhone: String? = null,
    val isKnownContact: Boolean,
    val body: String,
    val hasActionButton: Boolean = false
)

data class ScamAssessment(
    val score: Int,
    val level: RiskLevel,
    val reasons: List<RiskSignal>
)

class MessageScamScorer {
    private val maskedTrackingRegex = Regex("""[a-z]{2}\d{2,6}\*{3,}\d{1,4}|\*{4,}""", RegexOption.IGNORE_CASE)
    private val urgencyRegex = Regex(
        """(خلال\s*(مده\s*اقصاها\s*)?(24|48|72)\s*ساعه|خلال\s*ساعات|فورا|سيتم\s*(ايقاف|حجز|الغاء|ارجاع)|within\s*(24|48)\s*hours|urgent\s*action|account\s*suspended)"""
    )
    private val lureActionRegex = Regex(
        """(تحديث\s*البيانات|تاكيد\s*البيانات|تتبع\s*وتحديث|دفع\s*رسوم|رسوم\s*جمركيه|تحرير\s*الشحنه|استئناف\s*عمليه\s*الشحن|عبر\s*الرابط|update\s*your\s*(details|address)|customs\s*fee|pay\s*fee)"""
    )
    private val bidiStripRegex = Regex("[\u200E\u200F\u202A-\u202E\u2066-\u2069\uFEFF]")
    private val intlPhoneRegex = Regex("""^\+(\d{7,15})$""")

    private fun cleanPhone(raw: String): String =
        ArabicTextNormalizer.normalize(bidiStripRegex.replace(raw, ""))
            .filter { it.isDigit() || it == '+' }

    fun evaluate(msg: MessageInput, blocklistHit: Boolean = false): ScamAssessment {
        if (msg.isKnownContact) {
            return ScamAssessment(0, RiskLevel.SAFE, emptyList())
        }

        val normalizedBody = ArabicTextNormalizer.normalize(msg.body)
        val normalizedSender = ArabicTextNormalizer.normalize(bidiStripRegex.replace(msg.senderTitle, ""))
        val reasons = mutableListOf<RiskSignal>()

        val claimedEntity = EntityRegistry.entities.firstOrNull { entity ->
            entity.keywords.any { normalizedBody.contains(ArabicTextNormalizer.normalize(it)) }
        }

        if (claimedEntity != null) {
            val senderMatchesEntity = claimedEntity.keywords.any {
                normalizedSender.contains(ArabicTextNormalizer.normalize(it))
            } || normalizedSender.contains(claimedEntity.displayName.lowercase(Locale.US))

            if (!senderMatchesEntity) {
                reasons += RiskSignal(
                    "SENDER_ENTITY_MISMATCH", 45,
                    "Claims to be ${claimedEntity.displayName} from unrelated sender (${msg.senderTitle})",
                    "يدّعي أنه ${claimedEntity.displayName} من مرسل غير مرتبط (${msg.senderTitle})"
                )
            }

            val phoneToCheck = cleanPhone(msg.senderPhone ?: msg.senderTitle)
            val expectedCc = claimedEntity.expectedCountryCode
            if (expectedCc != null && intlPhoneRegex.matches(phoneToCheck) && !phoneToCheck.startsWith(expectedCc)) {
                reasons += RiskSignal(
                    "FOREIGN_NUMBER_LOCAL_ENTITY", 40,
                    "Foreign number ($phoneToCheck) impersonating local entity",
                    "رقم دولي ($phoneToCheck) ينتحل جهة محلية"
                )
            }
        }

        // Fuse embedded URL deception inspection into message scoring
        val embeddedUrls = LinkCleaner.findAll(msg.body)
        var addedPhishLink = false
        for (u in embeddedUrls) {
            val rep = OfflineDeceptionDetector.analyze(u)
            if (!addedPhishLink && (rep.impersonatedBrand != null || rep.hasPunycodeOrHomograph || rep.hasUserInfoSpoof || rep.hasInvisibleChars)) {
                addedPhishLink = true
                reasons += RiskSignal(
                    "DECEPTIVE_LINK", 55,
                    "Contains deceptive or spoofed link (${rep.host})",
                    "يحتوي على رابط مخادع أو منتحل (${rep.host})"
                )
            } else if (!addedPhishLink && (rep.isRiskyTld || rep.isExecutableDownload)) {
                addedPhishLink = true
                reasons += RiskSignal(
                    "SUSPICIOUS_LINK", 30,
                    "Contains suspicious link (${rep.host})",
                    "يحتوي على رابط مشبوه (${rep.host})"
                )
            }
        }
        if (blocklistHit) {
            reasons += RiskSignal(
                "BLOCKLISTED_LINK", 70,
                "Contains a known phishing or scam domain",
                "يحتوي على رابط لموقع احتيال معروف"
            )
        }

        if (maskedTrackingRegex.containsMatchIn(msg.body)) {
            reasons += RiskSignal(
                "MASKED_TRACKING", 25,
                "Contains masked tracking/reference number",
                "رقم تتبع مخفي جزئياً لمنع التحقق اليدوي"
            )
        }

        if (urgencyRegex.containsMatchIn(normalizedBody)) {
            reasons += RiskSignal(
                "URGENCY_PRESSURE", 20,
                "Uses artificial deadline or threat",
                "يستخدم ضغط الوقت أو التهديد بالحجز/الإيقاف"
            )
        }

        if (lureActionRegex.containsMatchIn(normalizedBody)) {
            reasons += RiskSignal(
                "DATA_OR_FEE_LURE", 25,
                "Requests link verification, data update, or customs fee",
                "يطلب تحديث بيانات أو دفع رسوم عبر رابط"
            )
        }

        if (msg.hasActionButton && claimedEntity != null) {
            reasons += RiskSignal(
                "HIDDEN_BUTTON_LINK", 15,
                "Uses interactive button that hides the destination URL",
                "يستخدم زراً تفاعلياً يخفي الرابط الحقيقي"
            )
        }

        val total = reasons.sumOf { it.weight }.coerceAtMost(100)
        val level = when {
            total >= 65 -> RiskLevel.HIGH_RISK
            total >= 35 -> RiskLevel.CAUTION
            else -> RiskLevel.SAFE
        }

        return ScamAssessment(total, level, reasons)
    }
}

object ScamGuard {
    private val defaultPkgs = setOf(
        "com.whatsapp",
        "com.whatsapp.w4b",
        "org.telegram.messenger",
        "com.facebook.orca"
    )
    private val scorer = MessageScamScorer()
    private val dedup = object : LinkedHashMap<String, Long>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean = size > 50
    }

    fun enabled(c: Context) = Tools.prefs(c).getBoolean("sg_enabled", true)
    fun setEnabled(c: Context, on: Boolean) = Tools.prefs(c).edit().putBoolean("sg_enabled", on).apply()

    fun strictMode(c: Context) = Tools.prefs(c).getBoolean("sg_strict", false)
    fun setStrictMode(c: Context, on: Boolean) = Tools.prefs(c).edit().putBoolean("sg_strict", on).apply()

    fun watchedPkgs(c: Context): Set<String> =
        Tools.prefs(c).getStringSet("sg_pkgs", defaultPkgs)?.toSet() ?: defaultPkgs

    fun toggleWatchedPkg(c: Context, pkg: String) {
        val set = watchedPkgs(c).toMutableSet()
        if (set.contains(pkg)) set.remove(pkg) else set.add(pkg)
        Tools.prefs(c).edit().putStringSet("sg_pkgs", set).apply()
    }

    fun log(c: Context): List<JSONObject> {
        val arr = try { JSONArray(Tools.prefs(c).getString("sg_log", "[]")) } catch (_: Throwable) { JSONArray() }
        return (0 until arr.length()).map { arr.getJSONObject(it) }
    }

    fun clearLog(c: Context) = Tools.prefs(c).edit().remove("sg_log").apply()

    fun onNotification(c: Context, sbn: StatusBarNotification, title: String, body: String) {
        if (!enabled(c)) return
        val pkg = sbn.packageName ?: return
        if (pkg !in watchedPkgs(c)) return
        val n = sbn.notification ?: return
        if ((n.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        if (title.isBlank() && body.isBlank()) return

        val key = "$pkg|${title.take(40)}|${body.take(80)}"
        synchronized(dedup) {
            val prev = dedup[key]
            val now = System.currentTimeMillis()
            if (prev != null && now - prev < 120_000L) return
            dedup[key] = now
        }

        val cleanTitle = title.replace(Regex("[\u200E\u200F\u202A-\u202E\u2066-\u2069\uFEFF]"), "").trim()
        val looksLikePhone = cleanTitle.any { it.isDigit() }
        val known = if (looksLikePhone) {
            CallGuard.inContacts(c, cleanTitle)
        } else {
            CallGuard.inContactsByName(c, cleanTitle)
        }
        val hasAction = n.actions?.isNotEmpty() == true
        val embeddedUrls = LinkCleaner.findAll(body)
        val blocklistHit = embeddedUrls.any { u ->
            val rep = OfflineDeceptionDetector.analyze(u)
            OpenPhishStore.isListedOffline(c, u) ||
                HashBlocklistStore.contains(c, rep.host) ||
                HashBlocklistStore.contains(c, rep.registrableDomain)
        }
        val assessment = scorer.evaluate(
            MessageInput(
                senderTitle = cleanTitle,
                senderPhone = cleanTitle.takeIf { it.startsWith("+") },
                isKnownContact = known,
                body = body,
                hasActionButton = hasAction
            ),
            blocklistHit = blocklistHit
        )

        val shouldAlert = assessment.level == RiskLevel.HIGH_RISK ||
            (strictMode(c) && assessment.level == RiskLevel.CAUTION)
        if (!shouldAlert) return

        val reasonsText = assessment.reasons.joinToString(" · ") { it.title(c) }
        val entry = JSONObject()
            .put("pkg", pkg)
            .put("sender", title)
            .put("body", body.take(300))
            .put("score", assessment.score)
            .put("reasons", reasonsText)
            .put("t", System.currentTimeMillis())

        val updated = listOf(entry) + log(c).take(99)
        Tools.prefs(c).edit().putString("sg_log", JSONArray(updated).toString()).apply()

        postWarning(c, title, assessment, embeddedUrls.firstOrNull())
    }

    private fun postWarning(c: Context, sender: String, assessment: ScamAssessment, firstUrl: String? = null) {
        val nm = c.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel("scam_guard", c.getString(R.string.sg_t), NotificationManager.IMPORTANCE_HIGH)
        )
        val open = PendingIntent.getActivity(
            c, 4210,
            Intent(c, ScamGuardActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val topReason = assessment.reasons.firstOrNull()?.title(c) ?: c.getString(R.string.sg_alert_default)
        val title = c.getString(R.string.sg_alert_title, sender)
        val subtitle = "$topReason (${assessment.score}/100)"
        val allReasons = assessment.reasons.joinToString(" · ") { it.title(c) }.ifBlank { topReason }
        val pill = "${c.getString(R.string.sg_notif_pill)} · ${assessment.score}/100"
        val senderLine = c.getString(R.string.sg_notif_sender, sender)
        val builder = SahlNotif.apply(c, Notification.Builder(c, "scam_guard"))
            .setContentTitle(title)
            .setContentText(subtitle)
            .setContentIntent(open)
            .setAutoCancel(true)
        if (!firstUrl.isNullOrBlank()) {
            val inspectIntent = Intent(c, LinkPopupActivity::class.java)
                .putExtra("url", firstUrl)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            val inspectPi = PendingIntent.getActivity(
                c, 4211 + (System.currentTimeMillis() % 40).toInt(), inspectIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(Notification.Action.Builder(null, c.getString(R.string.sg_inspect_link), inspectPi).build())
        }
        SahlNotifCard.applyScamAlert(
            ctx = c,
            b = builder,
            title = title,
            subtitle = subtitle,
            pill = pill,
            senderLine = senderLine,
            reasonBody = allReasons
        )
        try {
            nm.notify(
                4210 + (System.currentTimeMillis() % 40).toInt(),
                builder.build()
            )
        } catch (_: SecurityException) {}
    }
}

class ThreatFeedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val act = intent?.action ?: return
        if (act == Intent.ACTION_BOOT_COMPLETED || act == Intent.ACTION_MY_PACKAGE_REPLACED) {
            ThreatFeedSync.ensureScheduled(context)
        } else if (act == "com.sahl.tools.ACTION_THREAT_SYNC") {
            val pending = goAsync()
            Thread {
                try { ThreatFeedSync.sync(context, manual = false) } finally { pending.finish() }
            }.start()
        }
    }
}

class ScamGuardActivity : Activity() {
    private lateinit var col: LinearLayout

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        col = sahlScreen(getString(R.string.sg_t))
    }

    override fun onResume() {
        super.onResume()
        draw()
    }

    private fun draw() {
        while (col.childCount > 1) col.removeViewAt(1)
        val listenerOn = DigestPrefs.isListenerEnabled(this)

        // Status card
        col.addSpaced(card().apply {
            if (!listenerOn) {
                addView(label(getString(R.string.dg_setup_title), 16f, R.color.danger, true))
                addView(label(getString(R.string.sg_need_listener), 13.5f, R.color.sub).apply {
                    setPadding(0, dp(4), 0, dp(6))
                })
                addView(sahlButton(getString(R.string.dg_open_notif_access)) {
                    try { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) } catch (_: Throwable) {}
                })
            }
            addView(Switch(this@ScamGuardActivity).apply {
                text = getString(R.string.sg_enable)
                typeface = sahlFont(); textSize = 15f; setTextColor(getColor(R.color.text))
                isChecked = ScamGuard.enabled(this@ScamGuardActivity)
                setOnCheckedChangeListener { _, on -> ScamGuard.setEnabled(this@ScamGuardActivity, on) }
            })
            addView(Switch(this@ScamGuardActivity).apply {
                text = getString(R.string.sg_strict)
                typeface = sahlFont(); textSize = 15f; setTextColor(getColor(R.color.text))
                isChecked = ScamGuard.strictMode(this@ScamGuardActivity)
                setOnCheckedChangeListener { _, on -> ScamGuard.setStrictMode(this@ScamGuardActivity, on) }
            })
        })

        // Threat Feed Sync card
        col.addSpaced(card().apply {
            addView(label(getString(R.string.sg_feeds_title), 16f, R.color.emerald, true))
            val last = HashBlocklistStore.lastSyncMs(this@ScamGuardActivity)
            val lastStr = if (last == 0L) getString(R.string.sg_feeds_never)
            else DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(last))
            val statusLbl = label(getString(R.string.sg_feeds_status, HashBlocklistStore.count(this@ScamGuardActivity), lastStr), 13.5f, R.color.sub)
            addView(statusLbl.apply { setPadding(0, dp(4), 0, dp(4)) })
            val syncBtn = sahlButton(getString(R.string.sg_feeds_sync)) {}
            syncBtn.setOnClickListener {
                syncBtn.isEnabled = false
                statusLbl.text = getString(R.string.working)
                Thread {
                    val count = ThreatFeedSync.sync(this@ScamGuardActivity, manual = true)
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        syncBtn.isEnabled = true
                        Toast.makeText(this@ScamGuardActivity, getString(R.string.sg_feeds_done, count), Toast.LENGTH_SHORT).show()
                        draw()
                    }
                }.start()
            }
            addView(syncBtn)
        })

        // Watched Apps
        col.addSpaced(card().apply {
            addView(label(getString(R.string.sg_watched), 16f, R.color.emerald, true).apply { setPadding(0, 0, 0, dp(4)) })
            val apps = listOf(
                "com.whatsapp" to "WhatsApp",
                "com.whatsapp.w4b" to "WhatsApp Business",
                "org.telegram.messenger" to "Telegram",
                "com.facebook.orca" to "Messenger"
            )
            val cur = ScamGuard.watchedPkgs(this@ScamGuardActivity)
            for ((pkg, name) in apps) {
                addView(Switch(this@ScamGuardActivity).apply {
                    text = name
                    typeface = sahlFont(); textSize = 14.5f; setTextColor(getColor(R.color.text))
                    isChecked = pkg in cur
                    setOnCheckedChangeListener { _, _ -> ScamGuard.toggleWatchedPkg(this@ScamGuardActivity, pkg) }
                })
            }
        })

        // Test a message
        col.addSpaced(card().apply {
            addView(label(getString(R.string.sg_test_title), 16f, R.color.emerald, true))
            val senderInput = EditText(this@ScamGuardActivity).apply {
                hint = getString(R.string.sg_test_sender_hint)
                typeface = sahlFont(); setSingleLine(); setTextColor(getColor(R.color.text))
            }
            val bodyInput = EditText(this@ScamGuardActivity).apply {
                hint = getString(R.string.sg_test_body_hint)
                typeface = sahlFont(); minLines = 3
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                setTextColor(getColor(R.color.text))
            }
            val outView = label("", 13.5f, R.color.text).apply { visibility = View.GONE; setPadding(0, dp(6), 0, 0) }
            addView(senderInput)
            addView(bodyInput)
            addView(sahlButton(getString(R.string.sg_test_run)) {
                val res = MessageScamScorer().evaluate(
                    MessageInput(
                        senderTitle = senderInput.text.toString().ifBlank { "Unknown" },
                        senderPhone = senderInput.text.toString().takeIf { it.startsWith("+") },
                        isKnownContact = false,
                        body = bodyInput.text.toString(),
                        hasActionButton = false
                    )
                )
                outView.visibility = View.VISIBLE
                val lvl = when (res.level) {
                    RiskLevel.HIGH_RISK -> "⛔ " + getString(R.string.sl_pill_danger)
                    RiskLevel.CAUTION -> "⚠ " + getString(R.string.sl_pill_caution)
                    else -> "✓ " + getString(R.string.sl_pill_secure)
                }
                val reasons = res.reasons.joinToString("\n• ") { it.title(this@ScamGuardActivity) }
                outView.text = "$lvl (${res.score}/100)" + if (reasons.isNotEmpty()) "\n• $reasons" else ""
                outView.setTextColor(if (res.level == RiskLevel.HIGH_RISK) getColor(R.color.danger) else getColor(R.color.text))
            })
            addView(outView)
        })

        // Recent Scam Alerts
        val log = ScamGuard.log(this)
        col.addView(label(getString(R.string.sg_log_title, log.size), 17f, R.color.emerald, true).apply {
            setPadding(dp(4), dp(6), 0, dp(4))
        })
        if (log.isEmpty()) {
            col.addView(label(getString(R.string.sg_log_empty), 14f, R.color.sub))
        } else {
            val fmt = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
            col.addSpaced(card().apply {
                for (e in log.take(30)) {
                    val row = LinearLayout(this@ScamGuardActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(0, dp(6), 0, dp(6))
                    }
                    row.addView(label("⛔ ${e.optString("sender")} (${e.optInt("score")}/100)", 14.5f, R.color.danger, true))
                    row.addView(label(e.optString("reasons"), 12.5f, R.color.text))
                    row.addView(label(e.optString("body"), 12.5f, R.color.sub).apply { maxLines = 2 })
                    row.addView(label(fmt.format(Date(e.optLong("t"))), 11.5f, R.color.sub))
                    addView(row)
                }
                addView(sahlButton(getString(R.string.cg_clear_log)) {
                    ScamGuard.clearLog(this@ScamGuardActivity)
                    draw()
                })
            })
        }
    }
}
