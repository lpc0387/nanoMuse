package io.github.nanomuse.dsh

import android.content.Context
import android.util.Base64
import com.openminis.app.sandbox.ShellExecutor
import org.json.JSONObject
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * nanoMuse: joining a room from the phone.
 *
 * The hub shows a QR; the phone gets one line (`dshpeer://join?...`) by scanning it or pasting
 * it. That line is the whole credential, so it is written next to the plugin's mailbox and the
 * host is restarted: `dsh-peer` prefers that file over the profile config, which is what keeps
 * joining free of hand-edited YAML.
 */
object DshJoin {
    data class Target(val url: String, val seat: String, val token: String, val name: String, val code: String)

    /** Parse a join line, or throw with a sentence a person can act on. */
    fun parse(text: String): Target {
        val raw = text.trim()
        val query = when {
            raw.startsWith("dshpeer://", ignoreCase = true) -> raw.substringAfter('?', "")
            raw.contains("url=") -> raw
            else -> throw IllegalArgumentException("这不是加入文本：应以 dshpeer://join 开头")
        }
        val fields = mutableMapOf<String, String>()
        for (pair in query.split('&')) {
            if (pair.isBlank()) continue
            val key = pair.substringBefore('=')
            val value = URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8")
            fields[key] = value
        }
        val url = fields["url"].orEmpty()
        val seat = fields["seat"].orEmpty()
        val token = fields["token"].orEmpty()
        if (url.isBlank() || seat.isBlank() || token.isBlank()) {
            throw IllegalArgumentException("加入文本缺少 url、seat 或 token")
        }
        return Target(url, seat, token, fields["name"].orEmpty().ifBlank { seat }, fields["code"].orEmpty())
    }

    /**
     * Write the enrollment into the sandbox. Base64 keeps the JSON away from shell quoting; the
     * file is what the plugin reads on its next start.
     */
    suspend fun enroll(context: Context, target: Target): String {
        // A QR intent can arrive before the screen has booted anything: the write below is a
        // sandbox command, so the sandbox has to exist first.
        DshRuntime.bootSandbox(context)
        val payload = JSONObject().apply {
            put("url", target.url)
            put("seat", target.seat)
            put("token", target.token)
            put("name", target.name)
            put("code", target.code)
            put("joinedAt", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).format(Date()))
        }.toString()
        val encoded = Base64.encodeToString(payload.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val command = """
            set -eu
            mkdir -p /root/.dsh-peer
            printf %s '$encoded' | base64 -d > /root/.dsh-peer/seat.json
            # The same seat also goes into the profile, so a profile reload keeps the identity.
            node -e '
              const fs = require("node:fs")
              const file = "/root/.dsh/profiles/web/cordis.patch.yml"
              let text = fs.readFileSync(file, "utf8")
              text = text.replace(/(\n\s+seat:\s*)\S+/g, "${'$'}1${'$'}SEAT")
              fs.writeFileSync(file, text)
            ' || true
            wc -c < /root/.dsh-peer/seat.json
        """.trimIndent().replace("${'$'}SEAT", target.seat)
        val result = ShellExecutor.execute(context = context, command = command, timeout = 60_000)
        if (result.exitCode != 0) {
            throw IllegalStateException("写入失败：${result.output.takeLast(200)}")
        }
        return "/root/.dsh-peer/seat.json (${result.output.trim().lines().lastOrNull() ?: "?"} bytes)"
    }
}
