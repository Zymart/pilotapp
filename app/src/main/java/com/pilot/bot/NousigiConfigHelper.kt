package com.pilot.bot

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * Safe root reader/writer for Nousigi Hub JSON configs in:
 *   `/storage/emulated/0/Delta/Workspace/Nousigi Hub/<Username>_<GameName>.json`
 *   `/storage/emulated/0/Delta/Workspace/Nousigi Hub/UI_library.json`
 *
 * Uses atomic temp-file writes (`cat > tmp && mv tmp target`) so a clone crash or
 * concurrent Roblox read can NEVER corrupt a Nousigi config file.
 */
object NousigiConfigHelper {
    private val CANDIDATE_DIRS = listOf(
        "/storage/emulated/0/Delta/Workspace/Nousigi Hub",
        "/storage/emulated/0/Delta/Workspace/NousigiHub"
    )

    fun resolveHubDir(): String {
        for (d in CANDIDATE_DIRS) {
            val ok = SuShell.exec("[ -d '$d' ] && echo YES").trim()
            if (ok == "YES") return d
        }
        return CANDIDATE_DIRS.first()
    }

    private fun safeShellPath(s: String): String = s.replace("'", "'\\''")

    private fun isSafeFilename(name: String): Boolean {
        val clean = name.trim()
        return clean.isNotEmpty() &&
            !clean.contains("/") &&
            !clean.contains("\\") &&
            !clean.contains("..") &&
            clean.endsWith(".json", ignoreCase = true)
    }

    /** Lists all `<Username>_<Game>.json` configs + `UI_library.json` in Nousigi Hub. */
    fun listConfigs(ctx: Context): JSONObject {
        val dir = resolveHubDir()
        val raw = SuShell.exec(
            "if [ -d '${safeShellPath(dir)}' ]; then " +
                "for f in '${safeShellPath(dir)}'/*.json; do " +
                "[ -f \"\$f\" ] || continue; " +
                "bn=\$(basename \"\$f\"); sz=\$(stat -c '%s' \"\$f\" 2>/dev/null || echo 0); " +
                "echo \"\$bn|\$sz\"; done; fi",
            timeoutMs = 8_000L
        )
        val filesArr = JSONArray()
        var hasUiLib = false
        for (line in raw.lines()) {
            val parts = line.trim().split('|')
            if (parts.size < 2) continue
            val name = parts[0].trim()
            val size = parts[1].trim().toLongOrNull() ?: 0L
            if (name.equals("UI_library.json", ignoreCase = true)) {
                hasUiLib = true
                continue
            }
            if (name.equals("IgnoreServerID.json", ignoreCase = true)) continue
            if (!name.endsWith(".json", ignoreCase = true)) continue
            val stem = name.removeSuffix(".json")
            val lastUnderscore = stem.lastIndexOf('_')
            val user = if (lastUnderscore > 0) stem.substring(0, lastUnderscore) else stem
            val game = if (lastUnderscore > 0) stem.substring(lastUnderscore + 1) else ""
            filesArr.put(
                JSONObject()
                    .put("name", name)
                    .put("user", user)
                    .put("game", game)
                    .put("size", size)
            )
        }

        val slotsArr = JSONArray()
        val scan = PilotCore.cachedScan.ifEmpty { PilotCore.scanRbx(ctx, fastCheck = true) }
        scan.filter { it.user.isNotBlank() && it.user != "Empty" }.forEach { a ->
            slotsArr.put(
                JSONObject()
                    .put("pkg", a.pkg)
                    .put("user", a.user)
                    .put("status", a.status)
            )
        }

        return JSONObject()
            .put("dir", dir)
            .put("has_ui_library", hasUiLib)
            .put("files", filesArr)
            .put("slots", slotsArr)
    }

    private fun resolveTargetFilename(
        ctx: Context,
        account: String,
        filename: String,
        game: String,
        allowCreate: Boolean = false
    ): Triple<String, String, String>? {
        val dir = resolveHubDir()
        val cleanFile = filename.trim()
        if (cleanFile.equals("UI_library.json", ignoreCase = true)) {
            return Triple(dir, "UI_library.json", "UI_library")
        }
        if (cleanFile.isNotEmpty() && isSafeFilename(cleanFile)) {
            val stem = cleanFile.removeSuffix(".json")
            val user = stem.substringBeforeLast('_', stem)
            return Triple(dir, cleanFile, user)
        }

        val listed = listConfigs(ctx)
        val files = listed.optJSONArray("files") ?: JSONArray()
        val cleanAcc = account.trim()
        val cleanGame = game.trim().ifEmpty { "AnimeAdventures" }

        // 1. Exact username + game match (case-insensitive)
        if (cleanAcc.isNotEmpty()) {
            for (i in 0 until files.length()) {
                val o = files.optJSONObject(i) ?: continue
                val u = o.optString("user")
                val g = o.optString("game")
                if (u.equals(cleanAcc, ignoreCase = true) &&
                    (g.equals(cleanGame, ignoreCase = true) || g.isBlank())
                ) {
                    return Triple(dir, o.optString("name"), u)
                }
            }
            // 2. Exact username match for ANY game
            for (i in 0 until files.length()) {
                val o = files.optJSONObject(i) ?: continue
                val u = o.optString("user")
                if (u.equals(cleanAcc, ignoreCase = true)) {
                    return Triple(dir, o.optString("name"), u)
                }
            }
            // 3. Partial username match
            for (i in 0 until files.length()) {
                val o = files.optJSONObject(i) ?: continue
                val u = o.optString("user")
                if (u.contains(cleanAcc, ignoreCase = true)) {
                    return Triple(dir, o.optString("name"), u)
                }
            }
            if (allowCreate) {
                val safeUser = cleanAcc.replace(Regex("[^a-zA-Z0-9._-]"), "")
                val safeGame = cleanGame.replace(Regex("[^a-zA-Z0-9._-]"), "").ifEmpty { "AnimeAdventures" }
                if (safeUser.isNotEmpty()) {
                    return Triple(dir, "${safeUser}_${safeGame}.json", safeUser)
                }
            }
            return null
        }

        // No account specified: pick the first config belonging to an active slot, else first file
        val activeUsers = HashSet<String>()
        val slots = listed.optJSONArray("slots") ?: JSONArray()
        for (i in 0 until slots.length()) {
            val u = slots.optJSONObject(i)?.optString("user").orEmpty()
            if (u.isNotBlank()) activeUsers.add(u.lowercase())
        }
        for (i in 0 until files.length()) {
            val o = files.optJSONObject(i) ?: continue
            val u = o.optString("user")
            if (u.lowercase() in activeUsers) {
                return Triple(dir, o.optString("name"), u)
            }
        }
        if (files.length() > 0) {
            val first = files.optJSONObject(0)!!
            return Triple(dir, first.optString("name"), first.optString("user"))
        }
        if (allowCreate && activeUsers.isNotEmpty()) {
            val firstSlotUser = slots.optJSONObject(0)?.optString("user").orEmpty()
            val safeGame = cleanGame.replace(Regex("[^a-zA-Z0-9._-]"), "").ifEmpty { "AnimeAdventures" }
            if (firstSlotUser.isNotEmpty()) {
                return Triple(dir, "${firstSlotUser}_${safeGame}.json", firstSlotUser)
            }
        }
        return null
    }

    private fun readJsonFileRaw(ctx: Context, fullPath: String): String? {
        val staged = File(ctx.cacheDir, "ns_read_${System.nanoTime()}.json")
        try {
            val res = SuShell.exec(
                "if [ -f '${safeShellPath(fullPath)}' ]; then " +
                    "cat '${safeShellPath(fullPath)}' > '${staged.absolutePath}' && chmod 666 '${staged.absolutePath}' && echo OK; " +
                    "fi",
                timeoutMs = 10_000L
            ).trim()
            if (res != "OK" || !staged.exists()) return null
            return staged.readText(Charsets.UTF_8)
        } finally {
            runCatching { staged.delete() }
        }
    }

    private fun writeJsonFileAtomic(ctx: Context, dir: String, filename: String, jsonText: String): Boolean {
        val staged = File(ctx.cacheDir, "ns_write_${System.nanoTime()}.json")
        try {
            FileOutputStream(staged).use { it.write(jsonText.toByteArray(Charsets.UTF_8)) }
            val fullPath = "$dir/$filename"
            val tmpPath = "$dir/.$filename.tmp"
            val res = SuShell.exec(
                "mkdir -p '${safeShellPath(dir)}' && " +
                    "cat '${staged.absolutePath}' > '${safeShellPath(tmpPath)}' && " +
                    "chmod 666 '${safeShellPath(tmpPath)}' && " +
                    "mv -f '${safeShellPath(tmpPath)}' '${safeShellPath(fullPath)}' && " +
                    "chmod 666 '${safeShellPath(fullPath)}' && echo OK",
                timeoutMs = 10_000L
            ).trim()
            return res == "OK"
        } finally {
            runCatching { staged.delete() }
        }
    }

    /** Reads a Nousigi config JSON file (or `UI_library.json`). */
    fun readConfig(ctx: Context, account: String, filename: String, game: String): Pair<Boolean, JSONObject> {
        val resolved = resolveTargetFilename(ctx, account, filename, game, allowCreate = false)
            ?: return false to JSONObject().put("error", "No matching Nousigi config file found on this device.")
        val (dir, fname, user) = resolved
        val fullPath = "$dir/$fname"
        val text = readJsonFileRaw(ctx, fullPath)
            ?: return false to JSONObject().put("error", "Could not read `$fname`.")
        val parsed = runCatching { JSONObject(text) }.getOrNull()
            ?: return false to JSONObject().put("error", "File `$fname` is not valid JSON.")

        val stem = fname.removeSuffix(".json")
        val gameName = if (fname.equals("UI_library.json", true)) "UI_library" else stem.substringAfterLast('_', "")
        return true to JSONObject()
            .put("dir", dir)
            .put("filename", fname)
            .put("user", user)
            .put("game", gameName)
            .put("size", text.length)
            .put("json_text", parsed.toString())
    }

    /** Resets all booleans inside an existing Nousigi JSON tree to `false` (matches Nousigi's in-game Exact Import!). */
    private fun resetBooleansToFalse(obj: JSONObject) {
        val keys = obj.keys()
        val keyList = mutableListOf<String>()
        while (keys.hasNext()) keyList.add(keys.next())
        for (k in keyList) {
            when (val v = obj.opt(k)) {
                is Boolean -> obj.put(k, false)
                is JSONObject -> resetBooleansToFalse(v)
            }
        }
    }

    /** Deep-merges `src` into `dst` (nested JSONObjects merge recursively; primitives & arrays overwrite). */
    private fun deepMerge(dst: JSONObject, src: JSONObject) {
        val keys = src.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val sv = src.opt(k)
            val dv = dst.opt(k)
            if (sv is JSONObject && dv is JSONObject) {
                deepMerge(dv, sv)
            } else {
                dst.put(k, sv)
            }
        }
    }

    /** Navigates/creates a nested section path inside `root` and deep-merges `updates` into it. */
    private fun applyPatchAtPath(root: JSONObject, sectionPath: List<String>, updates: JSONObject) {
        var cur = root
        for (seg in sectionPath) {
            val existing = cur.optJSONObject(seg)
            if (existing != null) {
                cur = existing
            } else {
                val created = JSONObject()
                cur.put(seg, created)
                cur = created
            }
        }
        deepMerge(cur, updates)
    }

    private fun resolveTargetFilesForBatch(
        ctx: Context,
        account: String,
        filename: String,
        game: String,
        allAccounts: Boolean
    ): List<Triple<String, String, String>> {
        if (!allAccounts) {
            val single = resolveTargetFilename(ctx, account, filename, game, allowCreate = true)
            return if (single != null) listOf(single) else emptyList()
        }
        val dir = resolveHubDir()
        val cleanGame = game.trim().ifEmpty { "AnimeAdventures" }
        val listed = listConfigs(ctx)
        val files = listed.optJSONArray("files") ?: JSONArray()
        val targets = LinkedHashMap<String, Triple<String, String, String>>()
        for (i in 0 until files.length()) {
            val o = files.optJSONObject(i) ?: continue
            val fn = o.optString("name")
            val u = o.optString("user")
            val g = o.optString("game")
            if (g.isBlank() || g.equals(cleanGame, ignoreCase = true)) {
                targets[fn.lowercase()] = Triple(dir, fn, u)
            }
        }
        // Also create configs for any active logged-in slot that doesn't have one yet
        val slots = listed.optJSONArray("slots") ?: JSONArray()
        val safeGame = cleanGame.replace(Regex("[^a-zA-Z0-9._-]"), "").ifEmpty { "AnimeAdventures" }
        for (i in 0 until slots.length()) {
            val u = slots.optJSONObject(i)?.optString("user").orEmpty().trim()
            if (u.isEmpty() || u == "Empty") continue
            val existsForUser = targets.values.any { it.third.equals(u, ignoreCase = true) }
            if (!existsForUser) {
                val fn = "${u}_${safeGame}.json"
                targets[fn.lowercase()] = Triple(dir, fn, u)
            }
        }
        return targets.values.toList()
    }

    /** Patches specific keys inside a section (or `UI_library.json`) on 1 account or all accounts on this phone. */
    fun patchConfig(
        ctx: Context,
        account: String,
        filename: String,
        game: String,
        sectionPath: List<String>,
        updates: JSONObject,
        allAccounts: Boolean
    ): Pair<Boolean, JSONObject> {
        val isUiLib = filename.equals("UI_library.json", ignoreCase = true)
        val targets = if (isUiLib) {
            listOf(Triple(resolveHubDir(), "UI_library.json", "UI_library"))
        } else {
            resolveTargetFilesForBatch(ctx, account, filename, game, allAccounts)
        }
        if (targets.isEmpty()) {
            return false to JSONObject().put("error", "No matching Nousigi config file found on this device.")
        }

        val updatedNames = JSONArray()
        var lastWrittenJson = ""
        for ((dir, fname, _) in targets) {
            val existingRaw = readJsonFileRaw(ctx, "$dir/$fname")
            val rootObj = existingRaw?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
            applyPatchAtPath(rootObj, sectionPath, updates)
            val serialized = rootObj.toString()
            if (writeJsonFileAtomic(ctx, dir, fname, serialized)) {
                updatedNames.put(fname)
                lastWrittenJson = serialized
            }
        }
        if (updatedNames.length() == 0) {
            return false to JSONObject().put("error", "Failed to write updated Nousigi config file(s).")
        }
        PilotCore.log("[NOUSIGI] Patched ${updatedNames.length()} config file(s) (${sectionPath.joinToString(" > ").ifEmpty { "root" }})")
        return true to JSONObject()
            .put("count", updatedNames.length())
            .put("updated_files", updatedNames)
            .put("json_text", if (updatedNames.length() == 1) lastWrittenJson else "")
    }

    /**
     * Imports a full/partial Nousigi config JSON (converted from `getgenv().Config = { ... }` or raw JSON):
     * - `mode == "exact"`: resets all existing booleans to `false` first, then deep-merges imported keys
     *   (matches Nousigi's in-game Import Config while keeping all default fields valid!).
     * - `mode == "merge"`: keeps all existing settings and only overwrites keys present in `importObj`.
     * - `preserveWebhook == true`: preserves existing `Webhook.URL` & `Webhook.Mention` when the import
     *   has no URL or placeholder `"0"`.
     */
    fun importConfig(
        ctx: Context,
        account: String,
        filename: String,
        game: String,
        importObj: JSONObject,
        mode: String = "exact",
        preserveWebhook: Boolean = true,
        preserveParty: Boolean = false,
        allAccounts: Boolean = false
    ): Pair<Boolean, JSONObject> {
        val targets = resolveTargetFilesForBatch(ctx, account, filename, game, allAccounts)
        if (targets.isEmpty()) {
            return false to JSONObject().put("error", "No matching Nousigi account/config found on this device.")
        }

        val isExact = mode.equals("exact", ignoreCase = true)
        val updatedNames = JSONArray()
        for ((dir, fname, _) in targets) {
            val existingRaw = readJsonFileRaw(ctx, "$dir/$fname")
            val baseObj = existingRaw?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()

            val oldWebhook = baseObj.optJSONObject("Webhook")?.let { JSONObject(it.toString()) }
            val oldParty = baseObj.optJSONObject("Party")?.let { JSONObject(it.toString()) }

            if (isExact) {
                resetBooleansToFalse(baseObj)
            }
            val importCopy = JSONObject(importObj.toString())
            deepMerge(baseObj, importCopy)

            if (preserveWebhook && oldWebhook != null) {
                val curWh = baseObj.optJSONObject("Webhook") ?: JSONObject().also { baseObj.put("Webhook", it) }
                val impUrl = importCopy.optJSONObject("Webhook")?.optString("URL").orEmpty().trim()
                val oldUrl = oldWebhook.optString("URL").trim()
                if (oldUrl.startsWith("http", ignoreCase = true) && (impUrl.isEmpty() || impUrl == "0")) {
                    curWh.put("URL", oldUrl)
                }
                val impMention = importCopy.optJSONObject("Webhook")?.optString("Mention").orEmpty().trim()
                val oldMention = oldWebhook.optString("Mention").trim()
                if (oldMention.isNotEmpty() && oldMention != "0" && (impMention.isEmpty() || impMention == "0")) {
                    curWh.put("Mention", oldMention)
                }
            }
            if (preserveParty && oldParty != null) {
                baseObj.put("Party", oldParty)
            }

            if (writeJsonFileAtomic(ctx, dir, fname, baseObj.toString())) {
                updatedNames.put(fname)
            }
        }

        if (updatedNames.length() == 0) {
            return false to JSONObject().put("error", "Failed to write imported Nousigi config file(s).")
        }
        PilotCore.log("[NOUSIGI] Imported config (${if (isExact) "exact" else "merge"}) to ${updatedNames.length()} file(s)")
        return true to JSONObject()
            .put("count", updatedNames.length())
            .put("updated_files", updatedNames)
            .put("mode", if (isExact) "exact" else "merge")
    }
}
