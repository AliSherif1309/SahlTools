package com.sahl.tools

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.widget.LinearLayout
import com.google.zxing.integration.android.IntentIntegrator

// ───────────────────────── QR & barcode studio (Scan + Generate) ─────────────────────────
class ScanActivity : Activity() {
    private lateinit var col: LinearLayout

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        col = sahlScreen(getString(R.string.scan_t))
        renderHome()
    }

    private fun renderHome() {
        while (col.childCount > 1) col.removeViewAt(1)
        col.addSpaced(card().apply {
            addView(label(getString(R.string.scan_d), 14f, R.color.sub).apply { setPadding(0, 0, 0, dp(10)) })
            addView(row(
                sahlButton(getString(R.string.scan_t), SahlButtonStyle.PRIMARY) { scanOrAsk() },
                sahlButton(getString(R.string.qr_create), SahlButtonStyle.TONAL) { showQrGenerator() }
            ))
        })

        val hist = Tools.prefs(this).getString("qr_history", "")!!.split('\n').filter { it.isNotBlank() }
        if (hist.isNotEmpty()) {
            col.addView(label(getString(R.string.qr_history), 15f, R.color.emerald, true).apply { setPadding(dp(4), dp(6), 0, dp(4)) })
            val hc = card()
            for (h in hist.take(10)) {
                val r = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(0, dp(6), 0, dp(6))
                }
                r.addView(label(h, 13.5f, R.color.text).apply {
                    maxLines = 2
                    textDirection = android.view.View.TEXT_DIRECTION_LTR
                }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
                r.addView(sahlButton(getString(R.string.copy), SahlButtonStyle.TEXT) { copy(h) })
                hc.addView(r)
            }
            hc.addView(sahlButton(getString(R.string.clear), SahlButtonStyle.TEXT) {
                Tools.prefs(this).edit().remove("qr_history").apply()
                renderHome()
            })
            col.addSpaced(hc)
        }
    }

    private fun rememberScan(text: String) {
        val clean = text.replace('\n', ' ').trim()
        if (clean.isEmpty()) return
        val cur = Tools.prefs(this).getString("qr_history", "")!!.split('\n').filter { it.isNotBlank() }
        val next = (listOf(clean) + cur).distinct().take(10)
        Tools.prefs(this).edit().putString("qr_history", next.joinToString("\n")).apply()
    }

    private fun showQrGenerator() {
        val input = android.widget.EditText(this).apply {
            hint = getString(R.string.qr_create_hint)
            typeface = sahlFont()
            minLines = 3
            setTextColor(getColor(R.color.text))
            setHintTextColor(getColor(R.color.sub))
        }
        sahlDialog(
            getString(R.string.qr_create),
            input,
            getString(R.string.hub_cancel) to { it.dismiss() },
            getString(R.string.wpass_make_qr) to { d ->
                val txt = input.text.toString().trim()
                if (txt.isNotEmpty()) {
                    d.dismiss()
                    showGeneratedQr(txt)
                }
            }
        )
    }

    private fun showGeneratedQr(payload: String) {
        val bmp = try {
            com.journeyapps.barcodescanner.BarcodeEncoder().encodeBitmap(payload, com.google.zxing.BarcodeFormat.QR_CODE, 720, 720)
        } catch (_: Throwable) {
            android.widget.Toast.makeText(this, R.string.scan_failed, android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER_HORIZONTAL
        }
        box.addView(android.widget.ImageView(this).apply {
            setImageBitmap(bmp)
            setBackgroundColor(android.graphics.Color.WHITE)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }, LinearLayout.LayoutParams(dp(250), dp(250)))
        box.addView(label(payload, 12.5f, R.color.sub).apply {
            maxLines = 2
            textDirection = android.view.View.TEXT_DIRECTION_LTR
            setPadding(0, dp(8), 0, 0)
        })
        val oldBright = window.attributes.screenBrightness
        window.attributes = window.attributes.apply { screenBrightness = 1f }
        sahlDialog(
            getString(R.string.qr_create),
            box,
            getString(R.string.share) to { d -> d.dismiss(); shareText(payload) },
            getString(android.R.string.ok) to { d -> d.dismiss() }
        ).setOnDismissListener { window.attributes = window.attributes.apply { screenBrightness = oldBright } }
    }

    override fun onRequestPermissionsResult(req: Int, perms: Array<out String>, res: IntArray) {
        if (res.firstOrNull() == PackageManager.PERMISSION_GRANTED) scan()
        else { col.addView(label(getString(R.string.need_camera), 16f, R.color.sub)); col.addView(sahlButton(getString(R.string.scan_again)) { scanOrAsk() }) }
    }

    private fun scanOrAsk() {
        if (checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) scan()
        else requestPermissions(arrayOf(android.Manifest.permission.CAMERA), 9)
    }

    private fun scan() = try {
        IntentIntegrator(this).setPrompt(getString(R.string.scan_prompt)).setBeepEnabled(false)
            .setOrientationLocked(false).initiateScan()
    } catch (e: Throwable) {
        col.addView(label(getString(R.string.scan_failed) + "\n" + e, 14f, R.color.sub))
    }

    private fun parseWifiQr(raw: String): Pair<String, String?>? {
        if (!raw.startsWith("WIFI:", ignoreCase = true)) return null
        fun field(tag: String): String? {
            val m = Regex("(?:^|[;:])" + tag + ":((?:\\\\.|[^;])*)").find(raw.substring(5)) ?: return null
            return m.groupValues[1].replace("\\;", ";").replace("\\:", ":").replace("\\,", ",").replace("\\\\", "\\")
        }
        val ssid = field("S")?.takeIf { it.isNotBlank() } ?: return null
        val pass = field("P")?.takeIf { it.isNotEmpty() }
        return ssid to pass
    }

    @Deprecated("Activity result API")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        val r = IntentIntegrator.parseActivityResult(req, res, data)
        val text = r?.contents
        while (col.childCount > 1) col.removeViewAt(1)
        if (text == null) { renderHome(); return }
        rememberScan(text)
        val wifi = parseWifiQr(text)
        val isMap = MapLinkConverter.isMapUrl(text)
        val links = LinkCleaner.findAll(text)
        col.addSpaced(card().apply {
            addView(label(r.formatName ?: "", 13f, R.color.sub))
            if (wifi != null) {
                addView(label("📶  ${wifi.first}", 19f, R.color.emerald, true))
                wifi.second?.let { pw ->
                    addView(label(pw, 16f, R.color.text).apply { setTextIsSelectable(true); setPadding(0, dp(4), 0, dp(6)) })
                }
                addView(actions(
                    *(if (wifi.second != null) arrayOf(sahlButton(getString(R.string.copy)) { copySensitive(wifi.second!!) })
                      else arrayOf(sahlButton(getString(R.string.copy)) { copy(wifi.first) })),
                    sahlButton(getString(R.string.share)) { shareText(text) }
                ))
            } else {
                addView(label(text, 18f).apply { setTextIsSelectable(true) })
                val btns = ArrayList<android.view.View>()
                btns.add(sahlButton(getString(R.string.copy)) { copy(text) })
                btns.add(sahlButton(getString(R.string.share)) { shareText(text) })
                if (isMap) {
                    btns.add(sahlButton(getString(R.string.map_open_converter), SahlButtonStyle.PRIMARY) {
                        startActivity(Intent(this@ScanActivity, MapLinkActivity::class.java).putExtra("url", text))
                    })
                } else if (links.isNotEmpty()) {
                    btns.add(sahlButton(getString(R.string.check_link), SahlButtonStyle.PRIMARY) {
                        startActivity(Intent(this@ScanActivity, LinkPopupActivity::class.java).putExtra("url", links.first()))
                    })
                } else {
                    btns.add(sahlButton(getString(R.string.open)) { openLink(text) })
                }
                addView(actions(*btns.toTypedArray()))
            }
        })
        col.addView(row(
            sahlButton(getString(R.string.scan_again)) { scan() },
            sahlButton(getString(R.string.qr_create)) { showQrGenerator() }
        ))
    }
}

// ───────────────────────── Photo info remover ─────────────────────────
class PhotoActivity : Activity() {
    /** Every hidden detail we look for, with a friendly name. */
    private val tags = listOf(
        ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, "LensModel", ExifInterface.TAG_DATETIME,
        ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED, ExifInterface.TAG_SOFTWARE,
        ExifInterface.TAG_ARTIST, ExifInterface.TAG_COPYRIGHT, ExifInterface.TAG_IMAGE_UNIQUE_ID, ExifInterface.TAG_USER_COMMENT,
        ExifInterface.TAG_IMAGE_DESCRIPTION, ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_EXPOSURE_TIME,
        ExifInterface.TAG_ISO_SPEED_RATINGS, ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_FLASH, ExifInterface.TAG_WHITE_BALANCE,
        ExifInterface.TAG_GPS_LATITUDE, ExifInterface.TAG_GPS_LONGITUDE, ExifInterface.TAG_GPS_ALTITUDE,
        ExifInterface.TAG_GPS_TIMESTAMP, ExifInterface.TAG_GPS_DATESTAMP, ExifInterface.TAG_GPS_PROCESSING_METHOD,
        ExifInterface.TAG_GPS_IMG_DIRECTION, ExifInterface.TAG_SUBSEC_TIME, ExifInterface.TAG_MAKER_NOTE, ExifInterface.TAG_ORIENTATION
    )

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val uris = ArrayList<Uri>()
        @Suppress("DEPRECATION")
        when (intent.action) {
            Intent.ACTION_SEND -> intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris.add(it) }
            Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris.addAll(it) }
        }
        intent.clipData?.let { cd -> for (i in 0 until cd.itemCount) cd.getItemAt(i).uri?.let { if (it !in uris) uris.add(it) } }
        val col = sahlScreen(getString(R.string.photo_t))
        if (uris.isEmpty()) {
            col.addView(label(getString(R.string.photo_how), 16f, R.color.sub))
            col.addView(sahlButton(getString(R.string.pick_photos)) { startActivity(Intent(this, PickPhotosActivity::class.java)); finish() })
            return
        }
        val status = label(getString(R.string.working), 16f, R.color.emerald, true)
        col.addSpaced(card().apply { addView(status) })
        Thread {
            val out = ArrayList<Uri>()
            val reports = ArrayList<Pair<String, List<String>>>()
            for (u in uris) try {
                val found = describe(u)
                clean(u)?.let { out.add(it); reports.add(name(u) to found) }
            } catch (_: Throwable) { }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                status.text = getString(R.string.photo_done, out.size)
                for ((n, found) in reports) col.addSpaced(card().apply {
                    addView(label(n, 15f, R.color.text, true))
                    if (found.isEmpty()) addView(label("✓  " + getString(R.string.nothing_hidden), 14f, R.color.sub))
                    else for (line in found) addView(label(line, 14f).apply { setPadding(0, dp(3), 0, dp(3)) })
                })
                if (out.isNotEmpty()) col.addView(sahlButton(getString(R.string.share_clean)) {
                    startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND_MULTIPLE).setType("image/jpeg")
                        .putParcelableArrayListExtra(Intent.EXTRA_STREAM, out).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null))
                })
            }
        }.start()
    }

    private fun name(u: Uri): String = contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    } ?: u.lastPathSegment ?: "photo"

    /** Reads what the photo is hiding, in plain words, before it is removed. */
    private fun describe(u: Uri): List<String> {
        val e = contentResolver.openInputStream(u)?.use { ExifInterface(it) } ?: return emptyList()
        val lines = ArrayList<String>()
        val ll = FloatArray(2)
        if (e.getLatLong(ll)) {
            val alt = e.getAltitude(Double.NaN)
            lines.add("📍  " + getString(R.string.ex_location, String.format(java.util.Locale.US, "%.5f, %.5f", ll[0], ll[1])) +
                if (!alt.isNaN()) "  (${alt.toInt()} m)" else "")
        }
        val cam = listOfNotNull(e.getAttribute(ExifInterface.TAG_MAKE), e.getAttribute(ExifInterface.TAG_MODEL)).joinToString(" ").trim()
        if (cam.isNotEmpty()) lines.add(getString(R.string.ex_camera, cam))
        e.getAttribute("LensModel")?.let { lines.add(getString(R.string.ex_lens, it)) }
        (e.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) ?: e.getAttribute(ExifInterface.TAG_DATETIME))?.let {
            lines.add(getString(R.string.ex_date, it))
        }
        val settings = listOfNotNull(
            e.getAttribute(ExifInterface.TAG_F_NUMBER)?.let { "f/$it" },
            e.getAttribute(ExifInterface.TAG_EXPOSURE_TIME)?.toDoubleOrNull()?.let { if (it < 1) "1/${(1 / it).toInt()}s" else "${it}s" },
            e.getAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS)?.let { "ISO $it" },
            e.getAttribute(ExifInterface.TAG_FOCAL_LENGTH)?.let { "${it.substringBefore('/').toDoubleOrNull()?.div(it.substringAfter('/', "1").toDoubleOrNull() ?: 1.0)?.let { f -> String.format(java.util.Locale.US, "%.1f", f) } ?: it} mm" })
        if (settings.isNotEmpty()) lines.add("⚙  " + getString(R.string.ex_settings, settings.joinToString(" · ")))
        e.getAttribute(ExifInterface.TAG_SOFTWARE)?.let { lines.add("💻  " + getString(R.string.ex_software, it)) }
        listOfNotNull(e.getAttribute(ExifInterface.TAG_ARTIST), e.getAttribute(ExifInterface.TAG_COPYRIGHT)).takeIf { it.isNotEmpty() }
            ?.let { lines.add("👤  " + getString(R.string.ex_owner, it.joinToString(" · "))) }
        e.getAttribute(ExifInterface.TAG_IMAGE_UNIQUE_ID)?.let { lines.add("🆔  " + getString(R.string.ex_id)) }
        val count = tags.count { e.getAttribute(it) != null }
        if (count > 0) lines.add(getString(R.string.ex_total, count))
        return lines
    }

    /** Re-draws the photo upright (with safe OOM downsampling & full 8-orientation EXIF support) and saves a clean JPEG. */
    private fun clean(src: Uri): Uri? {
        val orientation = try {
            contentResolver.openInputStream(src)?.use {
                ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            } ?: ExifInterface.ORIENTATION_NORMAL
        } catch (_: Throwable) {
            ExifInterface.ORIENTATION_NORMAL
        }

        // Probe bounds first so 50–200MP camera images never OOM-crash the process
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(src)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        val maxDim = 4096
        while ((bounds.outWidth / sample) > maxDim || (bounds.outHeight / sample) > maxDim) {
            sample *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
        var bmp = contentResolver.openInputStream(src)?.use { BitmapFactory.decodeStream(it, null, decodeOpts) } ?: return null

        val matrix = Matrix().apply {
            when (orientation) {
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> postScale(-1f, 1f)
                ExifInterface.ORIENTATION_ROTATE_180 -> postRotate(180f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> postScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> { postRotate(90f); postScale(-1f, 1f) }
                ExifInterface.ORIENTATION_ROTATE_90 -> postRotate(90f)
                ExifInterface.ORIENTATION_TRANSVERSE -> { postRotate(270f); postScale(-1f, 1f) }
                ExifInterface.ORIENTATION_ROTATE_270 -> postRotate(270f)
            }
        }
        if (!matrix.isIdentity) {
            val transformed = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, matrix, true)
            if (transformed !== bmp) {
                bmp.recycle()
                bmp = transformed
            }
        }

        val v = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "Sahl_" + System.currentTimeMillis() + ".jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= 29) put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Sahl Clean")
        }
        val dst = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v)
        if (dst == null) {
            bmp.recycle()
            return null
        }
        var ok = false
        try {
            val out = contentResolver.openOutputStream(dst)
            if (out != null) {
                out.use { ok = bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
            }
        } finally {
            bmp.recycle()
            if (!ok) {
                try { contentResolver.delete(dst, null, null) } catch (_: Throwable) {}
            }
        }
        return if (ok) dst else null
    }
}
