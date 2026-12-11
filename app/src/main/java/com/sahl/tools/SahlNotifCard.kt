package com.sahl.tools

import android.app.Notification
import android.content.Context
import android.view.View
import android.widget.RemoteViews

/**
 * Shared Sahl Suite notification card styling helper.
 * Applies [Notification.DecoratedCustomViewStyle] with RemoteViews-safe emerald-pine
 * and crimson-alert layouts across ScamGuard, Notification Digest, Floating Notes,
 * and ongoing tool foreground notifications.
 */
internal object SahlNotifCard {
    const val ALERT_CRIMSON = 0xFFD94A4A.toInt()

    private enum class EmeraldPill { NONE, GOLD, MINT }

    fun applyScamAlert(
        ctx: Context,
        b: Notification.Builder,
        title: String,
        subtitle: String,
        pill: String,
        senderLine: String,
        reasonBody: String
    ): Notification.Builder {
        val collapsed = RemoteViews(ctx.packageName, R.layout.sahl_notif_collapsed_alert).apply {
            setTextViewText(R.id.sahl_notif_title, title)
            setOptionalText(R.id.sahl_notif_subtitle, subtitle)
            setOptionalText(R.id.sahl_notif_pill_coral, pill)
        }

        val expanded = RemoteViews(ctx.packageName, R.layout.sahl_notif_expanded_alert).apply {
            setTextViewText(R.id.sahl_notif_title, title)
            setOptionalText(R.id.sahl_notif_pill_coral, pill)
            val hasPanel = senderLine.isNotBlank() || reasonBody.isNotBlank()
            setViewVisibility(R.id.sahl_notif_panel, if (hasPanel) View.VISIBLE else View.GONE)
            setOptionalText(R.id.sahl_notif_panel_title, senderLine)
            setOptionalText(R.id.sahl_notif_panel_body, reasonBody)
        }

        return b.setColor(ALERT_CRIMSON)
            .setStyle(Notification.DecoratedCustomViewStyle())
            .setCustomContentView(collapsed)
            .setCustomBigContentView(expanded)
    }

    fun applyDigest(
        ctx: Context,
        b: Notification.Builder,
        title: String,
        subtitle: String?,
        pill: String?,
        previewLines: List<String>,
        overflowText: String? = null
    ): Notification.Builder {
        val collapsed = buildEmeraldCollapsed(ctx, title, subtitle, pill, EmeraldPill.GOLD)

        val rows = previewLines.filter { it.isNotBlank() }.take(3)
        val expanded = RemoteViews(ctx.packageName, R.layout.sahl_notif_expanded_digest).apply {
            setTextViewText(R.id.sahl_notif_title, title)
            setOptionalText(R.id.sahl_notif_subtitle, subtitle)
            setOptionalText(R.id.sahl_notif_pill_gold, pill)

            val hasPanel = rows.isNotEmpty() || !overflowText.isNullOrBlank()
            setViewVisibility(R.id.sahl_notif_panel, if (hasPanel) View.VISIBLE else View.GONE)

            val rowIds = intArrayOf(R.id.sahl_notif_row_1, R.id.sahl_notif_row_2, R.id.sahl_notif_row_3)
            val itemIds = intArrayOf(R.id.sahl_notif_item_1, R.id.sahl_notif_item_2, R.id.sahl_notif_item_3)
            for (i in 0 until 3) {
                val line = rows.getOrNull(i)
                if (line != null) {
                    setViewVisibility(rowIds[i], View.VISIBLE)
                    setTextViewText(itemIds[i], line)
                } else {
                    setViewVisibility(rowIds[i], View.GONE)
                }
            }
            setOptionalText(R.id.sahl_notif_overflow, overflowText)
        }

        return b.setStyle(Notification.DecoratedCustomViewStyle())
            .setCustomContentView(collapsed)
            .setCustomBigContentView(expanded)
    }

    fun applyNoteReminder(
        ctx: Context,
        b: Notification.Builder,
        collapsedTitle: String,
        collapsedSubtitle: String?,
        expandedHeaderTitle: String,
        pill: String,
        panelTitle: String?,
        panelBody: String?
    ): Notification.Builder {
        val collapsed = buildEmeraldCollapsed(ctx, collapsedTitle, collapsedSubtitle, pill, EmeraldPill.GOLD)
        val expanded = RemoteViews(ctx.packageName, R.layout.sahl_notif_expanded_panel).apply {
            setTextViewText(R.id.sahl_notif_title, expandedHeaderTitle)
            setViewVisibility(R.id.sahl_notif_subtitle, View.GONE)
            setEmeraldPill(pill, EmeraldPill.GOLD)
            val hasPanel = !panelTitle.isNullOrBlank() || !panelBody.isNullOrBlank()
            setViewVisibility(R.id.sahl_notif_panel, if (hasPanel) View.VISIBLE else View.GONE)
            setOptionalText(R.id.sahl_notif_panel_title, panelTitle)
            setOptionalText(R.id.sahl_notif_panel_body, panelBody)
        }

        return b.setStyle(Notification.DecoratedCustomViewStyle())
            .setCustomContentView(collapsed)
            .setCustomBigContentView(expanded)
    }

    fun applyOngoingTool(
        ctx: Context,
        b: Notification.Builder,
        title: String,
        subtitle: String?,
        pill: String
    ): Notification.Builder {
        val collapsed = buildEmeraldCollapsed(ctx, title, subtitle, pill, EmeraldPill.MINT)
        val expanded = RemoteViews(ctx.packageName, R.layout.sahl_notif_expanded_panel).apply {
            setTextViewText(R.id.sahl_notif_title, title)
            setOptionalText(R.id.sahl_notif_subtitle, subtitle)
            setEmeraldPill(pill, EmeraldPill.MINT)
            setViewVisibility(R.id.sahl_notif_panel, View.GONE)
        }

        return b.setStyle(Notification.DecoratedCustomViewStyle())
            .setCustomContentView(collapsed)
            .setCustomBigContentView(expanded)
    }

    private fun buildEmeraldCollapsed(
        ctx: Context,
        title: String,
        subtitle: String?,
        pill: String?,
        tone: EmeraldPill
    ): RemoteViews = RemoteViews(ctx.packageName, R.layout.sahl_notif_collapsed_emerald).apply {
        setTextViewText(R.id.sahl_notif_title, title)
        setOptionalText(R.id.sahl_notif_subtitle, subtitle)
        setEmeraldPill(pill, tone)
    }

    private fun RemoteViews.setEmeraldPill(pill: String?, tone: EmeraldPill) {
        val showGold = tone == EmeraldPill.GOLD && !pill.isNullOrBlank()
        val showMint = tone == EmeraldPill.MINT && !pill.isNullOrBlank()
        setViewVisibility(R.id.sahl_notif_pill_gold, if (showGold) View.VISIBLE else View.GONE)
        setViewVisibility(R.id.sahl_notif_pill_mint, if (showMint) View.VISIBLE else View.GONE)
        if (showGold) setTextViewText(R.id.sahl_notif_pill_gold, pill)
        if (showMint) setTextViewText(R.id.sahl_notif_pill_mint, pill)
    }

    private fun RemoteViews.setOptionalText(viewId: Int, text: String?) {
        if (!text.isNullOrBlank()) {
            setViewVisibility(viewId, View.VISIBLE)
            setTextViewText(viewId, text)
        } else {
            setViewVisibility(viewId, View.GONE)
        }
    }
}
