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
    /** The marker, relative to the rootfs: the app writes it, the sandbox reads it. */
    private const val MARKER_REL = "opt/dsh/.runtime-version"
    private const val MARKER = "/$MARKER_REL"
    private const val BOOTSTRAP_ASSET = "bootstrap.bin"
    /** What has to exist after an unpack for the start script to have a chance. */
    private val REQUIRED = listOf(
        "opt/dsh/node/bin/node",
        "opt/dsh/lib/node_modules/@deepseek-ai/dsh/lib/bin.js",
        "root/.dsh/hands/standalone.mjs",
    )
    /** Bumped by the build; a mismatch re-unpacks the tree shipped with this APK. */
    private const val BUNDLE_VERSION = "dsh-0.2.2-rc.5-node-24.24.0-app-1.0.15-v1"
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
        // The marker is read from the app side: a sandbox command can be preceded by the
        // sandbox's own chatter, and comparing that to the version re-unpacked the tree on
        // every restart, which is how a running server lost its files underneath itself.
        val rootfs = File(context.filesDir, "alpine-rootfs")
        val marker = File(rootfs, MARKER_REL)
        if (marker.isFile && marker.readText().trim() == BUNDLE_VERSION) {
            lastResult = "ready"
            return ShellExecutor.execute(context = context, command = "echo ready", timeout = 30_000)
        }
        // The archive is unpacked here, not inside the sandbox. Two reasons, both measured:
        // PRoot intercepts every write (minutes for 51 000 files), and Android does not let an
        // app execute a program it keeps in its own data directory, so the sandbox's busybox
        // cannot be run directly either. The platform's own tar does the whole job, links and
        // marker included, in a single shell command.
        val staged = File(context.cacheDir, "bootstrap.bin")
        onLine?.invoke("dsh: 准备内置运行时…")
        copyAsset(context, BOOTSTRAP_ASSET, staged)
        val started = System.currentTimeMillis()
        onLine?.invoke("dsh: 解压内置运行时（约 680 MB）…")
        val (code, output) = unpack(rootfs, staged)
        val seconds = (System.currentTimeMillis() - started) / 1000.0
        staged.delete()
        onLine?.invoke("dsh: 解压完成（tar 退出码 $code，${"%.1f".format(seconds)} 秒）")
        if (code != 0) throw IllegalStateException("解压失败：${output.takeLast(300)}")
        // Fail loudly if the tree is not what the start script expects.
        for (required in REQUIRED) {
            if (!File(rootfs, required).exists()) throw IllegalStateException("解压后缺少 $required")
        }
        lastResult = "ready"
        return ShellExecutor.execute(context = context, command = "cat $MARKER", timeout = 30_000)
    }

    /**
     * Unpack the archive and put it in place: one shell command, no PRoot.
     *
     * The archive carries `node_modules` at its root (Windows tar has no path substitution), so
     * it is moved under the prefix first. Windows cannot store Unix modes, so the two files that
     * have to be executable are set here; everything else keeps the mode the tar header says.
     */
    private fun unpack(rootfs: File, staged: File): Pair<Int, String> {
        val root = rootfs.path
        val modules = "$root/opt/dsh/lib/node_modules"
        val script = listOf(
            "set -e",
            "/system/bin/tar -xzf '$staged' -C '$root'",
            "mkdir -p '$root/opt/dsh/lib'",
            "rm -rf '$modules'",
            "mv '$root/node_modules' '$modules'",
            "chmod 755 '$root/opt/dsh/node/bin/node'",
            "chmod 755 '$modules/@deepseek-ai/dsh/lib/bin.js'",
            // The command tools spawn these: bash for tool-bash, rg for the ripgrep-backed
            // search. The archive is built on Windows (no exec bit), so set them here.
            "chmod 755 '$root/bin/bash' 2>/dev/null || true",
            "chmod 755 '$modules/@vscode/ripgrep-linux-arm64/bin/rg' 2>/dev/null || true",
            "mkdir -p '$root/opt/dsh/bin' '$root/root/.dsh/profiles/web/node_modules'",
            "ln -sf ../lib/node_modules/@deepseek-ai/dsh/lib/bin.js '$root/opt/dsh/bin/dsh'",
            "ln -sfn '$modules/@deepseek-ai/dsh/node_modules/@deepseek-ai' " +
                "'$root/root/.dsh/profiles/web/node_modules/@deepseek-ai'",
            "echo '$BUNDLE_VERSION' > '$root/$MARKER_REL'",
        ).joinToString("\n")
        val process = ProcessBuilder("/system/bin/sh", "-c", script).redirectErrorStream(true).start()
        val text = process.inputStream.bufferedReader().use { it.readText() }
        return process.waitFor() to text
    }

    /** Stream one asset into a file the extractor can read. */
    private fun copyAsset(context: Context, name: String, target: File) {
        target.parentFile?.mkdirs()
        // The build tool may rename a compressed asset, so try the names it could have picked.
        val candidates = listOf(name, "bootstrap.tar.gz", "bootstrap.tar")
        for (candidate in candidates) {
            try {
                context.assets.open(candidate).use { input ->
                    target.outputStream().use { output -> input.copyTo(output, 1 shl 20) }
                }
                return
            } catch (_: Exception) {
                // try the next name
            }
        }
        throw IllegalStateException("内置运行时资源缺失（$name）")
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
        // Both halves: the dsh server and the hands bridge. The server is started as
        // /opt/dsh/bin/dsh (a symlink), so its argv never contains "lib/bin.js"; match that
        // path too or the old process outlives the screen and the next start runs a second one.
        ShellExecutor.execute(
            context = context,
            command = "pkill -f 'bin/[d]sh --profile web' || true; pkill -f 'lib/bin[.]js' || true; pkill -f 'standalone[.]mjs' || true; sleep 1; echo stopped",
            timeout = 30_000,
        )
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
        // One bridge at a time, killed from outside: the pattern is bracketed so this command
        // cannot match itself, and the hands script must not carry a pkill of its own (its
        // command line mentions `standalone.mjs`, so it would kill the shell that runs it).
        ShellExecutor.execute(
            context = context,
            command = "pkill -f 'standalone[.]mjs' || true",
            timeout = 30_000,
        )
        return ShellExecutor.execute(
            context = context,
            command = handsScript(),
            timeout = 6 * 60 * 60 * 1000,
            lineCallback = onLine,
        )
    }

    /**
     * Boot the sandbox on demand.
     *
     * The join path runs before the screen has started anything (a QR intent opens the app and
     * immediately writes the seat), so it has to boot the sandbox itself.
     */
    suspend fun bootSandbox(context: Context) = ensureSandbox(context, null)

    /**
     * The app boots its sandbox lazily, on the first shell command. Our screen can be the
     * first thing a person opens, so it has to boot it the same way ExecutionCoordinator does.
     */
    private suspend fun ensureSandbox(context: Context, onLine: ((String) -> Unit)? = null) {
        if (PRootKernel.isBooted) return
        onLine?.invoke("dsh: 启动手机里的 Linux 沙箱…")
        PRootKernel.boot(context)
    }

    private fun serveScript(): String = """
        set -eu
        PREFIX=$PREFIX
        # One server at a time. Node's argv keeps the path it was started with (/opt/dsh/bin/dsh,
        # a symlink), so the old "lib/bin[.]js" pattern matched nothing and a recreated screen
        # left the previous server alive; two servers on one profile is what made the second
        # one die and the page show ERR_CONNECTION_REFUSED. The bracket keeps pkill from
        # matching this script's own command line.
        pkill -f "bin/[d]sh --profile web" 2>/dev/null || true
        pkill -f "lib/bin[.]js" 2>/dev/null || true
        sleep 1
        export PATH="${'$'}PREFIX/node/bin:${'$'}PATH"
        # Alpine's node reads ICU from the data file, not from the binary: without it every
        # locale call throws and half the profile fails to import. The file ships in the APK.
        export NODE_ICU_DATA=/usr/share/icu/76.1
        # One honest line about the runtime, so a screen full of plugin errors is diagnosable.
        "${'$'}PREFIX/node/bin/node" -p "'node '+process.version+' icu '+process.versions.icu+' small='+process.config.variables.icu_small+' tz '+Intl.DateTimeFormat().resolvedOptions().timeZone" 2>&1 || true
        # Port 0: the OS picks one, so a stale instance cannot make this start fail.
        # The tree is fixed inside the APK, so nothing here reaches the network to update it.
        "${'$'}PREFIX/bin/dsh" --profile web --port 0 --no-open 2>&1 | tee -a /tmp/dsh-web.log
    """.trimIndent()

    private fun handsScript(): String = """
        set -eu
        HANDS=/root/.dsh/hands
        [ -f "${'$'}HANDS/standalone.mjs" ] || { echo "[hands] missing ${'$'}HANDS/standalone.mjs"; exit 2; }
        cd "${'$'}HANDS"
        export NODE_ICU_DATA=/usr/share/icu/76.1
        exec $PREFIX/node/bin/node standalone.mjs $HANDS_PORT
    """.trimIndent()
}
