package io.github.nanomuse.dsh

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.util.Base64
import android.view.accessibility.AccessibilityNodeInfo
import com.openminis.app.accessibility.MinisAccessibilityService
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * nanoMuse: the phone's half of the hands protocol, for a dsh running on this device.
 *
 * dsh runs the room side (the agent) and listens on ws://127.0.0.1:8788; this client
 * announces the phone and answers `screen` and `act` requests using the accessibility
 * service, so dsh can look at the screen and tap on it exactly like the built-in agent.
 *
 * Wire format: docs/gui.md in the nanoMuse repository, the same one the MobileGym module
 * implements.
 */
class DshHandsClient(
    private val appContext: Context,
    private val port: Int = DshRuntime.HANDS_PORT,
    private val name: String = "nanoMuse 手机",
) {
    private val http = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
    private var socket: WebSocket? = null

    @Volatile var connected: Boolean = false
        private set
    @Volatile private var closed: Boolean = false

    fun connect() {
        if (socket != null || closed) return
        val request = Request.Builder().url("ws://127.0.0.1:$port").build()
        socket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                connected = true
                val dm = appContext.resources.displayMetrics
                webSocket.send(JSONObject().apply {
                    put("kind", "device")
                    put("name", name)
                    put("platform", "android")
                    put("gui", true)
                    put("capsule", true)
                    put("apps", launchableApps())
                    put("screen", JSONObject().apply { put("width", dm.widthPixels); put("height", dm.heightPixels) })
                }.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val message = runCatching { JSONObject(text) }.getOrNull() ?: return
                if (message.optString("kind") != "device_request") return
                val id = message.optString("id")
                val op = message.optString("op")
                val params = message.optJSONObject("params") ?: JSONObject()
                Thread {
                    val reply = JSONObject().apply {
                        put("kind", "device_result")
                        put("id", id)
                        when (op) {
                            "screen" -> {
                                put("ok", true)
                                put("result", readScreen())
                            }
                            "act" -> {
                                val (note, screen) = act(params)
                                put("ok", true)
                                put("result", JSONObject().apply {
                                    put("note", note)
                                    put("screen", screen)
                                })
                            }
                            "task" -> {
                                put("ok", true)
                                put("result", JSONObject().put("note", "capsule acknowledged"))
                            }
                            else -> {
                                put("ok", false)
                                put("error", "unsupported op $op")
                            }
                        }
                    }
                    webSocket.send(reply.toString())
                }.start()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                connected = false
                socket = null
                scheduleRetry()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                connected = false
                socket = null
                scheduleRetry()
            }
        })
    }

    /** The endpoint may start after this client; keep trying until it answers. */
    private fun scheduleRetry() {
        if (closed) return
        Thread {
            Thread.sleep(3000)
            if (!closed && socket == null) connect()
        }.start()
    }

    fun close() {
        closed = true
        socket?.close(1000, "bye")
        socket = null
        connected = false
    }

    private fun service(): MinisAccessibilityService? = MinisAccessibilityService.getInstance()

    /** The screen as one picture plus the elements that say or do something. */
    private fun readScreen(): JSONObject {
        val service = service()
        val shot = service?.captureScreenshot()
        val bitmap: Bitmap? = shot?.bitmap
        // A secure window (system permission dialogs, MIUI consent screens) refuses screenshots.
        // Accessibility still gives the window's nodes in display pixels, so keep those usable
        // by falling back to the display size instead of returning a zero-sized screen.
        val fallback = appContext.resources.displayMetrics
        val width = bitmap?.width ?: fallback.widthPixels
        val height = bitmap?.height ?: fallback.heightPixels
        val (pkg, label) = service?.foregroundPackage() ?: (null to null)
        val appLabel = pkg?.let { p ->
            runCatching { appContext.packageManager.getApplicationLabel(appContext.packageManager.getApplicationInfo(p, 0)).toString() }
                .getOrNull()
        } ?: label
        return JSONObject().apply {
            put("app", pkg ?: "")
            put("app_name", appLabel ?: pkg ?: "")
            put("width", width)
            put("height", height)
            put("keyboard", false)
            put("screenshot", bitmap?.let { encode(it) } ?: "")
            if (bitmap == null) {
                put("note", "this window blocks screenshots; element coordinates below are still valid")
            }
            put("nodes", nodesOf(service, width, height))
        }
    }

    private fun encode(bitmap: Bitmap): String {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 70, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    /** Flatten up to 120 actionable nodes with their centres in screenshot pixels. */
    private fun nodesOf(service: MinisAccessibilityService?, width: Int, height: Int): JSONArray {
        val out = JSONArray()
        val roots = service?.rootNodes() ?: return out
        val bounds = Rect()
        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || out.length() >= 120 || depth > 40) return
            if (node.isVisibleToUser) {
                node.getBoundsInScreen(bounds)
                val clickable = node.isClickable
                val editable = node.isEditable
                val words = node.text?.toString() ?: node.contentDescription?.toString() ?: node.hintText?.toString()
                if ((clickable || editable || !words.isNullOrBlank()) && width > 0 && height > 0) {
                    val cx = ((bounds.left + bounds.right) / 2).coerceIn(0, width)
                    val cy = ((bounds.top + bounds.bottom) / 2).coerceIn(0, height)
                    out.put(JSONObject().apply {
                        put("class", node.className?.toString()?.substringAfterLast('.') ?: "View")
                        if (!words.isNullOrBlank()) put("text", words.take(120))
                        put("cx", cx)
                        put("cy", cy)
                        put("box", JSONArray(listOf(bounds.left, bounds.top, bounds.right, bounds.bottom)))
                        if (clickable) put("clickable", true)
                        if (editable) put("editable", true)
                        if (node.isPassword) put("password", true)
                    })
                }
            }
            for (i in 0 until node.childCount) walk(node.getChild(i), depth + 1)
        }
        for (root in roots) walk(root, 0)
        return out
    }

    /** One action, then the screen as it settled. */
    private fun act(params: JSONObject): Pair<String, JSONObject> {
        val service = service()
        val action = params.optString("action")
        val x = params.optDouble("x", 0.0).toFloat()
        val y = params.optDouble("y", 0.0).toFloat()
        val note = when (action) {
            "tap", "double_tap" -> tap(service, x, y, if (action == "double_tap") 2 else 1)
            "long_press" -> tap(service, x, y, 1, 700)
            "swipe" -> swipe(service, x, y, params.optDouble("x2", x.toDouble()).toFloat(), params.optDouble("y2", y.toDouble()).toFloat())
            "type" -> typeText(service, params.optString("text"))
            "back" -> if (service?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) == true) "back" else "back failed"
            "home" -> if (service?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME) == true) "home" else "home failed"
            "recents" -> if (service?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS) == true) "recents" else "recents failed"
            "enter" -> typeText(service, "\n")
            "open_app" -> openApp(params.optString("app"))
            "open_url" -> openUrl(params.optString("url"))
            "scroll" -> {
                val dy = params.optDouble("dy", -400.0).toFloat()
                swipe(service, x, y, x, y + dy)
            }
            else -> "$action: unsupported"
        }
        Thread.sleep(350)
        return note to readScreen()
    }

    private fun tap(service: MinisAccessibilityService?, x: Float, y: Float, times: Int, duration: Long = 60): String {
        if (service == null) return "no accessibility service"
        repeat(times) {
            val path = Path().apply { moveTo(x, y) }
            service.dispatchSimpleGesture(path, 0, duration)
            if (times > 1) Thread.sleep(120)
        }
        return "tap ($x, $y)"
    }

    private fun swipe(service: MinisAccessibilityService?, x1: Float, y1: Float, x2: Float, y2: Float): String {
        if (service == null) return "no accessibility service"
        val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        service.dispatchSimpleGesture(path, 0, 260)
        return "swipe ($x1,$y1)->($x2,$y2)"
    }

    private fun typeText(service: MinisAccessibilityService?, text: String): String {
        if (service == null) return "no accessibility service"
        val focused = service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return "no focused field"
        val ok = service.setNodeText(focused, text)
        return if (ok) "typed ${text.length} chars" else "typing refused"
    }

    /** Installed launcher apps, so phone_status can tell the agent what names/packages exist. */
    private fun launchableApps(): JSONArray {
        val out = JSONArray()
        val pm = appContext.packageManager
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val seen = HashSet<String>()
        val resolved = runCatching { pm.queryIntentActivities(main, 0) }.getOrDefault(emptyList())
        for (info in resolved) {
            val pkg = info.activityInfo?.packageName ?: continue
            if (!seen.add(pkg)) continue
            val label = runCatching { info.loadLabel(pm)?.toString() }.getOrNull() ?: pkg
            out.put(JSONObject().apply {
                put("id", pkg)
                put("name", label)
            })
            if (out.length() >= 200) break
        }
        return out
    }

    /** Launch an app by package id or by its display name (as phone_status shows it). */
    private fun openApp(app: String): String {
        val wanted = app.trim()
        if (wanted.isEmpty()) return "open_app needs app"
        val pm = appContext.packageManager
        val direct = if (wanted.contains('.')) pm.getLaunchIntentForPackage(wanted) else null
        val launch = direct ?: run {
            val lower = wanted.lowercase()
            val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = runCatching { pm.queryIntentActivities(main, 0) }.getOrDefault(emptyList())
            val match = resolved.firstOrNull { info ->
                val pkg = info.activityInfo?.packageName ?: return@firstOrNull false
                val label = runCatching { info.loadLabel(pm)?.toString() }.getOrNull() ?: ""
                pkg.equals(wanted, true) || label.equals(wanted, true) ||
                    label.contains(wanted, true) || pkg.lowercase().contains(lower)
            } ?: return "app not found: $wanted"
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .setClassName(match.activityInfo.packageName, match.activityInfo.name)
        }
        return try {
            appContext.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            "opened ${launch.component?.packageName ?: wanted}"
        } catch (error: Exception) {
            "open_app failed: ${error.message}"
        }
    }

    /** Open a URL in whatever browser handles it. */
    private fun openUrl(url: String): String {
        val raw = url.trim()
        if (raw.isEmpty()) return "open_url needs url"
        val fixed = if (raw.contains("://")) raw else "https://$raw"
        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(fixed)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            appContext.startActivity(intent)
            "opened url $fixed"
        } catch (error: Exception) {
            "open_url failed: ${error.message}"
        }
    }

    companion object {
        /** Same distance the operator uses: a tap in the picture is a tap on the screen. */
        fun scaled(value: Float, from: Int, to: Int): Float =
            if (from <= 0 || to <= 0) value else value * to / from

        fun near(a: Float, b: Float, tolerance: Float = 8f): Boolean = abs(a - b) <= tolerance
    }
}
