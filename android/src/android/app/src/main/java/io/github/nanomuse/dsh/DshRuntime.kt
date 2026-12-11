package io.github.nanomuse.dsh

import android.content.Context
import com.openminis.app.sandbox.PRootKernel
import com.openminis.app.sandbox.ShellExecutor
import java.io.File

/**
 * nanoMuse: runs DeepSeek Harness inside the phone's own Alpine rootfs.
 *
 * The runtime ships in the APK: node, the dsh tree, the profile bundles and the Alpine libraries
 * are one archive (assets/bootstrap.tar.gz) unpacked once, so the app is usable the moment the
 * screen opens and never fetches an environment after install. The APK release is the only
 * upgrade path on purpose: a dsh that updated itself could change its own dependencies under a
 * build that was tested with one exact tree.
 *
 * The hands bridge (DshHandsClient) then serves the phone's screen to that same dsh over
 * loopback, which is what makes it able to operate apps.
 */
object DshRuntime {
    const val PORT = 8787
    /** Where `dsh-phone-hands` listens inside dsh; the hands client connects here. */
    const val HANDS_PORT = 8788

    private const val PREFIX = "/opt/dsh"
    private const val MARKER = "$PREFIX/.runtime-version"
    private const val BOOTSTRAP_ASSET = "bootstrap.bin"
    /** Bumped by the build; a mismatch re-unpacks the tree shipped with this APK. */
    private const val BUNDLE_VERSION = "dsh-0.2.2-rc.5-node-24.24.0-app-1.0.11"
    private val URL_PATTERN = Regex("""http://127\.0\.0\.1:\d+/\?token=[A-Za-z0-9_-]+""")

    @Volatile
    var lastResult: String = "not installed"
        private set

    val url: String get() = "http://127.0.0.1:$PORT/"

    /** The first authenticated URL found in one line of dsh's output, if any. */
    fun urlIn(line: String): String? = URL_PATTERN.find(line)?.value

    /** A short, read-only version label for the screen: the app decides, the tree follows. */
    val versionLabel: String get() = BUNDLE_VERSION

    /**
     * Unpack the runtime that ships in the APK, once.
     *
     * There is no download here on purpose: node, the dsh tree, the profile bundles and the
     * Alpine libraries come from assets/bootstrap.tar.gz, and a marker keyed by [BUNDLE_VERSION]
     * keeps later launches from touching the tree again.
     */
    suspend fun install(context: Context, onLine: ((String) -> Unit)? = null): ShellExecutor.ShellResult {
        ensureSandbox(context, onLine)
        val probe = ShellExecutor.execute(
            context = context,
            command = "cat $MARKER 2>/dev/null || echo none",
            timeout = 30_000,
        )
        if (probe.output.trim() == BUNDLE_VERSION) {
            lastResult = "ready"
            return probe
        }
        onLine?.invoke("dsh: 解压内置运行时（首次，约十几秒）…")
        copyAsset(context, BOOTSTRAP_ASSET)
        val result = ShellExecutor.execute(
            context = context,
            command = unpackScript(),
            timeout = 20 * 60_000,
            lineCallback = onLine,
        )
        lastResult = if (result.exitCode == 0) "ready" else "unpack failed (${result.exitCode})"
        return result
    }

    /** Stream one asset into the sandbox's /tmp, where the proot shell can see it. */
    private fun copyAsset(context: Context, name: String) {
        val target = File(context.filesDir, "alpine-rootfs/tmp/$name")
        target.parentFile?.mkdirs()
        // The build tool may rename a compressed asset, so try the names it could have picked.
        val candidates = listOf(name, "bootstrap.tar.gz", "bootstrap.tar")
        var opened = false
        for (candidate in candidates) {
            try {
                context.assets.open(candidate).use { input ->
                    target.outputStream().use { output -> input.copyTo(output, 1 shl 20) }
                }
                opened = true
                break
            } catch (_: Exception) {
                // try the next name
            }
        }
        if (!opened) throw IllegalStateException("内置运行时资源缺失（$name）")
    }

    /**
     * Run `dsh web` as the command of a long-lived shell session.
     *
     * A detached `setsid ... &` does not survive the PRoot session ending, so the server is
     * kept as the command itself: it lives exactly as long as this coroutine, and the URL it
     * prints arrives through [onLine].
     */
    suspend fun serve(context: Context, onLine: (String) -> Unit): ShellExecutor.ShellResult {
        ensureSandbox(context, onLine)
        val result = ShellExecutor.execute(
            context = context,
            command = serveScript(),
            timeout = 6 * 60 * 60 * 1000,
            lineCallback = onLine,
        )
        lastResult = if (result.exitCode == 0) "stopped" else "exited (${result.exitCode})"
        return result
    }

    /** Stop a running server (the coroutine above also ends when its shell dies). */
    suspend fun stop(context: Context) {
        ShellExecutor.execute(context = context, command = "pkill -f 'lib/bin[.]js' || true", timeout = 30_000)
        lastResult = "stopped"
    }

    /**
     * Serve the hands protocol on loopback (the standalone runner in the plugin package).
     *
     * The plugin can also be mounted inside dsh; this path is used until that mount is
     * reliable, and it speaks the same device protocol the hand connects to.
     */
    suspend fun serveHands(context: Context, onLine: (String) -> Unit): ShellExecutor.ShellResult {
        ensureSandbox(context, onLine)
        return ShellExecutor.execute(
            context = context,
            command = handsScript(),
            timeout = 6 * 60 * 60 * 1000,
            lineCallback = onLine,
        )
    }

    /**
     * The app boots its sandbox lazily, on the first shell command. Our screen can be the
     * first thing a person opens, so it has to boot it the same way ExecutionCoordinator does.
     */
    private suspend fun ensureSandbox(context: Context, onLine: ((String) -> Unit)? = null) {
        if (PRootKernel.isBooted) return
        onLine?.invoke("dsh: 启动手机里的 Linux 沙箱…")
        PRootKernel.boot(context)
    }

    private fun unpackScript(): String = """
        set -eu
        cd /
        tar -xzf /tmp/$BOOTSTRAP_ASSET
        # The archive carries the npm tree under its own name; it belongs inside /opt/dsh.
        if [ -d /node_modules ]; then
          mkdir -p /opt/dsh/lib
          rm -rf /opt/dsh/lib/node_modules
          mv /node_modules /opt/dsh/lib/node_modules
        fi
        # The CLI entry this app runs, and the profile link that keeps a second copy out.
        mkdir -p /opt/dsh/bin
        ln -sf ../lib/node_modules/@deepseek-ai/dsh/lib/bin.js /opt/dsh/bin/dsh
        mkdir -p /root/.dsh/profiles/web/node_modules
        ln -sfn /opt/dsh/lib/node_modules/@deepseek-ai/dsh/node_modules/@deepseek-ai \
                /root/.dsh/profiles/web/node_modules/@deepseek-ai
        rm -f /tmp/$BOOTSTRAP_ASSET
        echo '$BUNDLE_VERSION' > $MARKER
        echo "[dsh] runtime $BUNDLE_VERSION ready"
    """.trimIndent()

    private fun serveScript(): String = """
        set -eu
        PREFIX=$PREFIX
        # Match the node entry path, not the phrase in this script's own command line.
        pkill -f "lib/bin[.]js" 2>/dev/null || true
        sleep 1
        export PATH="${'$'}PREFIX/node/bin:${'$'}PATH"
        # Port 0: the OS picks one, so a stale instance cannot make this start fail.
        # The tree is fixed inside the APK, so nothing here reaches the network to update it.
        "${'$'}PREFIX/bin/dsh" --profile web --port 0 --no-open 2>&1 | tee -a /tmp/dsh-web.log
    """.trimIndent()

    private fun handsScript(): String = """
        set -eu
        HANDS=/root/.dsh/hands
        [ -f "${'$'}HANDS/standalone.mjs" ] || { echo "[hands] missing ${'$'}HANDS/standalone.mjs"; exit 2; }
        cd "${'$'}HANDS"
        exec ${'$'}PREFIX/node/bin/node standalone.mjs $HANDS_PORT
    """.trimIndent()
}
