package com.pilot.bot

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

object SessionVault {
    private const val SNAPSHOT_COOLDOWN_MS = 60 * 60_000L
    private val snapshotCache = ConcurrentHashMap<String, Pair<String, Long>>()

    private fun vaultDir(ctx: Context, pkg: String): File =
        File(ctx.filesDir, "session_vault/${pkg.replace(Regex("[^a-zA-Z0-9._-]"), "_")}")

    /** Extracts candidate .ROBLOSECURITY cookies ordered from newest (Network WAL/DB) to oldest. */
    fun extractCookieCandidates(pkg: String): List<String> {
        // Put '-' at the end of [...] so POSIX regcomp never treats '.-%' as an invalid range!
        val cmd = """
            for f in \
              /data/data/$pkg/app_webview/Default/Network/Cookies-wal \
              /data/data/$pkg/app_webview/Default/Network/Cookies \
              /data/data/$pkg/app_webview/Default/Cookies-wal \
              /data/data/$pkg/app_webview/Default/Cookies \
              /data/data/$pkg/app_webview/Cookies-wal \
              /data/data/$pkg/app_webview/Cookies; do
              if [ -f "${'$'}f" ]; then
                grep -aoE '_\|WARNING:-DO-NOT-SHARE-THIS\.?--[A-Za-z0-9_.%-]{40,}' "${'$'}f" 2>/dev/null | tail -n 3
              fi
            done
        """.trimIndent()
        val raw = SuShell.exec(cmd)
        if (raw.isBlank()) return emptyList()
        return raw.lines()
            .map { it.trim() }
            .filter { it.length >= 40 }
            .distinct()
    }

    /** Extracts the primary .ROBLOSECURITY cookie from a clone's WebView SQLite/WAL files. */
    fun extractCookie(pkg: String): String {
        return extractCookieCandidates(pkg).firstOrNull().orEmpty()
    }

    enum class CookieStatus { VALID, REVOKED, NET_ERROR }

    data class CookieCheckOutcome(val status: CookieStatus, val username: String = "")

    /** Validates a cookie against Roblox auth API with distinction between revoked (401/403) vs network errors. */
    fun validateCookieDetailed(cookie: String): CookieCheckOutcome {
        if (cookie.length < 40) return CookieCheckOutcome(CookieStatus.REVOKED)
        return runCatching {
            val conn = (URL("https://users.roblox.com/v1/users/authenticated").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 3500
                readTimeout = 3500
                setRequestProperty("Cookie", ".ROBLOSECURITY=$cookie")
                setRequestProperty("Accept", "application/json")
            }
            val code = conn.responseCode
            val res = when (code) {
                200 -> {
                    val body = conn.inputStream.bufferedReader().readText()
                    val name = JSONObject(body).optString("name").orEmpty()
                    if (name.isNotEmpty()) CookieCheckOutcome(CookieStatus.VALID, name)
                    else CookieCheckOutcome(CookieStatus.REVOKED)
                }
                401, 403 -> CookieCheckOutcome(CookieStatus.REVOKED)
                else -> CookieCheckOutcome(CookieStatus.NET_ERROR)
            }
            conn.disconnect()
            res
        }.getOrDefault(CookieCheckOutcome(CookieStatus.NET_ERROR))
    }

    /** Validates a cookie against Roblox auth API. Returns username if valid, null if revoked/expired. */
    fun validateCookie(cookie: String): String? {
        val out = validateCookieDetailed(cookie)
        return if (out.status == CookieStatus.VALID) out.username else null
    }

    /** Calls POST auth.roblox.com/v2/logout with X-CSRF-Token handshake to kill the session server-side. */
    fun revokeServerToken(cookie: String): Boolean {
        if (cookie.length < 40) return false
        return runCatching {
            fun postLogout(csrf: String?): Pair<Int, String?> {
                val conn = (URL("https://auth.roblox.com/v2/logout").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 8000
                    readTimeout = 8000
                    setRequestProperty("Cookie", ".ROBLOSECURITY=$cookie")
                    setRequestProperty("Content-Length", "0")
                    if (!csrf.isNullOrEmpty()) setRequestProperty("x-csrf-token", csrf)
                }
                conn.outputStream.use { }
                val code = conn.responseCode
                val nextCsrf = conn.getHeaderField("x-csrf-token")
                conn.disconnect()
                return code to nextCsrf
            }
            val (code1, csrf) = postLogout(null)
            if (code1 == 200) return@runCatching true
            if (code1 == 403 && !csrf.isNullOrEmpty()) {
                val (code2, _) = postLogout(csrf)
                return@runCatching code2 == 200
            }
            false
        }.getOrDefault(false)
    }

    /** Saves a local snapshot of an ACTIVE clone's session files so UGPhone glitches can auto-recover. */
    fun snapshot(ctx: Context, pkg: String, username: String, force: Boolean = false): Boolean {
        if (username.isBlank() || username == "Empty") return false
        val now = System.currentTimeMillis()
        val dir = vaultDir(ctx, pkg)
        val tarFile = File(dir, "session.tar")
        val metaFile = File(dir, "meta.json")
        val cookieFile = File(dir, "cookie.dat")

        if (!force && tarFile.exists() && tarFile.length() > 0L && cookieFile.exists()) {
            val cached = snapshotCache[pkg]
            if (cached != null && cached.first.equals(username, ignoreCase = true) && (now - cached.second) < SNAPSHOT_COOLDOWN_MS) {
                return true
            }
            if (metaFile.exists()) {
                val metaOk = runCatching {
                    val m = JSONObject(metaFile.readText())
                    m.optString("user").equals(username, ignoreCase = true) && (now - m.optLong("ts", 0L)) < SNAPSHOT_COOLDOWN_MS
                }.getOrDefault(false)
                if (metaOk) {
                    snapshotCache[pkg] = username to now
                    return true
                }
            }
        }

        dir.mkdirs()
        // Never tar live WebView SQLite/WAL files while Roblox is running (causes UGPhone I/O stutter)
        if (!force && SuShell.exec("pidof $pkg 2>/dev/null").isNotBlank()) {
            snapshotCache[pkg] = username to now
            return false
        }
        val cookie = extractCookie(pkg)
        if (cookie.isBlank()) return false

        metaFile.writeText(
            JSONObject().put("pkg", pkg).put("user", username).put("ts", now).toString()
        )
        cookieFile.writeText(cookie)

        val tarPath = tarFile.absolutePath
        SuShell.exec(
            "cd /data/data/$pkg && tar -cf '$tarPath' app_webview shared_prefs 2>/dev/null; chmod 600 '$tarPath'"
        )
        snapshotCache[pkg] = username to now
        PilotCore.log("[VAULT] Snapshot saved for $username ($pkg)")
        return true
    }

    enum class RestoreResult { RESTORED, REVOKED, NO_BACKUP }

    /** Checks if a logged-out clone's vaulted session is still valid; restores on glitch or purges if password changed. */
    fun tryRestore(ctx: Context, pkg: String): Pair<RestoreResult, String> {
        val dir = vaultDir(ctx, pkg)
        val cookieFile = File(dir, "cookie.dat")
        val tarFile = File(dir, "session.tar")
        val metaFile = File(dir, "meta.json")
        if (!cookieFile.exists() || !tarFile.exists()) return RestoreResult.NO_BACKUP to ""

        val savedUser = runCatching { JSONObject(metaFile.readText()).optString("user") }.getOrDefault("")
        val cookie = cookieFile.readText().trim()
        val liveUser = validateCookie(cookie)

        if (liveUser == null) {
            deleteVault(ctx, pkg)
            PilotCore.log("[VAULT] Session revoked for $savedUser ($pkg) — snapshot purged")
            return RestoreResult.REVOKED to savedUser
        }

        SuShell.exec("am force-stop $pkg")
        val uid = SuShell.exec("stat -c '%u:%g' /data/data/$pkg 2>/dev/null").trim()
        SuShell.exec(
            "rm -rf /data/data/$pkg/app_webview /data/data/$pkg/shared_prefs && " +
            "tar -xf '${tarFile.absolutePath}' -C /data/data/$pkg 2>/dev/null && " +
            (if (uid.contains(":")) "chown -R $uid /data/data/$pkg/app_webview /data/data/$pkg/shared_prefs && " else "") +
            "restorecon -R /data/data/$pkg 2>/dev/null"
        )
        PilotCore.log("[VAULT] Restored local session for $liveUser ($pkg)")
        return RestoreResult.RESTORED to liveUser
    }

    fun deleteVault(ctx: Context, pkg: String) {
        snapshotCache.remove(pkg)
        vaultDir(ctx, pkg).deleteRecursively()
    }

    /** Full 3-step purge for !logout and !delete: server revoke -> vault wipe -> local clone wipe. */
    fun fullLogoutAndWipe(ctx: Context, pkg: String): Boolean {
        val liveCookie = extractCookie(pkg)
        val vaultCookie = runCatching { File(vaultDir(ctx, pkg), "cookie.dat").readText().trim() }.getOrDefault("")
        val tokenToKill = liveCookie.ifBlank { vaultCookie }

        val revoked = if (tokenToKill.isNotBlank()) revokeServerToken(tokenToKill) else false
        deleteVault(ctx, pkg)

        SuShell.exec(
            "am force-stop $pkg && " +
            "rm -rf /data/data/$pkg/app_webview/Default/Cookies* " +
            "/data/data/$pkg/app_webview/Cookies* " +
            "/data/data/$pkg/app_webview/Default/Local\\ Storage " +
            "/data/data/$pkg/shared_prefs/*"
        )
        PilotCore.log("[VAULT] Full logout wipe complete for $pkg (serverRevoked=$revoked)")
        return revoked
    }
}