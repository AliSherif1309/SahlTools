package com.sahl.tools

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.text.Collator
import kotlin.math.roundToInt

object SahlUnionApps {
    const val ACTION = "com.sahl.action.UNION_APP"
    private const val LABEL = "com.sahl.union.short_label"
    private const val ORDER = "com.sahl.union.order"

    internal data class App(val pkg: String, val label: String, val order: Int, val launch: Intent)
    private data class Legacy(val pkg: String, val label: Int, val order: Int)
    private val legacy = listOf(
        Legacy("com.sahl.phone", R.string.union_phone, 10),
        Legacy("com.sahl.contacts", R.string.union_contacts, 20),
        Legacy("com.sahl.messages", R.string.union_messages, 30),
        Legacy("com.sahl.camera", R.string.union_camera, 40),
        Legacy("com.sahl.gallery", R.string.union_gallery, 50),
        Legacy("com.sahl.adhan", R.string.union_adhan, 60),
        Legacy("com.sahl.tasks", R.string.union_tasks, 65),
        Legacy("com.sahl.voice", R.string.union_voice, 70),
        Legacy("com.sahl.tools", R.string.union_tools, 80),
        Legacy("com.sahl.pdf", R.string.union_pdf, 90),
        Legacy("com.aly.sahlpdf", R.string.union_pdf, 90),
        Legacy("com.sahl.files", R.string.union_files, 100),
        Legacy("com.sahl.home", R.string.union_home, 110),
        Legacy("com.sahl.qibla", R.string.union_qibla, 120),
        Legacy("com.aly.trueqibla", R.string.union_qibla, 120),
        Legacy("com.aly.sahlsync", R.string.union_sync, 130),
        Legacy("com.sahl.timer", R.string.union_timer, 140)
    )

    @Suppress("DEPRECATION")
    internal fun discover(c: Context): List<App> {
        val pm = c.packageManager
        val flags = PackageManager.GET_META_DATA or PackageManager.MATCH_DEFAULT_ONLY
        val query = Intent(ACTION).addCategory(Intent.CATEGORY_DEFAULT)
        val resolved = if (Build.VERSION.SDK_INT >= 33) {
            pm.queryIntentActivities(query, PackageManager.ResolveInfoFlags.of(flags.toLong()))
        } else {
            pm.queryIntentActivities(query, flags)
        }
        val found = linkedMapOf<String, App>()
        for (result in resolved.sortedWith(compareBy({ it.activityInfo.packageName }, { it.activityInfo.name }))) {
            val info = result.activityInfo
            val pkg = info.packageName
            if (pkg == c.packageName || !info.exported || !info.enabled || !info.applicationInfo.enabled) continue
            val known = legacy.firstOrNull { it.pkg == pkg }
            val metadata = info.metaData
            val labelId = metadata?.getInt(LABEL, 0) ?: 0
            val label = if (labelId != 0) {
                runCatching {
                    val remote = c.createPackageContext(pkg, 0)
                    remote.createConfigurationContext(c.resources.configuration).getString(labelId)
                }.getOrNull()
            } else null
            val title = label?.takeIf { it.isNotBlank() }
                ?: known?.let { c.getString(it.label) }
                ?: result.loadLabel(pm).toString()
            val order = metadata?.getInt(ORDER, known?.order ?: Int.MAX_VALUE) ?: (known?.order ?: Int.MAX_VALUE)
            val launch = Intent(ACTION).addCategory(Intent.CATEGORY_DEFAULT).setClassName(pkg, info.name)
            found.putIfAbsent(pkg, App(pkg, title, order, launch))
        }
        for (entry in legacy) {
            if (entry.pkg == c.packageName || found.containsKey(entry.pkg)) continue
            val launch = pm.getLaunchIntentForPackage(entry.pkg) ?: continue
            found[entry.pkg] = App(entry.pkg, c.getString(entry.label), entry.order, launch)
        }
        val collator = Collator.getInstance(c.resources.configuration.locales[0])
        return found.values.sortedWith(Comparator { a, b ->
            compareValues(a.order, b.order).takeIf { it != 0 }
                ?: collator.compare(a.label, b.label).takeIf { it != 0 }
                ?: a.pkg.compareTo(b.pkg)
        })
    }

    fun strip(c: Context, textColor: Int): View {
        val pm = c.packageManager
        val density = c.resources.displayMetrics.density
        fun px(v: Float) = (v * density).roundToInt()
        val font = c.resources.getFont(R.font.thmanyah)
        val row = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, px(10f), 0, px(4f))
        }
        for (app in discover(c)) {
            val item = LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                minimumWidth = px(56f)
                setPadding(px(4f), 0, px(4f), 0)
                isFocusable = true
                contentDescription = app.label
                setOnClickListener {
                    runCatching { c.startActivity(Intent(app.launch).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                }
            }
            val tile = ImageView(c).apply {
                background = GradientDrawable().apply {
                    setColor(0xFF0E4D3B.toInt())
                    cornerRadius = px(14f).toFloat()
                    setStroke(px(1.5f).coerceAtLeast(1), 0xFFD4A359.toInt())
                }
                setPadding(px(10f), px(10f), px(10f), px(10f))
                scaleType = ImageView.ScaleType.FIT_CENTER
                setImageDrawable(runCatching { pm.getApplicationIcon(app.pkg) }.getOrNull()
                    ?: c.getDrawable(R.drawable.ic_apps))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            item.addView(tile, LinearLayout.LayoutParams(px(56f), px(56f)))
            item.addView(TextView(c).apply {
                text = app.label
                typeface = font
                textSize = 12f
                setTextColor(textColor)
                gravity = Gravity.CENTER
                setPadding(0, px(4f), 0, 0)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(-2, -2))
            row.addView(item, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = px(8f) })
        }
        if (row.childCount == 0) row.addView(TextView(c).apply {
            text = c.getString(R.string.union_empty)
            typeface = font
            setTextColor(textColor)
        })
        return HorizontalScrollView(c).apply {
            isHorizontalScrollBarEnabled = false
            addView(row)
        }
    }
}
