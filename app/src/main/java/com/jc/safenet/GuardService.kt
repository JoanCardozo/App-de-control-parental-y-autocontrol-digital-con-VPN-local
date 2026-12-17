package com.jc.safenet

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.net.VpnService
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class GuardService : AccessibilityService() {

    companion object {
        // La propia app lo activa un momento cuando ella misma pide el permiso de VPN
        @Volatile var allowVpnDialog = false

        private const val SYSTEMUI = "com.android.systemui"

        // Textos del menú que sale al mantener pulsada una notificación
        private val NOTIF_MENU = listOf(
            "bloquear notificaciones", "acerca de la aplicación", "acerca de la app",
            "información de la app", "información de la aplicación", "desactivar notificaciones",
            "block notifications", "app info", "turn off notifications"
        )

        // Títulos del panel de "Apps activas" (tiene un botón Detener)
        private val ACTIVE_APPS = listOf(
            "apps activas", "aplicaciones activas", "active apps", "apps en ejecución"
        )

        private val SETTINGS = setOf(
            "com.android.settings", "com.miui.securitycenter", "com.miui.packageinstaller",
            "com.google.android.packageinstaller", "com.android.packageinstaller",
            "com.miui.powerkeeper"
        )

        // Navegadores PERMITIDOS: en ellos se vigilan las palabras +18
        private val SCAN_BROWSERS = setOf(
            "com.android.chrome", "com.brave.browser", "com.google.android.googlequicksearchbox"
        )

        // Navegadores BLOQUEADOS: apenas se abren, te saca al inicio
        private val BLOCKED_BROWSERS = setOf(
            "com.opera.browser", "com.opera.browser.beta", "com.opera.mini.native",
            "com.opera.mini.native.beta", "com.opera.gx", "com.opera.touch",
            "org.mozilla.firefox", "org.mozilla.firefox_beta", "org.mozilla.fenix",
            "org.mozilla.focus", "org.mozilla.klar", "org.mozilla.rocket",
            "com.microsoft.emmx", "com.sec.android.app.sbrowser",
            "com.sec.android.app.sbrowser.beta", "com.vivaldi.browser",
            "com.duckduckgo.mobile.android", "org.torproject.torbrowser",
            "org.torproject.torbrowser_alpha", "com.kiwibrowser.browser",
            "com.ecosia.android", "com.alohamobile.browser", "mobi.mgeek.TunnyBrowser",
            "com.UCMobile.intl", "com.uc.browser.en", "com.UCMobile", "mark.via.gp",
            "mark.via", "com.cloudmosa.puffinFree", "com.cloudmosa.puffin", "com.yandex.browser",
            "com.mi.globalbrowser", "com.mi.globalbrowser.mini", "com.android.browser",
            "com.huawei.browser", "com.transsion.phoenix",
            "com.chrome.beta", "com.chrome.dev", "com.chrome.canary",
            "org.bromite.bromite", "org.cromite.cromite"
        )

        // Palabras que cuentan si EMPIEZAN una palabra (porn -> pornhub, porno, pornografía)
        private val PREFIX = listOf(
            "porn", "xnxx", "xvideo", "xhamster", "hentai", "onlyfans", "rule34", "redtube",
            "youporn", "brazzers", "chaturbate", "stripchat", "bongacams", "livejasmin",
            "spankbang", "eporner", "fapello", "sexcam", "camgirl", "blowjob", "handjob",
            "gangbang", "creampie", "cumshot", "follando", "putaria", "nacktbilder",
            "sexfilm", "sexvideo", "sex video", "free sex", "sex tape", "sex cam", "anal sex",
            "naked girls", "nude girls", "videos de sexo", "sexo anal", "sexo en vivo",
            "sexo gratis", "sexo oral", "mujeres desnudas", "chicas desnudas", "film x",
            "video sexe", "vidéos de sexe", "sesso anale", "video sesso", "секс видео"
        )

        // Palabras que deben aparecer completas (para no confundir "milf" con "Milford")
        private val WORDS = listOf("xxx", "milf", "nsfw", "tetas", "putas")

        // Japonés, chino, coreano, ruso y árabe (se buscan tal cual)
        private val PLAIN = listOf(
            "エロ", "ポルノ", "セックス", "無修正", "アダルト動画", "ハメ撮り",
            "色情", "成人视频", "成人影片", "黄色网站", "黃色網站", "做爱", "性爱", "無碼", "无码",
            "야동", "포르노", "섹스", "порно", "сексвидео",
            "سكس", "افلام سكس", "افلام جنسية"
        )

        private val ADULT: Regex = Regex(
            listOf(
                "\\b(?:" + PREFIX.joinToString("|") { Regex.escape(it) } + ")",
                "\\b(?:" + WORDS.joinToString("|") { Regex.escape(it) } + ")\\b",
                "(?:" + PLAIN.joinToString("|") { Regex.escape(it) } + ")"
            ).joinToString("|"),
            RegexOption.IGNORE_CASE
        )
    }

    private var lastScan = 0L
    private var lastUiScan = 0L
    private var lastKick = 0L
    private var visited = 0

    // ---------- Vigilante: si la VPN debe estar activa y no lo está, la reconecta ----------
    private val handler = Handler(Looper.getMainLooper())
    private val watchdog = object : Runnable {
        override fun run() {
            try {
                if (Guard.isEnabled(this@GuardService) &&
                    !DnsVpnService.isRunning &&
                    VpnService.prepare(this@GuardService) == null
                ) {
                    startForegroundService(
                        Intent(this@GuardService, DnsVpnService::class.java)
                            .setAction(DnsVpnService.ACTION_START)
                    )
                }
            } catch (_: Exception) { }
            handler.postDelayed(this, 3000)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        handler.removeCallbacks(watchdog)
        handler.post(watchdog)
    }

    override fun onDestroy() {
        handler.removeCallbacks(watchdog)
        super.onDestroy()
    }

    // ---------- Eventos de pantalla ----------
    override fun onAccessibilityEvent(e: AccessibilityEvent?) {
        if (e == null || !Guard.isEnabled(this)) return
        val pkg = e.packageName?.toString() ?: return
        if (pkg == packageName) return

        // Aviso de "esta app quiere crear una VPN": se cierra (evita usar otra VPN)
        if (pkg == "com.android.vpndialogs") {
            if (!allowVpnDialog) kick()
            return
        }

        // Navegadores no permitidos: te saca al inicio
        if (pkg in BLOCKED_BROWSERS) {
            kick()
            return
        }

        // Barra de notificaciones: menú de "Bloquear notificaciones" y "Apps activas"
        if (pkg == SYSTEMUI) {
            val now = SystemClock.uptimeMillis()
            if (now - lastUiScan < 400) return
            lastUiScan = now
            val root = rootInActiveWindow ?: return
            val sb = StringBuilder()
            visited = 0
            collect(root, 0, sb)
            val all = sb.toString().lowercase()
            if (all.contains("safenet") &&
                (NOTIF_MENU.any { all.contains(it) } || ACTIVE_APPS.any { all.contains(it) })
            ) kick()
            return
        }

        // Navegadores permitidos: palabras +18 escritas o visibles en pantalla
        if (pkg in SCAN_BROWSERS) {
            if (e.text.any { hasAdult(it?.toString()) }) { kick(); return }
            if (e.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) return
            val now = SystemClock.uptimeMillis()
            if (now - lastScan < 700) return
            lastScan = now
            val root = rootInActiveWindow ?: return
            visited = 0
            if (scan(root, 0)) kick()
            return
        }

        // Pantallas de Ajustes / instalador: si aparece "SafeNet", te saca
        if (pkg in SETTINGS) {
            if (e.text.any { it?.contains("safenet", true) == true }) { kick(); return }
            val root = rootInActiveWindow ?: return
            visited = 0
            if (mentionsSafeNet(root, 0)) kick()
        }
    }

    private fun hasAdult(s: String?): Boolean = s != null && ADULT.containsMatchIn(s)

    private fun collect(n: AccessibilityNodeInfo?, depth: Int, sb: StringBuilder) {
        if (n == null || depth > 40 || visited > 1500) return
        visited++
        n.text?.let { sb.append(it).append('|') }
        n.contentDescription?.let { sb.append(it).append('|') }
        for (i in 0 until n.childCount) collect(n.getChild(i), depth + 1, sb)
    }

    private fun scan(n: AccessibilityNodeInfo?, depth: Int): Boolean {
        if (n == null || depth > 40 || visited > 1500) return false
        visited++
        if (hasAdult(n.text?.toString()) || hasAdult(n.contentDescription?.toString())) return true
        for (i in 0 until n.childCount) {
            if (scan(n.getChild(i), depth + 1)) return true
        }
        return false
    }

    private fun mentionsSafeNet(n: AccessibilityNodeInfo?, depth: Int): Boolean {
        if (n == null || depth > 25 || visited > 1500) return false
        visited++
        if (n.text?.contains("safenet", true) == true) return true
        if (n.contentDescription?.contains("safenet", true) == true) return true
        for (i in 0 until n.childCount) {
            if (mentionsSafeNet(n.getChild(i), depth + 1)) return true
        }
        return false
    }

    private fun kick() {
        val now = SystemClock.uptimeMillis()
        if (now - lastKick < 800) return
        lastKick = now
        performGlobalAction(GLOBAL_ACTION_HOME)
    }

    override fun onInterrupt() {}
}