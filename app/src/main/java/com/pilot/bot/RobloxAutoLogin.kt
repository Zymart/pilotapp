package com.pilot.bot

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

data class LoginResult(val success: Boolean, val message: String)

/**
 * Fullscreen-Maximized Roblox Clone Auto-Login:
 * 1) Maximizes the clone window to full display (0, 0, fullW, fullH) so buttons & fields are large and centered.
 * 2) Handles "All accounts | Manage" switcher -> "Log into another account", Landing "Log In",
 *    XML EditTexts + Tab-assisted fullscreen coordinates, Arkose CAPTCHA alert, and 2FA Backup Code.
 */
object RobloxAutoLogin {
    private val mainHandler = Handler(Looper.getMainLooper())

    private data class UiNode(
        val cls: String,
        val text: String,
        val desc: String,
        val resId: String,
        val cx: Int,
        val cy: Int,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val enabled: Boolean
    ) {
        val label: String get() = text.ifEmpty { desc }
    }

    fun performLogin(
        ctx: Context,
        pkg: String,
        username: String,
        passwordChars: CharArray,
        backupCode: String = "",
        onCaptchaAlert: (() -> Unit)? = null
    ): LoginResult {
        val cleanUser = username.trim()
        val cleanPass = String(passwordChars)
        val cleanBackup = backupCode.trim()

        try {
            if (cleanUser.isEmpty() || cleanPass.isEmpty()) {
                return LoginResult(false, "Username or password cannot be empty.")
            }

            PilotCore.log("[LOGIN] Starting fullscreen login for $cleanUser on $pkg...")
            Rejoiner.restoreNativeWindowingDefaults()
            SuShell.exec("am force-stop $pkg; killall -9 $pkg 2>/dev/null")
            Thread.sleep(450L)
            val (rawW, rawH) = PilotCore.getDisplaySize(ctx)
            val (_, headerH, statusBarH) = Rejoiner.getFloatingMetrics(ctx)
            val fullRect = Rect(4, max(statusBarH, 24) + headerH + 2, max(rawW, rawH) - 4, min(rawW, rawH) - 6)
            Rejoiner.syncAppClonerBounds(pkg, fullRect)
            SuShell.exec(
                "(am start --windowingMode 1 -p $pkg -a android.intent.action.MAIN -c android.intent.category.LAUNCHER >/dev/null 2>&1 || " +
                    "monkey -p $pkg -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1)"
            )
            Thread.sleep(3200L)

            var box: Rect = maximizeCloneFullscreen(ctx, pkg)
            var credentialsEntered = false
            var captchaNotified = false
            var backupEntered = false
            var fieldMisses = 0

            val deadline = System.currentTimeMillis() + 95_000L
            while (System.currentTimeMillis() < deadline) {
                // 1. Check if a VALID .ROBLOSECURITY cookie is now saved on disk
                val cookie = SessionVault.extractCookie(pkg)
                if (cookie.length >= 40) {
                    val validatedUser = SessionVault.validateCookie(cookie)
                    if (!validatedUser.isNullOrEmpty()) {
                        ctx.applicationContext.getSharedPreferences("pilot_hist", Context.MODE_PRIVATE)
                            .edit().putString(pkg, validatedUser).apply()
                        SessionVault.snapshot(ctx, pkg, validatedUser)
                        PilotCore.scanRbx(ctx)
                        PilotCore.log("[LOGIN] Success! $validatedUser logged into $pkg")
                        return LoginResult(true, "Logged **$validatedUser** into `$pkg` and saved session to Vault.")
                    }
                }

                // Keep clone focused in foreground
                SuShell.exec(
                    "(am start --windowingMode 1 -p $pkg -a android.intent.action.MAIN -c android.intent.category.LAUNCHER --activity-reorder-to-front --activity-single-top >/dev/null 2>&1 || " +
                        "monkey -p $pkg -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1)"
                )
                box = maximizeCloneFullscreen(ctx, pkg)

                val xml = dumpUiXmlFast()
                val lowXml = xml.lowercase()
                val nodes = parseNodes(xml)

                // 2. Check for explicit Roblox error messages
                if (lowXml.contains("incorrect username or password") ||
                    lowXml.contains("wrong password") ||
                    lowXml.contains("account has been moderated") ||
                    lowXml.contains("account is locked")
                ) {
                    return LoginResult(false, "Roblox rejected credentials for **$cleanUser** on `$pkg` (incorrect username/password or locked).")
                }

                // 3. Handle "All accounts | Manage" account switcher screen
                val onAccountSwitcher = lowXml.contains("all accounts") ||
                    lowXml.contains("log into another account") ||
                    lowXml.contains("add account") ||
                    lowXml.contains("use another account") ||
                    lowXml.contains("switch account")

                if (onAccountSwitcher && !credentialsEntered) {
                    val switchBtn = nodes.firstOrNull { n ->
                        val l = n.label.lowercase()
                        n.enabled && n.cy > 60 &&
                            (l.contains("log into another account") ||
                                l.contains("add account") ||
                                l.contains("use another account") ||
                                l == "log in" ||
                                l == "login")
                    }
                    if (switchBtn != null) {
                        PilotCore.log("[LOGIN] Tapping '${switchBtn.label}' on account switcher...")
                        SuShell.exec("input tap ${switchBtn.cx} ${switchBtn.cy}")
                    } else {
                        val tx = (box.left + box.right) / 2
                        val ty = box.top + ((box.bottom - box.top) * 0.88f).toInt()
                        PilotCore.log("[LOGIN] Tapping fullscreen bottom 'Log into another account' ($tx, $ty)...")
                        SuShell.exec("input tap $tx $ty")
                    }
                    Thread.sleep(2200L)
                    continue
                }

                // 4. Handle initial Roblox landing screen ("Sign Up" / "Log In" buttons)
                val editBoxes = nodes.filter { it.cls.contains("EditText", ignoreCase = true) && it.cy > 60 }
                if (editBoxes.isEmpty() && !credentialsEntered) {
                    val landingLogin = nodes.firstOrNull { n ->
                        val l = n.label.lowercase()
                        n.enabled && n.cy > 60 && (l == "log in" || l == "login")
                    }
                    if (landingLogin != null) {
                        PilotCore.log("[LOGIN] Tapping landing 'Log In' button at (${landingLogin.cx}, ${landingLogin.cy})...")
                        SuShell.exec("input tap ${landingLogin.cx} ${landingLogin.cy}")
                        Thread.sleep(2200L)
                        continue
                    }
                }

                // 5. Handle Arkose CAPTCHA puzzle
                if (lowXml.contains("verification") && (lowXml.contains("puzzle") || lowXml.contains("pick the") || lowXml.contains("arkose") || lowXml.contains("verify"))) {
                    if (!captchaNotified) {
                        captchaNotified = true
                        PilotCore.log("[LOGIN] CAPTCHA puzzle detected on $pkg — waiting up to 90s for user...")
                        onCaptchaAlert?.invoke()
                    }
                    Thread.sleep(2500L)
                    continue
                }

                // 6. Handle 2-Step Verification / Backup Code
                if (credentialsEntered && (lowXml.contains("2-step") || lowXml.contains("verification code") || lowXml.contains("security code") || lowXml.contains("backup code"))) {
                    val altMethod = nodes.firstOrNull { n ->
                        val l = n.label.lowercase()
                        l.contains("another verification method") || l.contains("backup code") || l.contains("recovery code")
                    }
                    if (altMethod != null && !lowXml.contains("enter backup")) {
                        SuShell.exec("input tap ${altMethod.cx} ${altMethod.cy}")
                        Thread.sleep(1500L)
                        continue
                    }
                    if (cleanBackup.isNotEmpty() && !backupEntered) {
                        val codeBox = editBoxes.firstOrNull()
                        val cx = codeBox?.cx ?: ((box.left + box.right) / 2)
                        val cy = codeBox?.cy ?: (box.top + ((box.bottom - box.top) * 0.45f).toInt())
                        enterTextAt(ctx, cx, cy, cleanBackup)
                        Thread.sleep(600L)
                        val verifyBtn = nodes.firstOrNull { n ->
                            val l = n.label.lowercase()
                            l == "verify" || l == "submit" || l == "continue"
                        }
                        if (verifyBtn != null) {
                            SuShell.exec("input tap ${verifyBtn.cx} ${verifyBtn.cy}")
                        } else {
                            SuShell.exec("input keyevent 66")
                        }
                        backupEntered = true
                        Thread.sleep(3000L)
                        continue
                    }
                }

                // 7. Enter Username & Password (XML EditTexts OR Fullscreen Tab-Assisted Coordinates)
                if (!credentialsEntered) {
                    val centerX = (box.left + box.right) / 2
                    val fullH = (box.bottom - box.top).coerceAtLeast(300)

                    if (editBoxes.size >= 2) {
                        val sorted = editBoxes.sortedBy { it.cy }
                        val userField = sorted[0]
                        val passField = sorted[1]
                        PilotCore.log("[LOGIN] Found XML EditTexts for $cleanUser — entering credentials...")
                        enterTextAt(ctx, userField.cx, userField.cy, cleanUser)
                        Thread.sleep(500L)
                        enterTextAt(ctx, passField.cx, passField.cy, cleanPass)
                        Thread.sleep(600L)

                        val submitBtn = nodes.firstOrNull { n ->
                            val l = n.label.lowercase()
                            n.cy > passField.cy && (l == "log in" || l == "login")
                        }
                        if (submitBtn != null) {
                            SuShell.exec("input tap ${submitBtn.cx} ${submitBtn.cy}")
                        } else {
                            SuShell.exec("input keyevent 66")
                            Thread.sleep(300L)
                            SuShell.exec("input tap $centerX ${(passField.bottom + 55).coerceAtMost(box.bottom - 20)}")
                        }
                        credentialsEntered = true
                        Thread.sleep(3500L)
                        continue
                    } else {
                        fieldMisses += 1
                        if (fieldMisses >= 2) {
                            // Fullscreen Roblox Login Form: Username (~34% H), Password (~44% H), Log In (~55% H)
                            val userY = box.top + (fullH * 0.34f).toInt()
                            val passY = box.top + (fullH * 0.44f).toInt()
                            val btnY = box.top + (fullH * 0.55f).toInt()
                            PilotCore.log("[LOGIN] Entering credentials on fullscreen form ($pkg)...")

                            enterTextAt(ctx, centerX, userY, cleanUser)
                            Thread.sleep(450L)
                            // Send Tab (61) AND tap Password box so focus is guaranteed even in WebView
                            SuShell.exec("input keyevent 61")
                            Thread.sleep(250L)
                            enterTextAt(ctx, centerX, passY, cleanPass)
                            Thread.sleep(550L)
                            SuShell.exec("input keyevent 66") // Enter
                            Thread.sleep(350L)
                            SuShell.exec("input tap $centerX $btnY")
                            credentialsEntered = true
                            Thread.sleep(3500L)
                            continue
                        }
                    }
                }

                Thread.sleep(1600L)
            }

            return LoginResult(false, "Login timed out for **$cleanUser** on `$pkg` (last screen did not complete session).")
        } finally {
            passwordChars.fill('\u0000')
        }
    }

    private fun maximizeCloneFullscreen(ctx: Context, pkg: String): Rect {
        val (rawW, rawH) = PilotCore.getDisplaySize(ctx)
        val w = max(rawW, rawH)
        val h = min(rawW, rawH)
        val (_, headerH, statusBarH) = Rejoiner.getFloatingMetrics(ctx)
        val fallback = Rect(4, max(statusBarH, 24) + headerH + 2, w - 4, h - 6)
        val actual = PilotCore.findOuterWindowBounds(pkg)
        return if (actual != null && actual.width() > 300) actual else fallback
    }

    private fun enterTextAt(ctx: Context, x: Int, y: Int, value: String) {
        SuShell.exec("input tap $x $y")
        Thread.sleep(300L)
        SuShell.exec("input keyevent --ctrl 29 && input keyevent 67")
        Thread.sleep(200L)

        val isSimpleAscii = value.all { it.isLetterOrDigit() || it == '_' || it == '.' }
        if (isSimpleAscii) {
            SuShell.exec("input text '$value'")
        } else {
            val latch = CountDownLatch(1)
            mainHandler.post {
                runCatching {
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("RbxCred", value))
                }
                latch.countDown()
            }
            latch.await(2, TimeUnit.SECONDS)
            Thread.sleep(150L)
            SuShell.exec("input keyevent --ctrl 50") // Ctrl+V
        }
    }

    private fun dumpUiXmlFast(): String {
        val out = SuShell.exec("rm -f /sdcard/pilot_login_ui.xml && timeout 3 uiautomator dump --compressed /sdcard/pilot_login_ui.xml 2>&1")
        if (!out.contains("UI hierchary dumped", ignoreCase = true) &&
            !out.contains("UI hierarchy dumped", ignoreCase = true)
        ) {
            return ""
        }
        return SuShell.exec("cat /sdcard/pilot_login_ui.xml 2>/dev/null")
    }

    private fun parseNodes(xml: String): List<UiNode> {
        if (xml.isBlank()) return emptyList()
        val list = mutableListOf<UiNode>()
        val nodeRx = Regex("""<node\b([^>]+)>""")
        val clsRx = Regex("""\bclass="([^"]*)"""")
        val textRx = Regex("""\btext="([^"]*)"""")
        val descRx = Regex("""\bcontent-desc="([^"]*)"""")
        val idRx = Regex("""\bresource-id="([^"]*)"""")
        val enRx = Regex("""\benabled="(true|false)"""")
        val boundsRx = Regex("""\bbounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"""")

        for (m in nodeRx.findAll(xml)) {
            val attrs = m.groupValues[1]
            val bm = boundsRx.find(attrs) ?: continue
            val l = bm.groupValues[1].toInt()
            val t = bm.groupValues[2].toInt()
            val r = bm.groupValues[3].toInt()
            val b = bm.groupValues[4].toInt()
            if (r - l < 16 || b - t < 14) continue

            list.add(
                UiNode(
                    cls = clsRx.find(attrs)?.groupValues?.get(1).orEmpty(),
                    text = textRx.find(attrs)?.groupValues?.get(1).orEmpty().trim(),
                    desc = descRx.find(attrs)?.groupValues?.get(1).orEmpty().trim(),
                    resId = idRx.find(attrs)?.groupValues?.get(1).orEmpty(),
                    cx = (l + r) / 2,
                    cy = (t + b) / 2,
                    left = l,
                    top = t,
                    right = r,
                    bottom = b,
                    enabled = enRx.find(attrs)?.groupValues?.get(1) != "false"
                )
            )
        }
        return list
    }
}