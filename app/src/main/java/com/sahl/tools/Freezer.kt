package com.sahl.tools

import android.app.Activity
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PersistableBundle
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.lang.reflect.Method
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper

// ───────────────────────── Shizuku shell ─────────────────────────
/** Runs shell commands (pm …) with Shizuku's permission. */
object Shell {
    fun ready() = WifiPasswords.state() == 2

    fun run(cmd: String, timeoutSec: Long = 10L): Pair<Int, String> = try {
        val m = Shizuku::class.java.getDeclaredMethod("newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java)
        m.isAccessible = true
        val p = m.invoke(null, arrayOf("sh", "-c", cmd), null, null) as Process
        val out = StringBuilder()
        val err = StringBuilder()
        val outThread = Thread {
            try { out.append(p.inputStream.bufferedReader().readText()) } catch (_: Throwable) {}
        }.apply { start() }
        val errThread = Thread {
            try { err.append(p.errorStream.bufferedReader().readText()) } catch (_: Throwable) {}
        }.apply { start() }
        val finished = p.waitFor(timeoutSec, java.util.concurrent.TimeUnit.SECONDS)
        if (!finished) {
            try { p.destroyForcibly() } catch (_: Throwable) {}
            -1 to "Command timed out"
        } else {
            outThread.join(2000)
            errThread.join(2000)
            p.exitValue() to (out.toString() + err.toString()).trim()
        }
    } catch (e: Throwable) { -1 to (e.cause ?: e).toString() }
}

enum class FreezeMode(val prefValue: String) {
    DISABLE("disable"),
    SUSPEND("suspend"),
    RESTRICT_BG("restrict_bg");

    companion object {
        fun fromPref(value: String?): FreezeMode = when (value) {
            SUSPEND.prefValue -> SUSPEND
            RESTRICT_BG.prefValue -> RESTRICT_BG
            else -> DISABLE
        }
    }
}

enum class AppFreezeState {
    DISABLED,
    SUSPENDED,
    RESTRICTED_BG,
    ACTIVE
}

// ───────────────────────── Freeze logic ─────────────────────────
object Freezer {
    private const val TAG = "Freezer"
    private const val PREF_FREEZE_LIST = "freezeList"
    private const val PREF_RESTRICTED_LIST = "restrictedPkgs"
    private const val PREF_FREEZE_MODE = "freezeMode"
    private const val BUTTON_ACTION_UNSUSPEND = 1

    @Volatile
    private var hiddenApiExempted = false

    private val safePkgRegex = Regex("^[a-zA-Z0-9._]+$")

    fun isSafePackageName(pkg: String): Boolean = pkg.isNotEmpty() && pkg.length <= 256 && safePkgRegex.matches(pkg)

    internal fun shortcutToken(c: Context): String {
        val p = Tools.prefs(c)
        p.getString("fr_shortcut_token", null)?.takeIf { it.length >= 16 }?.let { return it }
        val bytes = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        val tok = bytes.joinToString("") { "%02x".format(it) }
        p.edit().putString("fr_shortcut_token", tok).apply()
        return tok
    }

    /** Apps that must never be frozen or removed, or the phone could stop working. */
    val protectedPkgs = setOf("android", "com.android.systemui", "com.android.phone", "com.android.settings", "com.sahl.tools",
        "com.sahl.home", "moe.shizuku.privileged.api", "com.android.providers.settings", "com.android.shell", "com.android.packageinstaller",
        "com.google.android.packageinstaller", "com.android.permissioncontroller",
        "com.android.networkstack", "com.android.bluetooth", "com.android.nfc",
        "com.huawei.android.launcher", "com.hihonor.android.launcher", "com.google.android.apps.nexuslauncher",
        "com.sec.android.app.launcher", "com.miui.home", "com.android.launcher3", "com.oneplus.launcher", "com.oppo.launcher",
        "com.android.server.telecom", "com.android.inputmethod.latin")

    fun list(c: Context): MutableSet<String> = Tools.prefs(c).getStringSet(PREF_FREEZE_LIST, emptySet())!!.toMutableSet()
    fun save(c: Context, s: Set<String>) { Tools.prefs(c).edit().putStringSet(PREF_FREEZE_LIST, s).apply(); refreshTile(c) }

    fun restrictedList(c: Context): MutableSet<String> =
        Tools.prefs(c).getStringSet(PREF_RESTRICTED_LIST, emptySet())?.toMutableSet() ?: mutableSetOf()

    fun saveRestricted(c: Context, s: Set<String>) {
        Tools.prefs(c).edit().putStringSet(PREF_RESTRICTED_LIST, s).apply()
        refreshTile(c)
    }

    fun isDisabledOrSuspended(c: Context, pkg: String): Boolean = try {
        val st = c.packageManager.getApplicationEnabledSetting(pkg)
        st == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER ||
            st == PackageManager.COMPONENT_ENABLED_STATE_DISABLED ||
            (c.packageManager.getApplicationInfo(pkg, PackageManager.MATCH_DISABLED_COMPONENTS).flags and ApplicationInfo.FLAG_SUSPENDED) != 0
    } catch (_: Exception) { false }

    /** PackageManager-level frozen check (disabled or suspended); preserved for Debloat compatibility. */
    fun isFrozen(c: Context, pkg: String) = isDisabledOrSuspended(c, pkg)

    fun isBgRestricted(c: Context, pkg: String): Boolean = pkg in restrictedList(c)

    fun isHandled(c: Context, pkg: String): Boolean = isDisabledOrSuspended(c, pkg) || isBgRestricted(c, pkg)

    fun appState(c: Context, pkg: String): AppFreezeState = try {
        val pm = c.packageManager
        val st = pm.getApplicationEnabledSetting(pkg)
        when {
            st == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER ||
                st == PackageManager.COMPONENT_ENABLED_STATE_DISABLED -> AppFreezeState.DISABLED
            (pm.getApplicationInfo(pkg, PackageManager.MATCH_DISABLED_COMPONENTS).flags and ApplicationInfo.FLAG_SUSPENDED) != 0 ->
                AppFreezeState.SUSPENDED
            isBgRestricted(c, pkg) -> AppFreezeState.RESTRICTED_BG
            else -> AppFreezeState.ACTIVE
        }
    } catch (_: Exception) {
        if (isBgRestricted(c, pkg)) AppFreezeState.RESTRICTED_BG else AppFreezeState.ACTIVE
    }

    /** Long-press shortcuts on the Sahl Tools icon: Freeze all / Unfreeze all. */
    fun updateShortcuts(c: Context) = try {
        val sm = c.getSystemService(ShortcutManager::class.java)
        val tok = shortcutToken(c)
        sm.dynamicShortcuts = listOf("freeze" to R.string.fr_freeze_all, "unfreeze" to R.string.fr_unfreeze_all).map { (a, t) ->
            ShortcutInfo.Builder(c, "all_$a").setShortLabel(c.getString(t))
                .setIcon(Icon.createWithResource(c, if (a == "freeze") R.drawable.ic_freeze else R.drawable.ic_light))
                .setIntent(Intent(c, FreezeLaunchActivity::class.java).setAction(Intent.ACTION_VIEW).putExtra("all", a).putExtra("tok", tok)).build()
        }
    } catch (_: Exception) { }

    /** Puts a "Freeze all" or "Unfreeze all" button on the home screen. */
    fun pinAll(c: Context, action: String) = try {
        val tok = shortcutToken(c)
        c.getSystemService(ShortcutManager::class.java).requestPinShortcut(
            ShortcutInfo.Builder(c, "pin_all_$action").setShortLabel(c.getString(if (action == "freeze") R.string.fr_freeze_all else R.string.fr_unfreeze_all))
                .setIcon(Icon.createWithResource(c, if (action == "freeze") R.drawable.ic_freeze else R.drawable.ic_light))
                .setIntent(Intent(c, FreezeLaunchActivity::class.java).setAction(Intent.ACTION_VIEW).putExtra("all", action).putExtra("tok", tok)).build(), null)
    } catch (_: Exception) { false }

    /** Set by SahlApp so freezing can read settings from anywhere. */
    lateinit var app: Context

    fun freezeMode(c: Context = app): FreezeMode =
        FreezeMode.fromPref(Tools.prefs(c).getString(PREF_FREEZE_MODE, FreezeMode.DISABLE.prefValue))

    fun setFreezeMode(c: Context, mode: FreezeMode) {
        Tools.prefs(c).edit().putString(PREF_FREEZE_MODE, mode.prefValue).apply()
    }

    /** "disable" hides the app completely; "suspend" keeps its icon (greyed) and shows a message if opened. */
    fun suspendMode() = freezeMode() == FreezeMode.SUSPEND

    fun freezeCommands(pkg: String, mode: FreezeMode, protectedSet: Set<String> = protectedPkgs): List<String> {
        if (pkg.isBlank() || pkg in protectedSet) return emptyList()
        return when (mode) {
            FreezeMode.DISABLE -> listOf("pm disable-user --user 0 $pkg")
            FreezeMode.SUSPEND -> listOf("pm suspend --user 0 $pkg")
            FreezeMode.RESTRICT_BG -> listOf(
                "cmd appops set $pkg RUN_ANY_IN_BACKGROUND ignore",
                "cmd appops set $pkg RUN_IN_BACKGROUND ignore",
                "am force-stop $pkg"
            )
        }
    }

    fun unfreezeCommands(pkg: String, includePmEnableUnsuspend: Boolean = true): List<String> {
        if (pkg.isBlank()) return emptyList()
        val cmds = mutableListOf(
            "cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow",
            "cmd appops set $pkg RUN_IN_BACKGROUND allow"
        )
        if (includePmEnableUnsuspend) {
            cmds += "pm enable $pkg"
            cmds += "pm unsuspend --user 0 $pkg"
        }
        return cmds
    }

    private fun ensureHiddenApiBypass() {
        if (!hiddenApiExempted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            synchronized(this) {
                if (!hiddenApiExempted) {
                    HiddenApiBypass.addHiddenApiExemptions("")
                    hiddenApiExempted = true
                }
            }
        }
    }

    internal fun resolveSetPackagesSuspendedCall(
        methods: Array<Method>,
        suspendDialogInfoClass: Class<*>,
        pkg: String,
        suspended: Boolean,
        dialogInfo: Any?,
        callingPackage: String,
        userId: Int,
        persistableBundleClass: Class<*> = PersistableBundle::class.java
    ): Pair<Method, Array<Any?>>? {
        val strArr = Array<String>::class.java
        val boolPrim = java.lang.Boolean.TYPE
        val intPrim = java.lang.Integer.TYPE
        val strCls = String::class.java

        val sig7 = arrayOf<Class<*>>(
            strArr, boolPrim, persistableBundleClass, persistableBundleClass, suspendDialogInfoClass,
            strCls, intPrim
        )
        val sig9 = arrayOf<Class<*>>(
            strArr, boolPrim, persistableBundleClass, persistableBundleClass, suspendDialogInfoClass,
            intPrim, strCls, intPrim, intPrim
        )

        for (method in methods) {
            if (method.name != "setPackagesSuspendedAsUser") continue
            val params = method.parameterTypes
            if (params.contentEquals(sig9)) {
                return method to arrayOf(arrayOf(pkg), suspended, null, null, dialogInfo, 0, callingPackage, userId, userId)
            }
            if (params.contentEquals(sig7)) {
                return method to arrayOf(arrayOf(pkg), suspended, null, null, dialogInfo, callingPackage, userId)
            }
        }
        return null
    }

    internal fun isSuspendCallSucceeded(result: Any?, pkg: String): Boolean {
        val failed = result as? Array<*> ?: return false
        return failed.none { it == pkg }
    }

    private fun buildSuspendDialogInfo(): Any {
        val builderClass = Class.forName("android.content.pm.SuspendDialogInfo\$Builder")
        val builder = builderClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        builderClass.getMethod("setMessage", String::class.java).invoke(builder, "Paused by Sahl Tools")
        builderClass.getMethod("setNeutralButtonText", String::class.java).invoke(builder, "Unpause app")
        builderClass.getMethod("setNeutralButtonAction", java.lang.Integer.TYPE).invoke(builder, BUTTON_ACTION_UNSUSPEND)
        return builderClass.getMethod("build").invoke(builder)
            ?: throw IllegalStateException("SuspendDialogInfo.Builder.build returned null")
    }

    private fun setSuspendedViaBinder(pkg: String, suspended: Boolean): Boolean {
        ensureHiddenApiBypass()
        val rawBinder = SystemServiceHelper.getSystemService("package")
            ?: throw IllegalStateException("Package system service binder is null")
        val binder = ShizukuBinderWrapper(rawBinder)
        val iPackageManager = Class.forName("android.content.pm.IPackageManager\$Stub")
            .getMethod("asInterface", IBinder::class.java)
            .invoke(null, binder)
            ?: throw IllegalStateException("IPackageManager.Stub.asInterface returned null")

        val userId = android.os.Process.myUid() / 100000
        val callingPackage = if (Shizuku.getUid() == 0) "android" else "com.android.shell"
        val dialogInfoClass = Class.forName("android.content.pm.SuspendDialogInfo")
        val dialogInfo = if (suspended) buildSuspendDialogInfo() else null

        val (method, args) = resolveSetPackagesSuspendedCall(
            methods = iPackageManager.javaClass.methods,
            suspendDialogInfoClass = dialogInfoClass,
            pkg = pkg,
            suspended = suspended,
            dialogInfo = dialogInfo,
            callingPackage = callingPackage,
            userId = userId
        ) ?: throw NoSuchMethodException("No supported setPackagesSuspendedAsUser signature found")

        val result = method.invoke(iPackageManager, *args)
        return isSuspendCallSucceeded(result, pkg)
    }

    private fun setSuspended(pkg: String, suspended: Boolean): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                if (setSuspendedViaBinder(pkg, suspended)) return true
                Log.w(TAG, "Binder setPackagesSuspendedAsUser failed for $pkg (suspended=$suspended); falling back to shell")
            } catch (t: Throwable) {
                Log.w(TAG, "Binder setPackagesSuspendedAsUser threw for $pkg (suspended=$suspended); falling back to shell", t)
            }
        }
        val cmd = if (suspended) "pm suspend --user 0 $pkg" else "pm unsuspend --user 0 $pkg"
        return Shell.run(cmd).first == 0
    }

    fun freeze(pkg: String): Boolean {
        if (pkg in protectedPkgs) return false
        val mode = freezeMode()
        return when (mode) {
            FreezeMode.DISABLE -> {
                val ok = Shell.run(freezeCommands(pkg, mode).first()).first == 0
                if (ok && ::app.isInitialized) {
                    val r = restrictedList(app)
                    if (r.remove(pkg)) saveRestricted(app, r)
                }
                ok
            }
            FreezeMode.SUSPEND -> {
                val ok = setSuspended(pkg, true)
                if (ok && ::app.isInitialized) {
                    val r = restrictedList(app)
                    if (r.remove(pkg)) saveRestricted(app, r)
                }
                ok
            }
            FreezeMode.RESTRICT_BG -> {
                if (::app.isInitialized && isDisabledOrSuspended(app, pkg)) {
                    Shell.run("pm enable $pkg")
                    setSuspended(pkg, false)
                }
                val r1 = Shell.run("cmd appops set $pkg RUN_ANY_IN_BACKGROUND ignore").first
                val r2 = Shell.run("cmd appops set $pkg RUN_IN_BACKGROUND ignore").first
                Shell.run("am force-stop $pkg")
                val ok = r1 == 0 || r2 == 0
                if (ok && ::app.isInitialized) {
                    val r = restrictedList(app)
                    if (r.add(pkg)) saveRestricted(app, r)
                }
                ok
            }
        }
    }

    /** Undoes all freezing modes (appops, disable, suspend). */
    fun unfreeze(pkg: String): Boolean {
        val a1 = Shell.run("cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow").first
        val a2 = Shell.run("cmd appops set $pkg RUN_IN_BACKGROUND allow").first
        var e1 = -1
        var unsuspended = false
        if (!::app.isInitialized || isDisabledOrSuspended(app, pkg)) {
            e1 = Shell.run("pm enable $pkg").first
            unsuspended = setSuspended(pkg, false)
        }
        if (::app.isInitialized) {
            val r = restrictedList(app)
            if (r.remove(pkg)) saveRestricted(app, r)
        }
        return a1 == 0 || a2 == 0 || e1 == 0 || unsuspended
    }

    fun forceStopRestricted(c: Context): Int {
        var n = 0
        for (pkg in restrictedList(c)) {
            if (pkg !in protectedPkgs && Shell.run("am force-stop $pkg").first == 0) n++
        }
        return n
    }

    fun allFrozen(c: Context) = list(c).let { l -> l.isNotEmpty() && l.all { isHandled(c, it) } }

    /** Blocking: freeze every app in the list. Returns how many were frozen. */
    fun freezeAll(c: Context): Int {
        var n = 0
        val mode = freezeMode(c)
        for (p in list(c)) {
            val alreadyHandled = when (mode) {
                FreezeMode.RESTRICT_BG -> isBgRestricted(c, p) && !isDisabledOrSuspended(c, p)
                FreezeMode.DISABLE, FreezeMode.SUSPEND -> isDisabledOrSuspended(c, p)
            }
            if (!alreadyHandled && freeze(p)) n++
        }
        refreshTile(c)
        return n
    }

    fun unfreezeAll(c: Context): Int {
        var n = 0
        for (p in list(c)) if (isHandled(c, p) && unfreeze(p)) n++
        refreshTile(c)
        return n
    }

    fun refreshTile(c: Context) = try { TileService.requestListeningState(c, ComponentName(c, FreezeTile::class.java)) } catch (_: Exception) { }

    fun openOfflineFallback(c: Context, pkg: String) {
        val show = {
            Toast.makeText(c, R.string.fr_offline_fallback, Toast.LENGTH_SHORT).show()
            try {
                val i = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                c.startActivity(i)
            } catch (_: Exception) { }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) show()
        else Handler(Looper.getMainLooper()).post(show)
    }

    private fun launchDirectOnMain(c: Context, pkg: String) {
        val run = {
            val i = c.packageManager.getLaunchIntentForPackage(pkg)
            if (i == null) Toast.makeText(c, R.string.fr_no_launch, Toast.LENGTH_SHORT).show()
            else c.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            try {
                if (Tools.prefs(c).getBoolean("autoFreeze", true) && Shell.ready()) {
                    c.startForegroundService(Intent(c, AutoFreezeService::class.java))
                }
            } catch (_: Exception) { }
            refreshTile(c)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) run()
        else Handler(Looper.getMainLooper()).post(run)
    }

    /** Unfreezes (if needed) and opens an app; invokes [onComplete] on main thread when done. */
    fun launch(c: Context, pkg: String, onComplete: (() -> Unit)? = null) {
        if (!isSafePackageName(pkg)) { onComplete?.invoke(); return }
        if (!isDisabledOrSuspended(c, pkg)) {
            launchDirectOnMain(c, pkg)
            onComplete?.invoke()
            return
        }
        if (!Shell.ready()) {
            openOfflineFallback(c, pkg)
            onComplete?.invoke()
            return
        }
        Thread {
            unfreeze(pkg)
            Handler(Looper.getMainLooper()).post {
                launchDirectOnMain(c, pkg)
                onComplete?.invoke()
            }
        }.start()
    }

    /** Home-screen shortcut that unfreezes and opens the app in one tap. */
    fun pin(c: Context, pkg: String) {
        try {
            val pm = c.packageManager
            val ai = pm.getApplicationInfo(pkg, PackageManager.MATCH_DISABLED_COMPONENTS)
            val raw = pm.getApplicationIcon(ai)
            val d = raw.constantState?.newDrawable()?.mutate() ?: raw
            val bmp = Bitmap.createBitmap(144, 144, Bitmap.Config.ARGB_8888)
            d.setBounds(0, 0, 144, 144); d.draw(Canvas(bmp))
            val sm = c.getSystemService(ShortcutManager::class.java) ?: return
            sm.requestPinShortcut(ShortcutInfo.Builder(c, "freeze_$pkg")
                .setShortLabel(pm.getApplicationLabel(ai).toString().ifBlank { pkg }.take(20))
                .setIcon(Icon.createWithBitmap(bmp))
                .setIntent(Intent(c, FreezeLaunchActivity::class.java)
                    .setAction(Intent.ACTION_VIEW)
                    .putExtra("pkg", pkg)
                    .putExtra("tok", shortcutToken(c))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)).build(), null)
        } catch (_: Throwable) {
            Toast.makeText(c, R.string.fr_no_launch, Toast.LENGTH_SHORT).show()
        }
    }
}

/** Opened by home-screen shortcuts: stays alive until unfreeze completes so Android 14/15 BAL & FGS succeed. */
class FreezeLaunchActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val pkg = intent.getStringExtra("pkg")
        val all = intent.getStringExtra("all")
        val tok = intent.getStringExtra("tok")
        val c = applicationContext
        val validToken = tok != null && tok == Freezer.shortcutToken(c)
        when {
            pkg != null -> {
                if (!Freezer.isSafePackageName(pkg) || (!validToken && pkg !in Freezer.list(c))) {
                    finish()
                    return
                }
                // Keep this Activity alive while unfreeze runs so startActivity & startForegroundService succeed on API 34/35
                Freezer.launch(this, pkg) {
                    if (!isFinishing && !isDestroyed) finish()
                }
            }
            all == "freeze" || all == "unfreeze" -> {
                if (!validToken) {
                    finish()
                    return
                }
                if (!Shell.ready()) {
                    Toast.makeText(this, R.string.fr_need_shizuku_short, Toast.LENGTH_LONG).show()
                    finish()
                } else {
                    Thread {
                        val n = if (all == "freeze") Freezer.freezeAll(c) else Freezer.unfreezeAll(c)
                        Handler(Looper.getMainLooper()).post {
                            Toast.makeText(c, c.getString(if (all == "freeze") R.string.fr_done_freeze else R.string.fr_done_unfreeze, n), Toast.LENGTH_SHORT).show()
                            if (!isFinishing && !isDestroyed) finish()
                        }
                    }.start()
                }
            }
            else -> finish()
        }
    }
}

/** Quick Settings tile: freeze all / unfreeze all. */
class FreezeTile : TileService() {
    override fun onStartListening() = refresh()

    private fun refresh() {
        val t = qsTile ?: return
        t.state = if (Freezer.allFrozen(this)) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= 29) t.subtitle = getString(R.string.fr_tile_sub, Freezer.list(this).count { Freezer.isHandled(this, it) }, Freezer.list(this).size)
        t.updateTile()
    }

    override fun onClick() {
        if (!Shell.ready()) { Toast.makeText(this, R.string.fr_need_shizuku_short, Toast.LENGTH_LONG).show(); return }
        val freeze = when (Tools.prefs(this).getString("tileAction", "toggle")) {
            "freeze" -> true; "unfreeze" -> false; else -> !Freezer.allFrozen(this)
        }
        Thread {
            if (freeze) Freezer.freezeAll(this) else Freezer.unfreezeAll(this)
            Handler(Looper.getMainLooper()).post { refresh() }
        }.start()
    }
}

/** Auto-freeze: while an app from the list is unfrozen, refreeze it after screen turns off; force-stops restricted apps. */
class AutoFreezeService : Service() {
    private val h = Handler(Looper.getMainLooper())
    private fun charging() = getSystemService(android.os.BatteryManager::class.java).isCharging
    private val job = Runnable {
        if (Tools.prefs(this).getBoolean("skipCharging", false) && charging()) return@Runnable   // try again when unplugged
        Thread {
            if (Shell.ready()) {
                Freezer.freezeAll(this)
                Freezer.forceStopRestricted(this)
            }
            h.post { stopSelf() }
        }.start()
    }
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                Intent.ACTION_SCREEN_OFF -> { h.removeCallbacks(job); h.postDelayed(job, Tools.prefs(c).getInt("freezeDelay", 1) * 60_000L) }
                Intent.ACTION_SCREEN_ON -> h.removeCallbacks(job)
                Intent.ACTION_POWER_DISCONNECTED -> if (!getSystemService(android.os.PowerManager::class.java).isInteractive) {
                    h.removeCallbacks(job); h.postDelayed(job, Tools.prefs(c).getInt("freezeDelay", 1) * 60_000L)
                }
            }
        }
    }

    override fun onBind(i: Intent?): android.os.IBinder? = null

    private var receiverRegistered = false

    override fun onCreate() {
        super.onCreate()
        val f = IntentFilter().apply { addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_POWER_DISCONNECTED) }
        try {
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, f, Context.RECEIVER_EXPORTED) else registerReceiver(receiver, f)
            receiverRegistered = true
        } catch (_: Throwable) {}
    }

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        Tools.foreground(this, Tools.SCREEN, 15, title = getString(R.string.fr_auto_running), icon = R.drawable.ic_sahl_notif_freeze)
        if (i?.action == "stop") {
            h.removeCallbacks(job)
            stopSelf()
            return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        h.removeCallbacksAndMessages(null)
        if (receiverRegistered) {
            receiverRegistered = false
            try { unregisterReceiver(receiver) } catch (_: Throwable) {}
        }
        super.onDestroy()
    }
}

// ───────────────────────── Shared Shizuku gate ─────────────────────────
/** Shows "start Shizuku" / "allow" cards; returns true when ready. */
fun Activity.shizukuGate(col: LinearLayout, explain: Int): Boolean {
    when (WifiPasswords.state()) {
        0 -> col.addSpaced(card().apply {
            addView(label(getString(explain), 15f, R.color.sub))
            addView(sahlButton(getString(R.string.wpass_open_shizuku)) {
                packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")?.let { startActivity(it) }
                    ?: openLink("https://shizuku.rikka.app/download/")
            })
        })
        1 -> col.addSpaced(card().apply {
            addView(label(getString(R.string.fr_allow), 15f, R.color.sub))
            addView(sahlButton(getString(R.string.wpass_allow)) { try { Shizuku.requestPermission(8) } catch (_: Throwable) { } })
        })
        else -> return true
    }
    return false
}

// ───────────────────────── Freezer screen ─────────────────────────
class FreezerActivity : Activity() {
    private lateinit var col: LinearLayout
    private var query = ""
    private var settingsExpanded = false
    private val listener = Shizuku.OnRequestPermissionResultListener { _, r -> runOnUiThread { if (r == PackageManager.PERMISSION_GRANTED) draw() } }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.bg))
        }
        col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(32))
        }
        val sv = ScrollView(this).apply {
            clipToPadding = false
            addView(col)
        }
        root.addView(sv, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        root.applySafeInsets(includeIme = true)
        try { Shizuku.addRequestPermissionResultListener(listener) } catch (_: Throwable) { }
    }

    override fun onDestroy() { try { Shizuku.removeRequestPermissionResultListener(listener) } catch (_: Throwable) { }; super.onDestroy() }
    override fun onResume() { super.onResume(); draw() }

    private fun draw() {
        col.removeAllViews()
        Freezer.updateShortcuts(this)

        val shizukuState = WifiPasswords.state()
        val pm = packageManager
        val list = Freezer.list(this).filter {
            try { pm.getApplicationInfo(it, PackageManager.MATCH_DISABLED_COMPONENTS); true } catch (_: Exception) { false }
        }
        val frozenCount = list.count { Freezer.isHandled(this, it) }

        // 1. Header: Title + Shizuku status badge
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(12))
        }
        header.addView(label(getString(R.string.fr_t), 26f, R.color.emerald, true), LinearLayout.LayoutParams(0, -2, 1f))
        val statusBadge = label(
            getString(if (shizukuState == 2) R.string.fr_shizuku_connected else R.string.fr_shizuku_offline),
            12f,
            R.color.card,
            true
        ).apply {
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(if (shizukuState == 2) getColor(R.color.ok) else 0xFFD49B1A.toInt())
            }
            if (shizukuState != 2) {
                setOnClickListener { openOrAllowShizuku(shizukuState) }
            }
        }
        header.addView(statusBadge)
        col.addView(header)

        // Compact offline/permission banner if Shizuku is not ready (non-blocking)
        if (shizukuState != 2) {
            col.addSpaced(card().apply {
                background = GradientDrawable().apply {
                    cornerRadius = dp(20).toFloat()
                    setColor(getColor(R.color.card))
                    setStroke(dp(1), 0xFFD49B1A.toInt())
                }
                val r = LinearLayout(this@FreezerActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                r.addView(
                    label(getString(if (shizukuState == 1) R.string.fr_allow else R.string.fr_need_shizuku_short), 13f, R.color.sub),
                    LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) }
                )
                r.addView(
                    label(getString(if (shizukuState == 1) R.string.wpass_allow else R.string.wpass_open_shizuku), 12.5f, R.color.emerald, true).apply {
                        setPadding(dp(12), dp(7), dp(12), dp(7))
                        background = rounded(R.color.tonal, 14)
                        setOnClickListener { openOrAllowShizuku(shizukuState) }
                    }
                )
                addView(r)
            })
        }

        // 2. Top Summary Card
        col.addSpaced(card().apply {
            val topRow = LinearLayout(this@FreezerActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            topRow.addView(
                label(getString(R.string.fr_summary_compact, frozenCount, list.size), 18f, R.color.text, true),
                LinearLayout.LayoutParams(0, -2, 1f)
            )
            topRow.addView(
                label("＋ " + getString(R.string.fr_add_short), 13f, R.color.emerald, true).apply {
                    setPadding(dp(12), dp(7), dp(12), dp(7))
                    background = rounded(R.color.tonal, 16)
                    setOnClickListener { startActivity(Intent(this@FreezerActivity, AppPickerActivity::class.java)) }
                }
            )
            addView(topRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

            val pillRow = LinearLayout(this@FreezerActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val freezeAllPill = label("❄  " + getString(R.string.fr_freeze_all_short), 14f, R.color.card, true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(11), dp(10), dp(11))
                background = rounded(R.color.emerald, 24)
                setOnClickListener {
                    if (!Shell.ready()) Toast.makeText(this@FreezerActivity, R.string.fr_need_shizuku_short, Toast.LENGTH_SHORT).show()
                    else work { Freezer.freezeAll(this@FreezerActivity) }
                }
            }
            val unfreezeAllPill = label("☀  " + getString(R.string.fr_unfreeze_all_short), 14f, R.color.emerald, true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(11), dp(10), dp(11))
                background = GradientDrawable().apply {
                    cornerRadius = dp(24).toFloat()
                    setColor(Color.TRANSPARENT)
                    setStroke(dp(1), getColor(R.color.emerald))
                }
                setOnClickListener {
                    if (!Shell.ready()) Toast.makeText(this@FreezerActivity, R.string.fr_need_shizuku_short, Toast.LENGTH_SHORT).show()
                    else work { Freezer.unfreezeAll(this@FreezerActivity) }
                }
            }
            pillRow.addView(freezeAllPill, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
            pillRow.addView(unfreezeAllPill, LinearLayout.LayoutParams(0, -2, 1f))
            addView(pillRow)
        })

        // 3. Collapsible "Settings & Shortcuts" Card (collapsed by default)
        col.addSpaced(buildSettingsCard())

        if (list.isEmpty()) {
            col.addView(label(getString(R.string.fr_empty), 15f, R.color.sub))
            return
        }

        // 4. Search Bar & Compact App List Cards
        val holder = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val cards = list.sortedBy { appName(it).lowercase() }.map { pkg -> (appName(pkg) + " " + pkg).lowercase() to appCard(pkg) }

        val searchBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(getColor(R.color.card))
                setStroke(dp(1), getColor(R.color.line))
            }
            setPadding(dp(14), dp(4), dp(14), dp(4))
        }
        searchBox.addView(EditText(this).apply {
            hint = getString(R.string.fr_search)
            typeface = sahlFont()
            textSize = 14.5f
            setTextColor(getColor(R.color.text))
            setHintTextColor(getColor(R.color.sub))
            background = null
            setSingleLine()
            setText(query)
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(e: Editable?) {
                    query = e.toString().lowercase()
                    for ((t, v) in cards) v.visibility = if (query.isBlank() || t.contains(query)) View.VISIBLE else View.GONE
                }
                override fun beforeTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) {}
                override fun onTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) {}
            })
        }, LinearLayout.LayoutParams(-1, -2))
        col.addSpaced(searchBox)

        for ((t, v) in cards) {
            holder.addSpaced(v)
            if (query.isNotBlank() && !t.contains(query)) v.visibility = View.GONE
        }
        col.addView(holder)
    }

    private fun openOrAllowShizuku(state: Int) {
        if (state == 1) {
            try { Shizuku.requestPermission(8) } catch (_: Throwable) { }
        } else {
            packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")?.let { startActivity(it) }
                ?: openLink("https://shizuku.rikka.app/download/")
        }
    }

    private fun buildSettingsCard(): LinearLayout = card().apply {
        val p = Tools.prefs(this@FreezerActivity)
        val headerRow = LinearLayout(this@FreezerActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(label(getString(R.string.fr_settings_title), 16f, R.color.text, true), LinearLayout.LayoutParams(0, -2, 1f))
        val chevron = label(if (settingsExpanded) "▴" else "▾", 15f, R.color.emerald, true)
        headerRow.addView(chevron)
        addView(headerRow)

        val body = LinearLayout(this@FreezerActivity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (settingsExpanded) View.VISIBLE else View.GONE
            setPadding(0, dp(12), 0, 0)
        }
        headerRow.setOnClickListener {
            settingsExpanded = !settingsExpanded
            body.visibility = if (settingsExpanded) View.VISIBLE else View.GONE
            chevron.text = if (settingsExpanded) "▴" else "▾"
        }

        // Auto-freeze switch
        val autoLabel = label(getString(R.string.fr_auto, p.getInt("freezeDelay", 1)), 14f, R.color.text)
        val autoSwitch = Switch(this@FreezerActivity).apply {
            isChecked = p.getBoolean("autoFreeze", true)
            setOnCheckedChangeListener { _, on -> p.edit().putBoolean("autoFreeze", on).apply() }
        }
        val autoRow = LinearLayout(this@FreezerActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(6))
        }
        autoRow.addView(autoLabel, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        autoRow.addView(autoSwitch)
        body.addView(autoRow)

        // Wait-time chips (0 / 1 / 5 / 15 / 30m)
        val delays = listOf(0, 1, 5, 15, 30)
        val delayRow = LinearLayout(this@FreezerActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        val delayChips = mutableMapOf<Int, TextView>()
        fun refreshDelayChips(selected: Int) {
            autoLabel.text = getString(R.string.fr_auto, selected)
            for ((d, tv) in delayChips) {
                val active = d == selected
                tv.setTextColor(getColor(if (active) R.color.card else R.color.sub))
                tv.background = rounded(if (active) R.color.emerald else R.color.tonal, 12)
            }
        }
        for ((idx, d) in delays.withIndex()) {
            val chip = label("${d}m", 12.5f, R.color.sub, true).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, dp(6))
                setOnClickListener {
                    p.edit().putInt("freezeDelay", d).apply()
                    refreshDelayChips(d)
                }
            }
            delayChips[d] = chip
            delayRow.addView(chip, LinearLayout.LayoutParams(0, -2, 1f).apply {
                if (idx < delays.lastIndex) marginEnd = dp(6)
            })
        }
        refreshDelayChips(p.getInt("freezeDelay", 1))
        body.addView(delayRow)

        // Skip while charging switch
        val chargeRow = LinearLayout(this@FreezerActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(10))
        }
        chargeRow.addView(label(getString(R.string.fr_skip_charging), 14f, R.color.text), LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        chargeRow.addView(Switch(this@FreezerActivity).apply {
            isChecked = p.getBoolean("skipCharging", false)
            setOnCheckedChangeListener { _, on -> p.edit().putBoolean("skipCharging", on).apply() }
        })
        body.addView(chargeRow)

        // Freezing method segmented chips (Disable | Suspend | Restrict Bg)
        body.addView(label(getString(R.string.fr_mode_title), 13f, R.color.sub, true).apply {
            setPadding(0, dp(2), 0, dp(6))
        })
        val segContainer = LinearLayout(this@FreezerActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            background = rounded(R.color.tonal, 14)
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        val modeHelp = label("", 12f, R.color.sub).apply { setPadding(0, dp(6), 0, dp(10)) }
        val modeChips = linkedMapOf<FreezeMode, TextView>()
        fun refreshModeSegments(selected: FreezeMode) {
            for ((m, tv) in modeChips) {
                val active = m == selected
                tv.setTextColor(getColor(if (active) R.color.card else R.color.sub))
                tv.background = if (active) rounded(R.color.emerald, 11) else null
            }
            modeHelp.text = getString(
                if (selected == FreezeMode.RESTRICT_BG) R.string.fr_mode_help_restrict else R.string.fr_mode_help
            )
        }
        val modeOptions = listOf(
            FreezeMode.DISABLE to R.string.fr_mode_disable,
            FreezeMode.SUSPEND to R.string.fr_mode_suspend,
            FreezeMode.RESTRICT_BG to R.string.fr_mode_restrict_bg
        )
        for ((mode, strRes) in modeOptions) {
            val seg = label(getString(strRes), 12.5f, R.color.sub, true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(6), dp(8), dp(6), dp(8))
                setOnClickListener {
                    Freezer.setFreezeMode(this@FreezerActivity, mode)
                    refreshModeSegments(mode)
                }
            }
            modeChips[mode] = seg
            segContainer.addView(seg, LinearLayout.LayoutParams(0, -2, 1f))
        }
        refreshModeSegments(Freezer.freezeMode(this@FreezerActivity))
        body.addView(segContainer)
        body.addView(modeHelp)

        // Quick Settings tile action + Add tile
        val tileBtn = label("", 12.5f, R.color.emerald, true).apply {
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = rounded(R.color.tonal, 12)
        }
        fun refreshTileBtn() {
            val actionRes = when (p.getString("tileAction", "toggle")) {
                "freeze" -> R.string.fr_tile_freeze
                "unfreeze" -> R.string.fr_tile_unfreeze
                else -> R.string.fr_tile_toggle
            }
            tileBtn.text = getString(R.string.fr_tile_action, getString(actionRes))
        }
        refreshTileBtn()
        tileBtn.setOnClickListener {
            val next = when (p.getString("tileAction", "toggle")) {
                "toggle" -> "freeze"
                "freeze" -> "unfreeze"
                else -> "toggle"
            }
            p.edit().putString("tileAction", next).apply()
            refreshTileBtn()
        }
        body.addView(tileBtn, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        val addTileBtn = label(getString(R.string.add_tile), 12.5f, R.color.emerald, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = rounded(R.color.tonal, 12)
            setOnClickListener { addQuickTile(FreezeTile::class.java, R.string.fr_t, R.drawable.ic_freeze) }
        }
        body.addView(addTileBtn, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        // Home buttons
        val homeRow = LinearLayout(this@FreezerActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        homeRow.addView(
            label("❄  " + getString(R.string.fr_pin_freeze), 12f, R.color.emerald, true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(8), dp(8), dp(8))
                background = rounded(R.color.tonal, 12)
                setOnClickListener { Freezer.pinAll(this@FreezerActivity, "freeze") }
            },
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) }
        )
        homeRow.addView(
            label("☀  " + getString(R.string.fr_pin_unfreeze), 12f, R.color.emerald, true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(8), dp(8), dp(8))
                background = rounded(R.color.tonal, 12)
                setOnClickListener { Freezer.pinAll(this@FreezerActivity, "unfreeze") }
            },
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        body.addView(homeRow)
        addView(body)
    }

    private fun appName(pkg: String) = try {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, PackageManager.MATCH_DISABLED_COMPONENTS)).toString()
    } catch (_: Exception) { pkg }

    private fun appCard(pkg: String) = card().apply {
        val pm = packageManager
        val state = Freezer.appState(this@FreezerActivity, pkg)
        val isPmFrozen = state == AppFreezeState.DISABLED || state == AppFreezeState.SUSPENDED
        val isHandled = state != AppFreezeState.ACTIVE

        // Row 1: App icon, name, compact status chip
        val row1 = LinearLayout(this@FreezerActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        row1.addView(ImageView(this@FreezerActivity).apply {
            setImageDrawable(try { pm.getApplicationIcon(pm.getApplicationInfo(pkg, PackageManager.MATCH_DISABLED_COMPONENTS)) } catch (_: Exception) { null })
            alpha = if (isPmFrozen) 0.4f else 1f
            if (isPmFrozen) colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })
        }, LinearLayout.LayoutParams(dp(38), dp(38)))

        row1.addView(
            label(appName(pkg), 15.5f, R.color.text, true).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginStart = dp(12)
                marginEnd = dp(8)
            }
        )

        val (chipTextRes, chipBgColor, chipTextColor) = when (state) {
            AppFreezeState.DISABLED -> Triple(R.string.fr_status_disabled, getColor(R.color.tonal), getColor(R.color.emerald))
            AppFreezeState.SUSPENDED -> Triple(R.string.fr_status_suspended, 0x33D49B1A, 0xFFD49B1A.toInt())
            AppFreezeState.RESTRICTED_BG -> Triple(R.string.fr_status_restricted_bg, getColor(R.color.tonal), getColor(R.color.ok))
            AppFreezeState.ACTIVE -> Triple(R.string.fr_status_active, getColor(R.color.tonal), getColor(R.color.sub))
        }
        val statusChip = label(getString(chipTextRes), 11.5f, R.color.sub, true).apply {
            setTextColor(chipTextColor)
            setPadding(dp(9), dp(4), dp(9), dp(4))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(chipBgColor)
            }
        }
        row1.addView(statusChip)
        row1.setOnClickListener { Freezer.launch(this@FreezerActivity, pkg) }
        addView(row1)

        // Row 2: Open pill, Unfreeze/Freeze tonal button, Home shortcut & Remove icon buttons
        val row2 = LinearLayout(this@FreezerActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val openPill = label(getString(R.string.fr_open), 13f, R.color.card, true).apply {
            setPadding(dp(16), dp(7), dp(16), dp(7))
            background = rounded(R.color.emerald, 16)
            setOnClickListener { Freezer.launch(this@FreezerActivity, pkg) }
        }
        val toggleBtn = label(getString(if (isHandled) R.string.fr_unfreeze else R.string.fr_freeze), 13f, R.color.emerald, true).apply {
            setPadding(dp(14), dp(7), dp(14), dp(7))
            background = rounded(R.color.tonal, 16)
            setOnClickListener {
                if (isHandled) {
                    if (!Shell.ready()) {
                        if (isPmFrozen) Freezer.openOfflineFallback(this@FreezerActivity, pkg)
                        else Toast.makeText(this@FreezerActivity, R.string.fr_need_shizuku_short, Toast.LENGTH_SHORT).show()
                    } else {
                        work { Freezer.unfreeze(pkg) }
                    }
                } else {
                    if (!Shell.ready()) Toast.makeText(this@FreezerActivity, R.string.fr_need_shizuku_short, Toast.LENGTH_SHORT).show()
                    else work { Freezer.freeze(pkg) }
                }
            }
        }
        val shortcutBtn = ImageView(this@FreezerActivity).apply {
            setImageResource(R.drawable.ic_add)
            setColorFilter(getColor(R.color.emerald))
            background = rounded(R.color.tonal, 17)
            setPadding(dp(7), dp(7), dp(7), dp(7))
            contentDescription = getString(R.string.fr_shortcut)
            setOnClickListener { Freezer.pin(this@FreezerActivity, pkg) }
        }
        val removeBtn = ImageView(this@FreezerActivity).apply {
            setImageResource(R.drawable.ic_close)
            setColorFilter(getColor(R.color.danger))
            background = rounded(R.color.tonal, 17)
            setPadding(dp(7), dp(7), dp(7), dp(7))
            contentDescription = getString(R.string.fr_remove)
            setOnClickListener {
                val s = Freezer.list(this@FreezerActivity)
                s.remove(pkg)
                Freezer.save(this@FreezerActivity, s)
                if (isHandled && Shell.ready()) {
                    work { Freezer.unfreeze(pkg) }
                } else {
                    if (isHandled) {
                        val r = Freezer.restrictedList(this@FreezerActivity)
                        if (r.remove(pkg)) Freezer.saveRestricted(this@FreezerActivity, r)
                    }
                    draw()
                }
            }
        }

        row2.addView(openPill, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
        row2.addView(toggleBtn)
        row2.addView(View(this@FreezerActivity), LinearLayout.LayoutParams(0, 1, 1f))
        row2.addView(shortcutBtn, LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginEnd = dp(8) })
        row2.addView(removeBtn, LinearLayout.LayoutParams(dp(34), dp(34)))
        addView(row2)
    }

    private fun work(f: () -> Unit) = Thread {
        f()
        runOnUiThread { if (!isFinishing && !isDestroyed) draw() }
    }.start()
}

/** Pick apps to add to the freeze list. */
class AppPickerActivity : Activity() {
    private lateinit var list: LinearLayout
    private var apps: List<ApplicationInfo> = emptyList()
    private var showSystem = false

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val col = sahlScreen(getString(R.string.fr_add))
        val search = EditText(this).apply {
            hint = getString(R.string.launcher_search); typeface = sahlFont(); setTextColor(getColor(R.color.text)); setSingleLine()
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) = show(s.toString())
                override fun beforeTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        }
        col.addView(search, LinearLayout.LayoutParams(-1, -2))
        col.addView(Switch(this).apply {
            text = getString(R.string.fr_show_system); typeface = sahlFont(); setTextColor(getColor(R.color.text))
            setOnCheckedChangeListener { _, on -> showSystem = on; show(search.text.toString()) }
        })
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(list)
        list.addView(label(getString(R.string.working), 14f, R.color.sub))
        Thread {
            val a = packageManager.getInstalledApplications(PackageManager.MATCH_DISABLED_COMPONENTS)
                .filter { it.packageName !in Freezer.protectedPkgs }
                .sortedBy { packageManager.getApplicationLabel(it).toString().lowercase() }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                apps = a
                show(search.text?.toString().orEmpty())
            }
        }.start()
    }

    private fun show(q: String) {
        list.removeAllViews()
        val chosen = Freezer.list(this)
        val pm = packageManager
        for (a in apps.filter { (showSystem || isUser(it)) && (q.isBlank() || pm.getApplicationLabel(it).contains(q, true) || it.packageName.contains(q, true)) }.take(200)) {
            val box = android.widget.CheckBox(this).apply {
                isChecked = a.packageName in chosen; text = pm.getApplicationLabel(a); typeface = sahlFont(); textSize = 15f
                setTextColor(getColor(R.color.text))
                setOnCheckedChangeListener { _, on ->
                    val s = Freezer.list(this@AppPickerActivity); if (on) s.add(a.packageName) else s.remove(a.packageName)
                    Freezer.save(this@AppPickerActivity, s)
                }
            }
            val r = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(4), 0, dp(4)) }
            r.addView(ImageView(this).apply { setImageDrawable(pm.getApplicationIcon(a)) }, LinearLayout.LayoutParams(dp(32), dp(32)))
            r.addView(box)
            list.addView(r)
        }
    }

    private fun isUser(i: ApplicationInfo) = i.flags and ApplicationInfo.FLAG_SYSTEM == 0
}
