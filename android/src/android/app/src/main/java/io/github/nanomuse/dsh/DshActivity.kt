package io.github.nanomuse.dsh

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.widget.EditText
import android.widget.Toast
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.ConsoleMessage
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * nanoMuse: the screen for a dsh running on this phone.
 *
 * The phone holds its own agent, so it needs its own surface: a top bar that says what state the
 * host and the hand are in, the dsh web UI underneath, and a banner that replaces a silent black
 * page with the actual failure. The host runs as the command of a long-lived shell session (see
 * DshRuntime.serve), so it lives while this screen lives.
 */
class DshActivity : ComponentActivity() {
    private lateinit var statusChip: TextView
    private lateinit var subtitle: TextView
    private lateinit var bootCard: LinearLayout
    private lateinit var bootLine: TextView
    private lateinit var banner: TextView
    private lateinit var web: WebView
    private lateinit var webCard: FrameLayout
    private var hands: DshHandsClient? = null

    /**
     * The WebView page cannot open Android's file picker or answer a microphone prompt by
     * itself. Without these two bridges, `+ → 文件` does nothing and voice input stops at
     * "麦克风权限未开启", which used to send people to the system browser instead.
     */
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingPermissionRequest: PermissionRequest? = null
    private val filePicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val callback = filePathCallback
        filePathCallback = null
        if (callback == null) return@registerForActivityResult
        val data = result.data
        val clip = data?.clipData
        val uris: Array<Uri>? = when {
            result.resultCode != Activity.RESULT_OK -> null
            clip != null -> (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }.toTypedArray()
            data?.data != null -> arrayOf(data.data!!)
            else -> null
        }
        log("file chooser result: ${uris?.size ?: 0} file(s)")
        callback.onReceiveValue(uris)
    }
    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val request = pendingPermissionRequest
        pendingPermissionRequest = null
        if (request == null) return@registerForActivityResult
        log("mic permission granted=$granted")
        if (granted) request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) else request.deny()
    }

    private val cBg = Color.parseColor("#0F1115")
    private val cBar = Color.parseColor("#151A22")
    private val cSheet = Color.parseColor("#12161D")
    private val cHairline = Color.parseColor("#242B36")
    private val cAccent = Color.parseColor("#5B7CFA")
    private val cText = Color.parseColor("#E8EBF2")
    private val cDim = Color.parseColor("#8A93A6")
    private val cGood = Color.parseColor("#34C759")
    private val cWarn = Color.parseColor("#F0B429")
    private val cBad = Color.parseColor("#FF6B6B")

    /** Removes the browser's scrollbars and the rubber band; the page keeps its own scrolling. */
    private val SHELL_CSS_JS = """
        (function () {
          if (document.getElementById('dsh-shell-style')) return;
          var style = document.createElement('style');
          style.id = 'dsh-shell-style';
          style.textContent = '::-webkit-scrollbar{width:0!important;height:0!important;display:none!important}'
            + '*{scrollbar-width:none!important;-ms-overflow-style:none!important}'
            + 'html,body{overscroll-behavior:none!important;-webkit-overflow-scrolling:touch}'
            + 'body{background:transparent!important}';
          document.head.appendChild(style);
        })();
    """.trimIndent()
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun tint(tone: Int, alpha: Int): Int = (tone and 0x00FFFFFF) or (alpha shl 24)

    private fun rounded(color: Int, radiusDp: Int, stroke: Int = Color.TRANSPARENT): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
            if (stroke != Color.TRANSPARENT) setStroke(dp(1), stroke)
        }

    private fun chip(label: String, tone: Int): TextView = TextView(this).apply {
        text = label
        setTextColor(tone)
        textSize = 11f
        gravity = Gravity.CENTER
        setPadding(dp(10), dp(5), dp(10), dp(5))
        background = rounded(tint(tone, 0x22), 20, tint(tone, 0x66))
    }

    private fun status(label: String, tone: Int) {
        statusChip.text = label
        statusChip.setTextColor(tone)
        statusChip.background = rounded(tint(tone, 0x22), 20, tint(tone, 0x66))
    }

    /**
     * One file with everything the boot said: the runtime's own lines and the page's console.
     *
     * A phone has no terminal to look at, and the interesting failures happen on the client
     * half, which only speaks to the console. This file is app-specific external storage, so a
     * person can pull it with `adb pull` or share it, and it costs nothing when all is well.
     */
    private val logFile: File by lazy { File(getExternalFilesDir(null) ?: filesDir, "dsh.log") }

    private fun log(line: String) {
        val text = line.trim()
        if (text.isEmpty()) return
        val stamp = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())
        try {
            synchronized(logFile) {
                logFile.parentFile?.mkdirs()
                // One boot at a time: a file past half a megabyte starts over rather than grow.
                if (logFile.length() > 512L * 1024) logFile.delete()
                logFile.appendText("$stamp $text\n")
            }
        } catch (_: Exception) {
            // A log that cannot be written must never take the screen down with it.
        }
    }

    private fun fail(message: String) {
        banner.visibility = View.VISIBLE
        banner.text = message
        banner.setOnClickListener {
            banner.visibility = View.GONE
            // A reload only refetches the page. If the server that served it is gone, a reload
            // can never work; the screen has to start the runtime again.
            if (serverUp) web.reload() else restartScreen()
        }
    }

    /** The dsh web process that the current URL points at is alive. */
    @Volatile
    private var serverUp = false

    /** The screen itself asked for the runtime to stop (join restart); no error to show. */
    @Volatile
    private var stopping = false

    /** True while this activity is the visible screen; a replaced/old screen must not restart dsh. */
    @Volatile
    private var resumed = false

    /** Finish this screen and open a fresh one: the new onCreate restarts dsh and its hands. */
    private fun restartScreen() {
        log("restart screen")
        finish()
        startActivity(Intent(this, DshActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        })
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        log("open · version ${DshRuntime.versionLabel}")

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(cBg)
        }
        // The app theme draws edge to edge; keep the bar clear of the status bar and the
        // gesture area instead of letting the clock sit on the logo.
        root.fitsSystemWindows = true
        window.statusBarColor = cBar
        window.navigationBarColor = cBg

        // ---- top bar: brand, seat, two state chips, reload ----
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(8), dp(12))
            setBackgroundColor(cBar)
        }
        val logo = TextView(this).apply {
            text = "d"
            setTextColor(Color.WHITE)
            textSize = 17f
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            background = rounded(cAccent, 11)
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
        }
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, dp(6), 0)
        }
        titles.addView(TextView(this).apply {
            text = "DeepSeek Harness"
            setTextColor(cText)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
        })
        subtitle = TextView(this).apply {
            text = "手机 · 正在启动"
            setTextColor(cDim)
            textSize = 11f
        }
        titles.addView(subtitle)
        statusChip = chip("启动中", cWarn)
        val reload = TextView(this).apply {
            text = "↻"
            setTextColor(cText)
            textSize = 20f
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            setOnClickListener { if (serverUp) web.reload() else restartScreen() }
        }
        top.addView(logo)
        top.addView(titles, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val add = TextView(this).apply {
            text = "＋"
            setTextColor(cText)
            textSize = 20f
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(40))
            setOnClickListener { askForJoin() }
        }
        top.addView(statusChip)
        top.addView(reload)

        root.addView(top)

        // ---- failure banner: replaces the silent black page ----
        banner = TextView(this).apply {
            setTextColor(cBad)
            textSize = 12f
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setBackgroundColor(Color.parseColor("#2A1A1E"))
            visibility = View.GONE
        }
        root.addView(banner)

        // ---- boot card: what is happening before the UI can load ----
        bootCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(28), dp(40), dp(28), dp(40))
            setBackgroundColor(cBg)
        }
        bootCard.addView(ProgressBar(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
        })
        bootCard.addView(TextView(this).apply {
            text = "正在启动手机上的 dsh"
            setTextColor(cText)
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, dp(6))
        })
        bootLine = TextView(this).apply {
            text = "首次启动需要安装 Node 与 dsh，可能要几分钟"
            setTextColor(cDim)
            textSize = 11f
            gravity = Gravity.CENTER
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
        }
        bootCard.addView(bootLine)
        root.addView(bootCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // ---- the dsh web UI ----
        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            settings.textZoom = 100
            // Browser furniture off: the content scrolls, the page does not look like a page.
            settings.setSupportZoom(false)
            settings.builtInZoomControls = false
            settings.displayZoomControls = false
            settings.loadWithOverviewMode = false
            settings.useWideViewPort = false
            settings.mediaPlaybackRequiresUserGesture = false
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            setBackgroundColor(cSheet)
            // The page's own failures are the ones a person cannot see otherwise: keep them.
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                    log("[console] ${message.message()} (${message.sourceId()}:${message.lineNumber()})")
                    return true
                }

                /** `+ → 文件` and the `/file` command click a hidden `<input type=file>`. */
                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>,
                    fileChooserParams: WebChromeClient.FileChooserParams,
                ): Boolean {
                    this@DshActivity.filePathCallback?.onReceiveValue(null)
                    this@DshActivity.filePathCallback = filePathCallback
                    log("file chooser requested")
                    val accepted = fileChooserParams.acceptTypes?.filter { it.isNotBlank() } ?: emptyList()
                    val mimes = accepted.filter { it.contains('/') }
                    val onlyMime = mimes.isNotEmpty() && accepted.all { it.contains('/') }
                    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = if (onlyMime && mimes.size == 1) mimes[0] else "*/*"
                        if (onlyMime && mimes.size > 1) putExtra(Intent.EXTRA_MIME_TYPES, mimes.toTypedArray())
                        if (fileChooserParams.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) {
                            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        }
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    return try {
                        filePicker.launch(intent)
                        true
                    } catch (error: Exception) {
                        this@DshActivity.filePathCallback = null
                        filePathCallback.onReceiveValue(null)
                        log("file chooser failed: ${error.message}")
                        false
                    }
                }

                /** Voice input records through `navigator.mediaDevices.getUserMedia({ audio })`. */
                override fun onPermissionRequest(request: PermissionRequest) {
                    val resources = request.resources ?: emptyArray()
                    log("web permission requested: ${resources.joinToString(" ") { it.substringAfterLast('.') }}")
                    if (!resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) {
                        log("web permission denied (no audio capture)")
                        request.deny()
                        return
                    }
                    if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                        log("web permission granted: audio capture")
                        request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                        return
                    }
                    pendingPermissionRequest?.deny()
                    pendingPermissionRequest = request
                    try {
                        micPermission.launch(Manifest.permission.RECORD_AUDIO)
                    } catch (error: Exception) {
                        pendingPermissionRequest = null
                        request.deny()
                        log("mic permission request failed: ${error.message}")
                    }
                }

                override fun onPermissionRequestCanceled(request: PermissionRequest) {
                    log("web permission canceled")
                    if (pendingPermissionRequest === request) pendingPermissionRequest = null
                }
            }
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    // Hide the scrollbars the page would draw, and stop the rubber band.
                    view.evaluateJavascript(SHELL_CSS_JS, null)
                    log("page finished: ${url.replace(Regex("token=[\\w-]+"), "token=…")}")
                    runOnUiThread {
                        bootCard.visibility = View.GONE
                        webCard.visibility = View.VISIBLE
                        web.visibility = View.VISIBLE
                        banner.visibility = View.GONE
                        status("● 在线", cGood)
                        // A good page load clears the crash counter, so a later crash is a new fact.
                        val prefs = getSharedPreferences("dsh_runtime", MODE_PRIVATE)
                        if (prefs.getInt("restart_count", 0) != 0) prefs.edit().putInt("restart_count", 0).apply()
                    }
                }

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame) {
                        log("page error: ${error.errorCode} ${error.description} ${request.url}")
                        runOnUiThread {
                            if (!serverUp) status("● 未运行", cBad)
                            fail("界面加载失败（${error.errorCode}）${error.description}" +
                                (if (serverUp) " · 点此重试" else " · 点此重启"))
                        }
                    }
                }
            }
        }

        // The page lives in a card with the app's own corners: it reads as a module of the
        // app, not as a browser window that happens to be full screen.
        webCard = FrameLayout(this).apply {
            background = rounded(cSheet, 18, cHairline)
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(18).toFloat())
                }
            }
            visibility = View.GONE
        }
        webCard.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val sheetWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setBackgroundColor(cBg)
        }
        sheetWrap.addView(webCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(sheetWrap, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)

        // A scanned QR opens this screen with the join line attached.
        intent?.data?.let { uri ->
            if (uri.scheme == "dshpeer" || uri.scheme == "dshphone") join(uri.toString())
        }

        val report = { line: String ->
            val trimmed = line.trim()
            if (trimmed.isNotEmpty() && !trimmed.startsWith("+")) {
                log(trimmed)
                runOnUiThread { bootLine.text = trimmed.take(180) }
            }
        }

        lifecycleScope.launch {
            // Unpacking the ~680 MB runtime blocks its thread for several seconds; on the main
            // thread that is an input ANR (and MIUI can close the app over it), so install runs
            // on the IO dispatcher and only the UI updates hop back.
            val install = withContext(Dispatchers.IO) {
                runCatching { DshRuntime.install(this@DshActivity) { line -> report(line) } }
            }
            if (install.isFailure) {
                log("install failed: ${install.exceptionOrNull()?.message}")
                banner.visibility = View.VISIBLE
                banner.text = "安装失败：${install.exceptionOrNull()?.message} · 点此重试"
                status("● 安装失败", cBad)
                return@launch
            }
            report("dsh: 启动 dsh web…")
            var loaded = false
            lifecycleScope.launch(Dispatchers.IO) {
                val result = runCatching {
                    DshRuntime.serve(this@DshActivity) { line ->
                        val url = DshRuntime.urlIn(line)
                        if (url != null && !loaded) {
                            loaded = true
                            serverUp = true
                            log("web: $url")
                            runOnUiThread {
                                subtitle.text = "手机 · " + url.substringAfter("://").substringBefore("/")
                                web.loadUrl(url)
                            }
                        } else {
                            report(line)
                        }
                    }
                }
                // serve() only returns when the dsh process is gone: killed for a restart, or
                // crashed. Tell the truth on screen instead of leaving "在线" over a dead port,
                // and recover by itself unless it keeps dying (then a person decides).
                serverUp = false
                val exit = result.getOrNull()?.exitCode
                val error = result.exceptionOrNull()
                if (error is kotlinx.coroutines.CancellationException) {
                    log("serve cancelled")
                    return@launch
                }
                log("serve ended: exit=$exit error=${error?.message} stopping=$stopping")
                if (stopping) return@launch
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    status("● 未运行", cBad)
                    val prefs = getSharedPreferences("dsh_runtime", MODE_PRIVATE)
                    val now = System.currentTimeMillis()
                    val recent = now - prefs.getLong("restart_at", 0L) < 60_000L
                    val count = if (recent) prefs.getInt("restart_count", 0) + 1 else 1
                    prefs.edit().putLong("restart_at", now).putInt("restart_count", count).apply()
                    banner.visibility = View.VISIBLE
                    banner.setOnClickListener { restartScreen() }
                    if (resumed && count <= 3) {
                        banner.text = "dsh 已停止，正在重新启动…"
                        android.os.Handler(mainLooper).postDelayed({
                            if (!isFinishing && !isDestroyed && resumed) restartScreen()
                        }, 1500)
                    } else {
                        banner.text = if (error != null) {
                            "启动失败：${error.message} · 点此重试"
                        } else {
                            "dsh 已停止（退出码 $exit） · 点此重启"
                        }
                    }
                }
            }
            // The phone's hand: connects to the dsh-phone-hands plugin inside dsh web (port
            // 8788). That plugin both serves the device protocol and registers the phone_*
            // tools in the agent's tool list; a standalone server would steal its port and
            // leave the agent with no way to see or touch the screen.
            hands = DshHandsClient(this@DshActivity).also { it.connect() }
            // Two states in one place: the host (page loaded) and the hand (socket open).
            lifecycleScope.launch {
                while (true) {
                    val up = hands?.connected == true
                    val address = subtitle.text.toString().substringBefore(" · 手")
                    subtitle.text = if (up) "$address · 手在线" else "$address · 手离线"
                    subtitle.setTextColor(if (up) cGood else cDim)
                    delay(2000)
                }
            }
        }
    }

    /** Paste the line, or let a scanned QR fill it in. */
    private fun askForJoin() {
        val input = EditText(this).apply {
            hint = "dshpeer://join?url=…&seat=…&token=…"
            setTextColor(cText)
            setHintTextColor(cDim)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            minLines = 3
        }
        AlertDialog.Builder(this)
            .setTitle("加入房间")
            .setMessage("在 hub 的面板里点「生成二维码」，扫码或把加入文本粘贴到这里。")
            .setView(input)
            .setPositiveButton("加入") { _, _ -> join(input.text.toString()) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun join(text: String) {
        val target = try {
            DshJoin.parse(text)
        } catch (error: Exception) {
            Toast.makeText(this, error.message, Toast.LENGTH_LONG).show()
            return
        }
        lifecycleScope.launch {
            val result = runCatching { DshJoin.enroll(this@DshActivity, target) }
            result.onSuccess { where ->
                log("joined ${target.url} as ${target.seat} ($where)")
                stopping = true
                Toast.makeText(this@DshActivity, "已加入 " + target.seat + "\n" + where, Toast.LENGTH_LONG).show()
                lifecycleScope.launch(Dispatchers.IO) { runCatching { DshRuntime.stop(this@DshActivity) } }
                // Give the old server and its hands time to actually exit before a new screen
                // starts both again: two bridges, one port, and the join looks like a crash.
                android.os.Handler(mainLooper).postDelayed({
                    finish()
                    startActivity(Intent(this@DshActivity, DshActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    })
                }, 3000)
            }.onFailure { error ->
                log("join failed: ${error.message}")
                Toast.makeText(this@DshActivity, "加入失败：" + error.message, Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
    }

    override fun onPause() {
        resumed = false
        super.onPause()
    }

    override fun onDestroy() {
        filePathCallback?.onReceiveValue(null)
        filePathCallback = null
        pendingPermissionRequest?.deny()
        pendingPermissionRequest = null
        hands?.close()
        hands = null
        web.destroy()
        super.onDestroy()
    }
}
