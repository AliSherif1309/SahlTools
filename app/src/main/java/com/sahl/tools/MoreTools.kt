package com.sahl.tools

import android.app.Activity
import android.app.NotificationManager
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.media.ExifInterface
import android.net.ConnectivityManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.Toast
import java.net.HttpURLConnection
import java.net.URL

// ───────────────────────── Flashlight ─────────────────────────
object Torch {
    private var callbackSet = false
    @Volatile private var cachedFlashId: String? = null

    private fun cameraId(c: Context): String? {
        cachedFlashId?.let { return it }
        return try {
            val cm = c.getSystemService(CameraManager::class.java)
            cm.cameraIdList.firstOrNull {
                try { cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true } catch (_: Throwable) { false }
            }?.also { cachedFlashId = it }
        } catch (_: Throwable) {
            null
        }
    }

    /** Keeps our on/off state right even when the flashlight is switched elsewhere. */
    fun watch(c: Context) {
        if (callbackSet) return
        callbackSet = true
        val app = c.applicationContext
        try {
            app.getSystemService(CameraManager::class.java).registerTorchCallback(object : CameraManager.TorchCallback() {
                override fun onTorchModeChanged(id: String, enabled: Boolean) {
                    if (id == cameraId(app) && Tools.isOn(app, Tools.FLASH) != enabled) Tools.setOn(app, Tools.FLASH, enabled)
                }
            }, Handler(Looper.getMainLooper()))
        } catch (_: Throwable) {
            callbackSet = false
        }
    }

    fun toggle(c: Context) {
        val id = cameraId(c) ?: return
        val on = !Tools.isOn(c, Tools.FLASH)
        try { c.getSystemService(CameraManager::class.java).setTorchMode(id, on); Tools.setOn(c, Tools.FLASH, on) } catch (_: Throwable) { }
    }
}

// ───────────────────────── Sound mode ─────────────────────────
object SoundMode {
    fun current(c: Context) = c.getSystemService(AudioManager::class.java).ringerMode

    fun name(c: Context) = c.getString(when (current(c)) {
        AudioManager.RINGER_MODE_SILENT -> R.string.mode_silent
        AudioManager.RINGER_MODE_VIBRATE -> R.string.mode_vibrate
        else -> R.string.mode_sound
    })

    /** Sound → Vibrate → Silent → Sound. Silent needs Do Not Disturb access, otherwise it skips it. */
    fun cycle(c: Context) {
        val am = c.getSystemService(AudioManager::class.java)
        val dnd = c.getSystemService(NotificationManager::class.java).isNotificationPolicyAccessGranted
        val next = when (am.ringerMode) {
            AudioManager.RINGER_MODE_NORMAL -> AudioManager.RINGER_MODE_VIBRATE
            AudioManager.RINGER_MODE_VIBRATE -> if (dnd) AudioManager.RINGER_MODE_SILENT else AudioManager.RINGER_MODE_NORMAL
            else -> AudioManager.RINGER_MODE_NORMAL
        }
        try {
            am.ringerMode = next
        } catch (_: SecurityException) {
            try { am.ringerMode = AudioManager.RINGER_MODE_NORMAL } catch (_: SecurityException) {}
        }
        Tools.setOn(c, Tools.SOUND, am.ringerMode != AudioManager.RINGER_MODE_NORMAL)
    }
}

// ───────────────────────── Screen dimmer ─────────────────────────
/** A see-through black layer that makes the screen darker than the lowest brightness. Touches pass through. */
class DimService : Service() {
    private var layer: View? = null
    private lateinit var params: WindowManager.LayoutParams

    override fun onBind(i: Intent?): android.os.IBinder? = null

    private fun ensureOverlay(): Boolean {
        if (layer != null) return true
        val v = View(this).apply { setBackgroundColor(Color.BLACK) }
        params = WindowManager.LayoutParams(-1, -1, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT)
        if (Build.VERSION.SDK_INT >= 28) {
            params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        if (Build.VERSION.SDK_INT >= 30) {
            params.fitInsetsTypes = 0
        }
        params.alpha = level(this)
        return try {
            getSystemService(WindowManager::class.java).addView(v, params)
            layer = v
            Tools.setOn(this, Tools.DIM, true)
            true
        } catch (e: Throwable) {
            Tools.prefs(this).edit().putString("crash", "Dimmer: " + android.util.Log.getStackTraceString(e).take(3000)).apply()
            Tools.setOn(this, Tools.DIM, false)
            false
        }
    }

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        Tools.foreground(this, Tools.DIM, 14)
        if (i?.action == "stop") { stopSelf(); return START_NOT_STICKY }
        if (!ensureOverlay()) { stopSelf(); return START_NOT_STICKY }
        layer?.let {
            params.alpha = level(this)
            try { getSystemService(WindowManager::class.java).updateViewLayout(it, params) } catch (_: Throwable) {}
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        layer?.let { try { getSystemService(WindowManager::class.java).removeView(it) } catch (_: Throwable) {} }
        layer = null
        Tools.setOn(this, Tools.DIM, false)
        super.onDestroy()
    }

    companion object {
        /** Darkness 10–80 %. Android lets touches through only up to 80 %. */
        fun level(c: Context) = Tools.prefs(c).getInt("dimLevel", 40).coerceIn(10, 80) / 100f
    }
}

// ───────────────────────── Link cleaner ─────────────────────────
object LinkCleaner {
    fun findUrl(text: String) = findAll(text).firstOrNull()

    /** Every link in a piece of text; "www.site.com" style links get https:// added. */
    fun findAll(text: String) = Regex("(https?://|www\\.)[^\\s<>\"']+", RegexOption.IGNORE_CASE).findAll(text)
        .map { it.value.trimEnd('.', ',', ')', ']', '!', '?', ';') }
        .map { if (it.startsWith("www.", true)) "https://$it" else it }
        .distinct().take(20).toList()

    /** Safe tracking-only parameter check (delegates to LinkOptimizer so signed/auth params never break). */
    fun isTracking(name: String) = LinkOptimizer.isTrackingParam(name)

    fun expand(url: String) = chain(url).last()

    /** Every address a link passes through before the real page (short links, redirects). Blocking. */
    fun chain(url: String): List<String> = SafeUnshortener.resolve(url)

    fun clean(url: String): String = LinkOptimizer.stripTrackingParams(LinkOptimizer.stripInvisibleChars(url)).first
}

// ───────────────────────── Save to phone ─────────────────────────
class SaveActivity : Activity() {
    private val files = ArrayList<Uri>()
    private var text: String? = null

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        @Suppress("DEPRECATION")
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val u = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                if (u != null) files.add(u) else text = intent.getStringExtra(Intent.EXTRA_TEXT)
            }
            Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { files.addAll(it) }
        }
        when {
            files.size > 1 -> startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), 2)
            files.size == 1 || text != null -> startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType(if (text != null) "text/plain" else contentResolver.getType(files[0]) ?: "*/*")
                .putExtra(Intent.EXTRA_TITLE, if (text != null) "Sahl_" + System.currentTimeMillis() + ".txt" else nameOf(files[0])), 1)
            else -> { Toast.makeText(this, R.string.save_how, Toast.LENGTH_LONG).show(); finish() }
        }
    }

    private fun nameOf(u: Uri): String = try {
        contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    } catch (_: Throwable) {
        null
    } ?: ("Sahl_" + System.currentTimeMillis())

    @Deprecated("Activity result API")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        val target = data?.data
        if (res != RESULT_OK || target == null) { finish(); return }
        val app = applicationContext
        val filesCopy = ArrayList(files)
        val textCopy = text
        val cr = app.contentResolver
        Toast.makeText(app, R.string.working, Toast.LENGTH_SHORT).show()
        Thread {
            var saved = 0
            try {
                if (req == 1) {
                    cr.openOutputStream(target)?.use { out ->
                        if (textCopy != null) out.write(textCopy.toByteArray())
                        else cr.openInputStream(filesCopy[0])?.use { it.copyTo(out) }
                    }
                    saved = 1
                } else {
                    val tree = android.provider.DocumentsContract.buildDocumentUriUsingTree(target,
                        android.provider.DocumentsContract.getTreeDocumentId(target))
                    for (f in filesCopy) {
                        val doc = android.provider.DocumentsContract.createDocument(cr, tree,
                            cr.getType(f) ?: "application/octet-stream", nameOf(f)) ?: continue
                        cr.openOutputStream(doc)?.use { out -> cr.openInputStream(f)?.use { it.copyTo(out) } }
                        saved++
                    }
                }
            } catch (_: Throwable) {
            }
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(app, app.getString(R.string.saved_n, saved), Toast.LENGTH_SHORT).show()
            }
        }.start()
        finish()
    }
}

// ───────────────────────── Wi-Fi info ─────────────────────────
class WifiActivity : Activity() {
    private val h = Handler(Looper.getMainLooper())
    private lateinit var box: LinearLayout
    private var permBtn: android.widget.Button? = null

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val col = sahlScreen(getString(R.string.wifi_t))
        box = card()
        col.addSpaced(box)
        permBtn = sahlButton(getString(R.string.wifi_name_perm)) {
            requestPermissions(arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION), 3)
        }
        col.addView(permBtn)
        syncPermBtn()
    }

    private fun syncPermBtn() {
        val granted = checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        permBtn?.visibility = if (granted) View.GONE else View.VISIBLE
    }

    override fun onResume() {
        super.onResume()
        syncPermBtn()
        h.post(object : Runnable { override fun run() { draw(); h.postDelayed(this, 2000) } })
    }
    override fun onPause() { h.removeCallbacksAndMessages(null); super.onPause() }

    @Suppress("DEPRECATION")
    private fun draw() {
        val wm = applicationContext.getSystemService(WifiManager::class.java)
        val cm = getSystemService(ConnectivityManager::class.java)
        val net = cm.activeNetwork
        val caps = net?.let { cm.getNetworkCapabilities(it) }
        val lp = net?.let { cm.getLinkProperties(it) }
        val info = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) caps?.transportInfo as? android.net.wifi.WifiInfo else null)
            ?: wm.connectionInfo
        val hasWifiTransport = caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
        val connected = hasWifiTransport || (info != null && info.networkId != -1)
        val rows = ArrayList<Pair<Int, String>>()
        if (!connected || info == null) rows.add(R.string.wifi_status to getString(R.string.wifi_off))
        else {
            val ssid = info.ssid?.removeSurrounding("\"")?.takeUnless { it.isBlank() || it.equals("<unknown ssid>", true) } ?: "—"
            val bars = WifiManager.calculateSignalLevel(info.rssi, 5)
            val band = when (info.frequency) { in 2400..2500 -> "2.4 GHz"; in 4900..5900 -> "5 GHz"; in 5925..7125 -> "6 GHz"; else -> "${info.frequency} MHz" }
            rows.add(R.string.wifi_name to ssid)
            rows.add(R.string.wifi_signal to "${info.rssi} dBm  " + "▮".repeat(bars) + "▯".repeat(4 - bars.coerceAtMost(4)))
            rows.add(R.string.wifi_speed to "${info.linkSpeed} Mbps")
            rows.add(R.string.wifi_band to "$band  (${info.frequency} MHz)")
            if (Build.VERSION.SDK_INT >= 30) rows.add(R.string.wifi_standard to when (info.wifiStandard) {
                4 -> "Wi-Fi 4 (n)"; 5 -> "Wi-Fi 5 (ac)"; 6 -> "Wi-Fi 6 (ax)"; 7 -> "Wi-Fi 6E/7"; 8 -> "Wi-Fi 7 (be)"; else -> "—" })
        }
        lp?.linkAddresses?.firstOrNull { it.address is java.net.Inet4Address }?.let { rows.add(R.string.wifi_ip to it.address.hostAddress!!) }
        lp?.routes?.firstOrNull { it.isDefaultRoute && it.gateway != null }?.gateway?.hostAddress?.let { rows.add(R.string.wifi_gateway to it) }
        lp?.dnsServers?.takeIf { it.isNotEmpty() }?.let { rows.add(R.string.wifi_dns to it.joinToString(", ") { a -> a.hostAddress ?: "" }) }
        box.removeAllViews()
        for ((k, v) in rows) {
            box.addView(label(getString(k), 13f, R.color.sub))
            box.addView(label(v, 17f, bold = true).apply { setTextIsSelectable(true); setPadding(0, 0, 0, dp(8)) })
        }
    }
}

/** Picks photos from the gallery and hands them to the photo cleaner. */
class PickPhotosActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).setType("image/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), 4)
    }

    @Deprecated("Activity result API")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        if (res == RESULT_OK && data != null) {
            val list = ArrayList<Uri>()
            data.data?.let { list.add(it) }
            data.clipData?.let { cd -> for (i in 0 until cd.itemCount) cd.getItemAt(i).uri?.let { if (it !in list) list.add(it) } }
            startActivity(Intent(this, PhotoActivity::class.java).setAction(Intent.ACTION_SEND_MULTIPLE)
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, list).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }
        finish()
    }
}
