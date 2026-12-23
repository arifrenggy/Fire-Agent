package com.sandalwood.arifrenggy

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject

/** Pure validation shared by the bridge and unit tests. Coordinates
 *  are relative 0-1000 so the agent never needs the real resolution. */
object AndroidUiLogic {
    val actions = listOf("status", "screenshot", "tree", "tap_text",
        "tap", "swipe", "type_text", "global", "open_app")
    val globals = listOf("back", "home", "recents", "notifications",
        "quick_settings")

    fun validCoord(value: Double): Boolean =
        !value.isNaN() && !value.isInfinite() && value in 0.0..1000.0

    fun toPixels(relative: Double, sizePx: Int): Float =
        (relative.coerceIn(0.0, 1000.0) / 1000.0 * sizePx).toFloat()

    fun validPackage(name: String): Boolean =
        Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+").matches(name)

    fun clampDelay(seconds: Int): Int = seconds.coerceIn(0, 10)
}

/**
 * Accessibility bridge the agent's android_ui tool talks to. It only
 * exists while the user keeps "Fire Agent UI" enabled in Android
 * Settings > Accessibility; the app cannot switch it on itself.
 * Every agent action reaches here only after the signed approval
 * card (status excepted), and password fields are never read or
 * typed into.
 */
class FireAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event?.packageName?.toString()?.takeIf { it.isNotBlank() }
            ?.let { lastPackage = it }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        @Volatile var instance: FireAccessibilityService? = null
        @Volatile var lastPackage: String = ""
    }
}

object AndroidUiBridge {
    /** True when Android Settings lists our service as enabled.
     *  The live instance check is separate: enabled but not yet
     *  connected (just toggled, or process restarted) is reported
     *  honestly instead of pretending actions will work. */
    fun enabledInSettings(c: Context): Boolean {
        val enabled = Settings.Secure.getString(c.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        val component = ComponentName(c,
            FireAccessibilityService::class.java).flattenToString()
        val short = ComponentName(c,
            FireAccessibilityService::class.java).flattenToShortString()
        return enabled.split(':').any { it == component || it == short }
    }

    fun statusText(c: Context): String {
        val enabled = enabledInSettings(c)
        val live = FireAccessibilityService.instance != null
        val pkg = FireAccessibilityService.lastPackage
        return JSONObject()
            .put("enabledInSettings", enabled)
            .put("serviceConnected", live)
            .put("androidVersion", Build.VERSION.SDK_INT)
            .put("screenshotSupported", Build.VERSION.SDK_INT >= 30)
            .put("lastForegroundPackage", pkg)
            .put("note", when {
                live -> "Layanan aksesibilitas Fire Agent UI menyala. " +
                    "Tiap aksi selain status tetap meminta kartu " +
                    "persetujuan pengguna."
                enabled -> "Layanan sudah dinyalakan di Pengaturan " +
                    "Android tetapi belum tersambung; matikan lalu " +
                    "nyalakan lagi di Aksesibilitas bila tetap begini."
                else -> "Layanan aksesibilitas Fire Agent UI belum " +
                    "dinyalakan. Pengguna menyalakannya sendiri di " +
                    "Pengaturan Android > Aksesibilitas > Fire Agent UI, " +
                    "atau tombol di Pengaturan > Agent & konfigurasi."
            }).toString(2)
    }

    fun openAccessibilitySettings(c: Context) {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { c.startActivity(intent) }
    }

    /** Execute one approved request; returns the tool result text.
     *  Runs on a background thread; gestures and screenshot wait on
     *  their Android callbacks with a bounded latch. */
    fun execute(c: Context, action: String, args: JSONObject): String {
        if (action == "status") return statusText(c)
        val service = FireAccessibilityService.instance
            ?: return "Layanan aksesibilitas Fire Agent UI belum " +
                "menyala/tersambung, jadi aksi layar tidak dijalankan. " +
                statusText(c)
        val delay = AndroidUiLogic.clampDelay(args.optInt("delaySeconds", 0))
        if (delay > 0) Thread.sleep(delay * 1000L)
        return runCatching {
            when (action) {
                "screenshot" -> screenshot(c, service)
                "tree" -> tree(service)
                "tap_text" -> tapText(service, args.optString("text"))
                "tap" -> tap(service, args.optDouble("x"),
                    args.optDouble("y"))
                "swipe" -> swipe(service, args)
                "type_text" -> typeText(service, args.optString("text"),
                    args.optBoolean("replace", false))
                "global" -> global(service, args.optString("target"))
                "open_app" -> openApp(c, args.optString("package"))
                else -> "Action android_ui tidak dikenal: $action"
            }
        }.getOrElse { "Aksi layar gagal: ${it.message}" }
    }

    private fun screenshot(c: Context,
                           service: FireAccessibilityService): String {
        if (Build.VERSION.SDK_INT < 30)
            return "Screenshot lewat aksesibilitas perlu Android 11 " +
                "(API 30) ke atas; HP ini API ${Build.VERSION.SDK_INT}."
        val latch = java.util.concurrent.CountDownLatch(1)
        var result = "Screenshot gagal tanpa keterangan."
        val executor = Executors.newSingleThreadExecutor()
        try {
            service.takeScreenshot(Display.DEFAULT_DISPLAY, executor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(
                        shot: AccessibilityService.ScreenshotResult) {
                        result = runCatching {
                            val buffer = shot.hardwareBuffer
                            try {
                                val wrapped = Bitmap.wrapHardwareBuffer(
                                    buffer, shot.colorSpace)
                                    ?: error("bitmap kosong")
                                val bitmap = wrapped.copy(
                                    Bitmap.Config.ARGB_8888, false)
                                val dir = File(Engine.rootfs(c),
                                    "root/workspace/screenshots")
                                dir.mkdirs()
                                val stamp = SimpleDateFormat(
                                    "yyyyMMdd-HHmmss", Locale.US)
                                    .format(Date())
                                val file = File(dir,
                                    "layar-$stamp.png")
                                file.outputStream().use { out ->
                                    check(bitmap.compress(
                                        Bitmap.CompressFormat.PNG,
                                        100, out)) { "PNG gagal ditulis" }
                                }
                                "Screenshot tersimpan: " +
                                    "/root/workspace/screenshots/" +
                                    "${file.name} (${bitmap.width}x" +
                                    "${bitmap.height}, " +
                                    "${file.length() / 1024} KB). " +
                                    "Terlihat di File workspace > " +
                                    "screenshots."
                            } finally {
                                buffer.close()
                            }
                        }.getOrElse { "Screenshot gagal: ${it.message}" }
                        latch.countDown()
                    }

                    override fun onFailure(errorCode: Int) {
                        result = "Screenshot ditolak Android " +
                            "(kode $errorCode). Layar yang dilindungi " +
                            "aplikasi lain memang tidak bisa diambil."
                        latch.countDown()
                    }
                })
            if (!latch.await(15, java.util.concurrent.TimeUnit.SECONDS))
                return "Screenshot tidak selesai dalam 15 detik."
        } finally {
            executor.shutdown()
        }
        return result
    }

    private fun tree(service: FireAccessibilityService): String {
        val root = service.rootInActiveWindow
            ?: return "Isi layar tidak terbaca: tidak ada jendela aktif."
        val nodes = JSONArray()
        var visited = 0
        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || visited >= 300 || depth > 24) return
            visited++
            val text = if (node.isPassword) "[password disembunyikan]"
                else node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            if (text.isNotBlank() || desc.isNotBlank() ||
                node.isClickable || node.isEditable) {
                val bounds = Rect().also { node.getBoundsInScreen(it) }
                nodes.put(JSONObject()
                    .put("text", text.take(200))
                    .put("description", desc.take(200))
                    .put("class", node.className?.toString()
                        ?.substringAfterLast('.').orEmpty())
                    .put("package", node.packageName?.toString().orEmpty())
                    .put("clickable", node.isClickable)
                    .put("editable", node.isEditable)
                    .put("focused", node.isFocused)
                    .put("bounds", JSONArray(listOf(bounds.left,
                        bounds.top, bounds.right, bounds.bottom))))
            }
            for (i in 0 until node.childCount) walk(node.getChild(i),
                depth + 1)
        }
        walk(root, 0)
        return JSONObject()
            .put("package", root.packageName?.toString().orEmpty())
            .put("nodesVisited", visited)
            .put("elements", nodes)
            .toString(2).take(11000)
    }

    private fun tapText(service: FireAccessibilityService,
                        target: String): String {
        if (target.isBlank()) return "tap_text perlu text."
        val root = service.rootInActiveWindow
            ?: return "Isi layar tidak terbaca: tidak ada jendela aktif."
        val found = root.findAccessibilityNodeInfosByText(target)
            .filter { it.isVisibleToUser }
        val node = found.firstOrNull()
            ?: return "Elemen berlabel \"$target\" tidak ditemukan " +
                "di layar sekarang. Baca tree dulu untuk melihat " +
                "label yang ada."
        var clickable: AccessibilityNodeInfo? = node
        while (clickable != null && !clickable.isClickable)
            clickable = clickable.parent
        if (clickable != null &&
            clickable.performAction(
                AccessibilityNodeInfo.ACTION_CLICK))
            return "Elemen \"$target\" diketuk."
        val bounds = Rect().also { node.getBoundsInScreen(it) }
        if (bounds.isEmpty)
            return "Elemen \"$target\" ditemukan tetapi tidak punya " +
                "posisi layar untuk diketuk."
        return gesture(service,
            listOf(bounds.centerX().toFloat() to
                bounds.centerY().toFloat()), 80,
            "Elemen \"$target\" diketuk di tengah posisinya.")
    }

    private fun tap(service: FireAccessibilityService,
                    x: Double, y: Double): String {
        if (!AndroidUiLogic.validCoord(x) ||
            !AndroidUiLogic.validCoord(y))
            return "Koordinat tap harus 0-1000."
        val metrics = service.resources.displayMetrics
        return gesture(service, listOf(
            AndroidUiLogic.toPixels(x, metrics.widthPixels) to
                AndroidUiLogic.toPixels(y, metrics.heightPixels)),
            80, "Layar diketuk di titik relatif ($x, $y).")
    }

    private fun swipe(service: FireAccessibilityService,
                      args: JSONObject): String {
        val coords = listOf("x1", "y1", "x2", "y2")
            .map { args.optDouble(it) }
        if (coords.any { !AndroidUiLogic.validCoord(it) })
            return "Koordinat swipe harus 0-1000."
        val metrics = service.resources.displayMetrics
        val duration = args.optInt("durationMs", 300).coerceIn(50, 3000)
        return gesture(service, listOf(
            AndroidUiLogic.toPixels(coords[0], metrics.widthPixels) to
                AndroidUiLogic.toPixels(coords[1], metrics.heightPixels),
            AndroidUiLogic.toPixels(coords[2], metrics.widthPixels) to
                AndroidUiLogic.toPixels(coords[3], metrics.heightPixels)),
            duration.toLong(), "Layar digeser.")
    }

    private fun gesture(service: FireAccessibilityService,
                        points: List<Pair<Float, Float>>,
                        durationMs: Long, doneText: String): String {
        val path = Path()
        path.moveTo(points.first().first, points.first().second)
        points.drop(1).forEach { path.lineTo(it.first, it.second) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(
                path, 0, durationMs)).build()
        val latch = java.util.concurrent.CountDownLatch(1)
        var ok = false
        val sent = service.dispatchGesture(gesture,
            object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(
                    description: GestureDescription?) {
                    ok = true; latch.countDown()
                }

                override fun onCancelled(
                    description: GestureDescription?) {
                    latch.countDown()
                }
            }, null)
        if (!sent) return "Gerakan layar ditolak Android."
        if (!latch.await(10, java.util.concurrent.TimeUnit.SECONDS))
            return "Gerakan layar tidak selesai dalam 10 detik."
        return if (ok) doneText else "Gerakan layar dibatalkan Android."
    }

    private fun typeText(service: FireAccessibilityService,
                         text: String, replace: Boolean): String {
        if (text.isEmpty()) return "type_text perlu text."
        val root = service.rootInActiveWindow
            ?: return "Isi layar tidak terbaca: tidak ada jendela aktif."
        val focused = root.findFocus(
            AccessibilityNodeInfo.FOCUS_INPUT)
            ?: return "Tidak ada kolom teks yang sedang fokus. " +
                "Ketuk kolomnya dulu (tap_text/tap), baru ketik."
        if (focused.isPassword)
            return "Kolom fokus adalah kolom password; agent tidak " +
                "mengetik ke kolom password."
        if (!focused.isEditable)
            return "Elemen fokus bukan kolom teks yang bisa diedit."
        val existing = if (replace) ""
            else focused.text?.toString().orEmpty()
        val bundle = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                existing + text)
        }
        val ok = focused.performAction(
            AccessibilityNodeInfo.ACTION_SET_TEXT, bundle)
        return if (ok) "Teks ${text.length} karakter diketik ke kolom fokus."
            else "Mengetik ditolak aplikasi yang sedang terbuka."
    }

    private fun global(service: FireAccessibilityService,
                       target: String): String {
        val action = when (target) {
            "back" -> AccessibilityService.GLOBAL_ACTION_BACK
            "home" -> AccessibilityService.GLOBAL_ACTION_HOME
            "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
            "notifications" ->
                AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" ->
                AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
            else -> return "Target global tidak dikenal: $target"
        }
        return if (service.performGlobalAction(action))
            "Tombol sistem $target ditekan."
            else "Tombol sistem $target ditolak Android."
    }

    private fun openApp(c: Context, pkg: String): String {
        if (!AndroidUiLogic.validPackage(pkg))
            return "Package aplikasi tidak valid: $pkg"
        val intent = c.packageManager.getLaunchIntentForPackage(pkg)
            ?: return "Aplikasi $pkg tidak ditemukan/tidak bisa dibuka " +
                "di HP ini."
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        c.startActivity(intent)
        return "Aplikasi $pkg dibuka."
    }
}
