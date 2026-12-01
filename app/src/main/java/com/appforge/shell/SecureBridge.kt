package com.appforge.shell

import android.app.Activity
import android.app.role.RoleManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Build
import android.os.Process
import android.provider.Settings
import android.util.Base64
import android.webkit.WebView
import android.app.AppOpsManager
import android.app.PendingIntent
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.graphics.Color
import android.hardware.input.InputManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.view.InputDevice
import android.widget.RemoteViews
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors

class BridgeError(val code: String, msg: String) : Exception(msg)

object SecureBridge {
    const val ORIGIN = "https://appassets.androidplatform.net"
    private val io = Executors.newSingleThreadExecutor()
    @Volatile private var replyProxy: JavaScriptReplyProxy? = null
    private var hostActivity: Activity? = null

    /** Pushes an unsolicited event to the page: NativeBridge.on(name, cb). */
    fun emit(name: String, data: Any?) {
        val a = hostActivity ?: return
        val r = replyProxy ?: return
        val msg = JSONObject().put("event", name).put("data", data ?: JSONObject.NULL).toString()
        a.runOnUiThread { try { r.postMessage(msg) } catch (_: Exception) {} }
    }

    /** Returns false when this WebView is too old for origin-restricted messaging (the bridge is then simply absent). */
    fun install(activity: Activity, web: WebView, native: JSONObject): Boolean {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return false
        val mods = native.optJSONObject("modules") ?: JSONObject()
        val store = if (mods.optBoolean("store")) StoreModule(activity.applicationContext) else null
        val launcher = if (mods.optBoolean("launcher")) LauncherModule(activity) else null
        val context = if (mods.optBoolean("context")) ContextModule(activity) else null
        val focus = if (mods.optBoolean("focus")) FocusModule(activity) else null
        val widgets = if (mods.optBoolean("widgets")) WidgetsModule(activity.applicationContext) else null
        hostActivity = activity
        WebViewCompat.addWebMessageListener(web, "__afBridge", setOf(ORIGIN)) { _, message, sourceOrigin, isMainFrame, reply ->
            // Defence in depth: the allow-list already filters, but never trust iframes or other origins.
            if (sourceOrigin.toString() != ORIGIN || !isMainFrame) return@addWebMessageListener
            val raw = message.data ?: return@addWebMessageListener
            replyProxy = reply
            io.execute {
                var id = ""
                val out = JSONObject()
                try {
                    if (raw.length > 2_000_000) throw BridgeError("E_TOO_LARGE", "Message is over 2 MB")
                    val req = JSONObject(raw)
                    id = req.optString("id")
                    if (id.isEmpty() || id.length > 64) throw BridgeError("E_INVALID_ARGS", "Missing call id")
                    val module = req.optString("module")
                    val method = req.optString("method")
                    val args = req.optJSONObject("args") ?: JSONObject()
                    val result: Any? = when (module) {
                        "bridge" -> if (method == "info") JSONObject().put("version", 1).put("sdk", Build.VERSION.SDK_INT)
                            .put("modules", JSONArray().apply { if (store != null) put("storage"); if (launcher != null) put("launcher"); if (context != null) put("context"); if (focus != null) put("focus"); if (widgets != null) put("widgets") })
                            else throw BridgeError("E_UNKNOWN_METHOD", "bridge." + method)
                        "storage" -> (store ?: throw BridgeError("E_MODULE_DISABLED", "The storage module is not enabled in this app")).call(method, args)
                        "launcher" -> (launcher ?: throw BridgeError("E_MODULE_DISABLED", "The launcher module is not enabled in this app")).call(method, args)
                        "context" -> (context ?: throw BridgeError("E_MODULE_DISABLED", "The context module is not enabled in this app")).call(method, args)
                        "focus" -> (focus ?: throw BridgeError("E_MODULE_DISABLED", "The focus module is not enabled in this app")).call(method, args)
                        "widgets" -> (widgets ?: throw BridgeError("E_MODULE_DISABLED", "The widgets module is not enabled in this app")).call(method, args)
                        else -> throw BridgeError("E_UNKNOWN_MODULE", "Unknown module: " + module)
                    }
                    out.put("id", id).put("ok", true).put("result", result ?: JSONObject.NULL)
                } catch (e: BridgeError) {
                    out.put("id", id).put("ok", false).put("code", e.code).put("message", e.message)
                } catch (e: org.json.JSONException) {
                    out.put("id", id).put("ok", false).put("code", "E_INVALID_ARGS").put("message", e.message)
                } catch (e: Exception) {
                    out.put("id", id).put("ok", false).put("code", "E_INTERNAL").put("message", e.message ?: e.javaClass.simpleName)
                }
                activity.runOnUiThread { try { reply.postMessage(out.toString()) } catch (_: Exception) {} }
            }
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            val js = try { activity.assets.open("appforge/native.js").bufferedReader().use { it.readText() } } catch (e: Exception) { "" }
            if (js.isNotBlank()) WebViewCompat.addDocumentStartJavaScript(web, js, setOf(ORIGIN))
        }
        return true
    }
}

/** Generic on-device store: collections of JSON values keyed by id. SQLite in the app's private data, kept across app updates. */
class StoreModule(ctx: Context) : SQLiteOpenHelper(ctx, "appforge_store.db", null, 1) {
    private val nameRe = Regex("^[A-Za-z0-9_.-]{1,64}$")

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE items (collection TEXT NOT NULL, id TEXT NOT NULL, value TEXT NOT NULL, updated_at INTEGER NOT NULL, PRIMARY KEY(collection, id))")
        db.execSQL("CREATE INDEX idx_items_updated ON items(collection, updated_at)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

    private fun col(a: JSONObject): String {
        val c = a.optString("collection")
        if (!nameRe.matches(c)) throw BridgeError("E_INVALID_ARGS", "collection must be 1-64 letters, digits, _ . or -")
        return c
    }
    private fun key(a: JSONObject): String {
        val k = a.optString("id")
        if (k.isEmpty() || k.length > 200) throw BridgeError("E_INVALID_ARGS", "id must be 1-200 characters")
        return k
    }
    private fun encode(a: JSONObject): String {
        if (!a.has("value") || a.isNull("value")) throw BridgeError("E_INVALID_ARGS", "value is required")
        val s = JSONObject().put("v", a.get("value")).toString()
        if (s.length > 1_000_000) throw BridgeError("E_TOO_LARGE", "value is over 1 MB")
        return s
    }
    private fun decode(s: String): Any = JSONObject(s).get("v")

    private fun put(db: SQLiteDatabase, c: String, k: String, v: String, now: Long) {
        val cv = ContentValues()
        cv.put("collection", c); cv.put("id", k); cv.put("value", v); cv.put("updated_at", now)
        db.insertWithOnConflict("items", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun call(method: String, a: JSONObject): Any? = when (method) {
        "put" -> {
            val now = System.currentTimeMillis()
            put(writableDatabase, col(a), key(a), encode(a), now)
            JSONObject().put("id", a.optString("id")).put("updatedAt", now)
        }
        "get" -> readableDatabase.rawQuery("SELECT value, updated_at FROM items WHERE collection=? AND id=?", arrayOf(col(a), key(a))).use { cur ->
            if (cur.moveToFirst()) JSONObject().put("value", decode(cur.getString(0))).put("updatedAt", cur.getLong(1)) else null
        }
        "list" -> {
            val limit = a.optInt("limit", 100).coerceIn(1, 500)
            val offset = a.optInt("offset", 0).coerceAtLeast(0)
            val since = a.optLong("since", 0L)
            val arr = JSONArray()
            readableDatabase.rawQuery(
                "SELECT id, value, updated_at FROM items WHERE collection=? AND updated_at>=? ORDER BY updated_at DESC LIMIT ? OFFSET ?",
                arrayOf(col(a), since.toString(), limit.toString(), offset.toString())
            ).use { cur -> while (cur.moveToNext()) arr.put(JSONObject().put("id", cur.getString(0)).put("value", decode(cur.getString(1))).put("updatedAt", cur.getLong(2))) }
            arr
        }
        "remove" -> writableDatabase.delete("items", "collection=? AND id=?", arrayOf(col(a), key(a))) > 0
        "clear" -> writableDatabase.delete("items", "collection=?", arrayOf(col(a)))
        "collections" -> {
            val arr = JSONArray()
            readableDatabase.rawQuery("SELECT collection, COUNT(*) FROM items GROUP BY collection ORDER BY collection", null)
                .use { cur -> while (cur.moveToNext()) arr.put(JSONObject().put("name", cur.getString(0)).put("count", cur.getInt(1))) }
            arr
        }
        "batch" -> {
            val ops = a.optJSONArray("ops") ?: throw BridgeError("E_INVALID_ARGS", "ops must be an array")
            if (ops.length() > 500) throw BridgeError("E_TOO_LARGE", "At most 500 operations per batch")
            val db = writableDatabase
            val now = System.currentTimeMillis()
            db.beginTransaction()
            try {
                for (i in 0 until ops.length()) {
                    val op = ops.optJSONObject(i) ?: throw BridgeError("E_INVALID_ARGS", "ops[" + i + "] must be an object")
                    when (op.optString("op")) {
                        "put" -> put(db, col(op), key(op), encode(op), now)
                        "remove" -> db.delete("items", "collection=? AND id=?", arrayOf(col(op), key(op)))
                        else -> throw BridgeError("E_INVALID_ARGS", "ops[" + i + "].op must be put or remove")
                    }
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            JSONObject().put("count", ops.length()).put("updatedAt", now)
        }
        else -> throw BridgeError("E_UNKNOWN_METHOD", "storage." + method)
    }
}

/** Home-screen features. Package visibility uses a <queries> LAUNCHER intent, not QUERY_ALL_PACKAGES. */
class LauncherModule(private val act: Activity) {
    private val pm: PackageManager = act.packageManager
    private val pkgRe = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")

    private fun pkg(a: JSONObject): String {
        val p = a.optString("packageName")
        if (!pkgRe.matches(p) || p.length > 255) throw BridgeError("E_INVALID_ARGS", "packageName is not a valid package name")
        return p
    }
    private fun ui(block: () -> Unit) = act.runOnUiThread { try { block() } catch (_: Exception) {} }

    fun isDefault(): Boolean {
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        return pm.resolveActivity(i, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName == act.packageName
    }

    fun call(m: String, a: JSONObject): Any? = when (m) {
        "isDefault" -> isDefault()
        "requestDefault" -> {
            if (isDefault()) true else {
                ui {
                    var asked = false
                    if (Build.VERSION.SDK_INT >= 29) {
                        val rm = act.getSystemService(RoleManager::class.java)
                        if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_HOME) && !rm.isRoleHeld(RoleManager.ROLE_HOME)) {
                            act.startActivityForResult(rm.createRequestRoleIntent(RoleManager.ROLE_HOME), 4711); asked = true
                        }
                    }
                    if (!asked) act.startActivity(Intent(Settings.ACTION_HOME_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                false
            }
        }
        "openHomeSettings" -> { ui { act.startActivity(Intent(Settings.ACTION_HOME_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }; true }
        "listApps" -> {
            val q = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val seen = HashSet<String>()
            val list = pm.queryIntentActivities(q, 0).filter { it.activityInfo.packageName != act.packageName && seen.add(it.activityInfo.packageName + "/" + it.activityInfo.name) }
                .map { JSONObject().put("packageName", it.activityInfo.packageName).put("activity", it.activityInfo.name).put("label", it.loadLabel(pm).toString()) }
                .sortedBy { it.optString("label").lowercase() }
            JSONArray(list)
        }
        "getIcon" -> {
            val size = a.optInt("size", 96).coerceIn(24, 256)
            val d = try { pm.getApplicationIcon(pkg(a)) } catch (e: PackageManager.NameNotFoundException) { throw BridgeError("E_NOT_FOUND", "App is not installed") }
            val b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            d.setBounds(0, 0, size, size); d.draw(Canvas(b))
            val os = ByteArrayOutputStream(); b.compress(Bitmap.CompressFormat.PNG, 100, os)
            "data:image/png;base64," + Base64.encodeToString(os.toByteArray(), Base64.NO_WRAP)
        }
        "openApp" -> {
            val target = pkg(a)
            if (!FocusState.allows(act, target)) throw BridgeError("E_BLOCKED_BY_FOCUS", "Focus Shield is on and this app is not on the allowed list")
            val i = pm.getLaunchIntentForPackage(target) ?: throw BridgeError("E_NOT_FOUND", "App is not installed or cannot be opened")
            ui { act.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }; true
        }
        "openAppInfo" -> {
            val p = pkg(a)
            ui { act.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + p)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }; true
        }
        "getShortcuts" -> {
            if (Build.VERSION.SDK_INT < 25) throw BridgeError("E_UNSUPPORTED", "App shortcuts need Android 7.1 or newer")
            val la = act.getSystemService(LauncherApps::class.java)
            if (la == null || !la.hasShortcutHostPermission()) throw BridgeError("E_NOT_DEFAULT_LAUNCHER", "Shortcuts are available only while this app is the default home app")
            val q = LauncherApps.ShortcutQuery().setPackage(pkg(a)).setQueryFlags(
                LauncherApps.ShortcutQuery.FLAG_MATCH_DYNAMIC or LauncherApps.ShortcutQuery.FLAG_MATCH_MANIFEST or LauncherApps.ShortcutQuery.FLAG_MATCH_PINNED)
            JSONArray((la.getShortcuts(q, Process.myUserHandle()) ?: emptyList()).map {
                JSONObject().put("id", it.id).put("shortLabel", it.shortLabel?.toString() ?: "").put("longLabel", it.longLabel?.toString() ?: "")
            })
        }
        "startShortcut" -> {
            if (Build.VERSION.SDK_INT < 25) throw BridgeError("E_UNSUPPORTED", "App shortcuts need Android 7.1 or newer")
            val la = act.getSystemService(LauncherApps::class.java)
            if (la == null || !la.hasShortcutHostPermission()) throw BridgeError("E_NOT_DEFAULT_LAUNCHER", "Shortcuts are available only while this app is the default home app")
            val p = pkg(a); val id = a.optString("id")
            if (id.isEmpty() || id.length > 500) throw BridgeError("E_INVALID_ARGS", "id is required")
            ui { la.startShortcut(p, id, null, null, Process.myUserHandle()) }; true
        }
        else -> throw BridgeError("E_UNKNOWN_METHOD", "launcher." + m)
    }
}

/** Wi-Fi and game controllers. Wi-Fi names need location permission on Android, which is asked only on request. */
class ContextModule(private val act: Activity) {
    private val im = act.getSystemService(InputManager::class.java)
    init {
        im?.registerInputDeviceListener(object : InputManager.InputDeviceListener {
            override fun onInputDeviceAdded(id: Int) { if (isPad(InputDevice.getDevice(id))) SecureBridge.emit("controller", controllers()) }
            override fun onInputDeviceRemoved(id: Int) { SecureBridge.emit("controller", controllers()) }
            override fun onInputDeviceChanged(id: Int) {}
        }, null)
    }
    private fun isPad(d: InputDevice?): Boolean = d != null && !d.isVirtual &&
        ((d.sources and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD || (d.sources and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK)
    private fun controllers(): JSONArray {
        val arr = JSONArray()
        for (id in InputDevice.getDeviceIds()) { val d = InputDevice.getDevice(id); if (isPad(d)) arr.put(JSONObject().put("id", id).put("name", d!!.name)) }
        return arr
    }
    private fun hasLocation() = ContextCompat.checkSelfPermission(act, android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    private fun wifi(): JSONObject {
        val cm = act.getSystemService(ConnectivityManager::class.java)
        val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
        val on = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val o = JSONObject().put("connected", on).put("online", caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true)
        if (on && hasLocation()) {
            @Suppress("DEPRECATION")
            val ssid = (act.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).connectionInfo?.ssid?.trim('"')
            if (ssid != null && ssid != "<unknown ssid>") o.put("ssid", ssid)
        }
        return o
    }
    fun call(m: String, a: JSONObject): Any? = when (m) {
        "getState" -> JSONObject().put("wifi", wifi()).put("controllers", controllers()).put("time", System.currentTimeMillis())
        "hasWifiNamePermission" -> hasLocation()
        "requestWifiNamePermission" -> {
            if (hasLocation()) true else {
                act.runOnUiThread { ActivityCompat.requestPermissions(act, arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.ACCESS_COARSE_LOCATION), 4712) }
                false
            }
        }
        else -> throw BridgeError("E_UNKNOWN_METHOD", "context." + m)
    }
}

/** Focus Shield state shared by the bridge, the launcher and the notification filter. */
object FocusState {
    private const val PREFS = "appforge_focus"
    fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun active(c: Context): Boolean {
        val p = prefs(c)
        if (!p.getBoolean("active", false)) return false
        val until = p.getLong("until", 0L)
        if (until > 0 && System.currentTimeMillis() > until) { p.edit().putBoolean("active", false).apply(); return false }
        return true
    }
    fun allowed(c: Context): Set<String> = prefs(c).getStringSet("allowed", emptySet()) ?: emptySet()
    /** Emergency access: the phone, contacts and SMS apps and this app are never blocked. */
    fun emergency(c: Context): Set<String> {
        val out = HashSet<String>()
        out.add(c.packageName)
        listOf(Intent(Intent.ACTION_DIAL), Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:")))
            .forEach { c.packageManager.resolveActivity(it, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName?.let { p -> out.add(p) } }
        return out
    }
    fun allows(c: Context, pkg: String): Boolean = !active(c) || pkg in allowed(c) || pkg in emergency(c)
}

class FocusModule(private val act: Activity) {
    private val pkgRe = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")
    private fun hasUsage(): Boolean {
        val ops = act.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        @Suppress("DEPRECATION")
        val mode = ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), act.packageName)
        return mode == AppOpsManager.MODE_ALLOWED
    }
    private fun needUsage() { if (!hasUsage()) throw BridgeError("E_PERMISSION_DENIED", "Usage access is not allowed yet. Call focus.openUsageSettings() after explaining why.") }
    private fun hasNotif() = NotificationManagerCompat.getEnabledListenerPackages(act).contains(act.packageName)
    private fun open(action: String) = act.runOnUiThread { try { act.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {} }
    private fun state(): JSONObject {
        val p = FocusState.prefs(act)
        return JSONObject().put("active", FocusState.active(act)).put("until", p.getLong("until", 0L))
            .put("allowedPackages", JSONArray(FocusState.allowed(act).toList())).put("filteringNotifications", hasNotif())
    }
    fun call(m: String, a: JSONObject): Any? = when (m) {
        "hasUsageAccess" -> hasUsage()
        "openUsageSettings" -> { open(Settings.ACTION_USAGE_ACCESS_SETTINGS); true }
        "getUsage" -> {
            needUsage()
            val now = System.currentTimeMillis()
            val since = a.optLong("since", now - 86_400_000L).coerceIn(now - 31L * 86_400_000L, now)
            val usm = act.getSystemService(UsageStatsManager::class.java)
            val arr = JSONArray()
            usm.queryAndAggregateUsageStats(since, now).values.filter { it.totalTimeInForeground > 0 }
                .sortedByDescending { it.totalTimeInForeground }.take(200)
                .forEach { arr.put(JSONObject().put("packageName", it.packageName).put("ms", it.totalTimeInForeground).put("lastUsed", it.lastTimeUsed)) }
            arr
        }
        "currentApp" -> {
            needUsage()
            val now = System.currentTimeMillis()
            val ev = act.getSystemService(UsageStatsManager::class.java).queryEvents(now - 60_000L, now)
            val e = UsageEvents.Event()
            var last: String? = null
            while (ev.hasNextEvent()) { ev.getNextEvent(e); if (e.eventType == UsageEvents.Event.ACTIVITY_RESUMED) last = e.packageName }
            last
        }
        "hasNotificationAccess" -> hasNotif()
        "openNotificationSettings" -> { open("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"); true }
        "start" -> {
            val list = a.optJSONArray("allowedPackages") ?: JSONArray()
            if (list.length() > 100) throw BridgeError("E_TOO_LARGE", "At most 100 allowed apps")
            val set = HashSet<String>()
            for (i in 0 until list.length()) { val p = list.optString(i); if (!pkgRe.matches(p)) throw BridgeError("E_INVALID_ARGS", "allowedPackages[" + i + "] is not a package name"); set.add(p) }
            val mins = a.optInt("minutes", 25)
            if (mins < 1 || mins > 720) throw BridgeError("E_INVALID_ARGS", "minutes must be 1-720")
            val until = System.currentTimeMillis() + mins * 60_000L
            FocusState.prefs(act).edit().putBoolean("active", true).putLong("until", until).putStringSet("allowed", set).apply()
            state()
        }
        "stop" -> { FocusState.prefs(act).edit().putBoolean("active", false).apply(); state() }
        "get" -> state()
        else -> throw BridgeError("E_UNKNOWN_METHOD", "focus." + m)
    }
}

/** While Focus Shield is on, hides notifications from apps that are not allowed. Calls, alarms and emergency apps always pass. */
class FocusNotificationService : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification) {
        try {
            if (!FocusState.active(this) || sbn.packageName == packageName) return
            val cat = sbn.notification.category
            if (cat == android.app.Notification.CATEGORY_CALL || cat == android.app.Notification.CATEGORY_ALARM) return
            if (!FocusState.allows(this, sbn.packageName)) cancelNotification(sbn.key)
        } catch (_: Exception) {}
    }
}

class WidgetsModule(private val ctx: Context) {
    fun call(m: String, a: JSONObject): Any? = when (m) {
        "update" -> {
            val title = a.optString("title").take(60)
            val subtitle = a.optString("subtitle").take(120)
            val accent = a.optString("accent", "#4251EC")
            if (!Regex("^#[0-9A-Fa-f]{6}$").matches(accent)) throw BridgeError("E_INVALID_ARGS", "accent must look like #RRGGBB")
            ctx.getSharedPreferences("appforge_widget", Context.MODE_PRIVATE).edit()
                .putString("title", title).putString("subtitle", subtitle).putString("accent", accent).apply()
            HomeWidget.refresh(ctx)
        }
        "count" -> AppWidgetManager.getInstance(ctx).getAppWidgetIds(ComponentName(ctx, HomeWidget::class.java)).size
        else -> throw BridgeError("E_UNKNOWN_METHOD", "widgets." + m)
    }
}

/** Home-screen widget whose text the page sets with NativeBridge.widgets.update(). Tapping it opens the app. */
class HomeWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) { refresh(context) }
    companion object {
        fun refresh(ctx: Context): Int {
            val mgr = AppWidgetManager.getInstance(ctx)
            val ids = mgr.getAppWidgetIds(ComponentName(ctx, HomeWidget::class.java))
            val p = ctx.getSharedPreferences("appforge_widget", Context.MODE_PRIVATE)
            val launch = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
            val pi = PendingIntent.getActivity(ctx, 0, launch, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            for (id in ids) {
                val v = RemoteViews(ctx.packageName, R.layout.af_widget)
                v.setTextViewText(R.id.af_widget_title, p.getString("title", "") ?: "")
                v.setTextViewText(R.id.af_widget_subtitle, p.getString("subtitle", "") ?: "")
                try { v.setInt(R.id.af_widget_bar, "setBackgroundColor", Color.parseColor(p.getString("accent", "#4251EC"))) } catch (_: Exception) {}
                v.setOnClickPendingIntent(R.id.af_widget_root, pi)
                mgr.updateAppWidget(id, v)
            }
            return ids.size
        }
    }
}
