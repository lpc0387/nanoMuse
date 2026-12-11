package io.github.nanomuse.dsh

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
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
                webSocket.send(JSONObject().apply {
                    put("kind", "device")
                    put("name", name)
                    put("platform", "android")
                    put("gui", true)
                    put("capsule", true)
                    put("apps", JSONArray())
                    put("screen", JSONObject().apply { put("width", 1080); put("height", 2400) })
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
        val width = bitmap?.width ?: 0
        val height = bitmap?.height ?: 0
        val (pkg, label) = service?.foregroundPackage() ?: (null to null)
        return JSONObject().apply {
            put("app", pkg ?: "")
            put("app_name", label ?: pkg ?: "")
            put("width", width)
            put("height", height)
            put("keyboard", false)
            put("screenshot", bitmap?.let { encode(it) } ?: "")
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

    companion object {
        /** Same distance the operator uses: a tap in the picture is a tap on the screen. */
        fun scaled(value: Float, from: Int, to: Int): Float =
            if (from <= 0 || to <= 0) value else value * to / from

        fun near(a: Float, b: Float, tolerance: Float = 8f): Boolean = abs(a - b) <= tolerance
    }
}
