package com.jj.glasshelper

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * 眼鏡的設定頁是照手機做的，鏡片上有些行滑不到。
 * 這個服務在使用者從小幫手選了「自動」項目之後，替他把頁面往下捲、找到那一行、點下去。
 * 沒有被選（沒上膛）的時候什麼都不做。只對系統的「設定」程式有效。
 */
class HelperService : AccessibilityService() {

    companion object {
        @Volatile var action = ""      // "build"＝點版本號 7 次；"wdbg"＝開無線調試
        @Volatile var until = 0L
        @Volatile var running: HelperService? = null

        fun arm(what: String) {
            action = what
            until = System.currentTimeMillis() + 60_000L
            running?.kick()
        }

        fun note(c: Context, s: String) {
            c.getSharedPreferences("helper", Context.MODE_PRIVATE).edit().putString("last", s).apply()
        }
    }

    // ── 把配對碼交給手機 ──
    // 配對碼畫面在鏡片上幾秒就會消失，用唸的來不及，所以由這裡讀出來，手機上的 Rokid 探測自己來拿。
    // 只在剛讀到的 30 秒內給，而且只給第一個來拿的；拿走就清掉。配對碼本身用過一次就作廢。
    @Volatile private var offer = ""
    @Volatile private var offerAt = 0L
    private var server: java.net.ServerSocket? = null

    private fun startRelay() {
        Thread {
            try {
                val ss = java.net.ServerSocket(47811)
                server = ss
                while (true) {
                    val c = ss.accept()
                    try {
                        val fresh = offer.isNotEmpty() && System.currentTimeMillis() - offerAt < 30_000L
                        c.getOutputStream().write(((if (fresh) offer else "none") + "\n").toByteArray())
                        if (fresh) offer = ""
                    } catch (_: Exception) {
                    } finally {
                        try { c.close() } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true }.start()
    }

    private val h = Handler(Looper.getMainLooper())

    // 有些頁面打開之後不會再送事件過來，所以上膛期間每 0.7 秒自己看一次
    private val ticker = object : Runnable {
        override fun run() {
            if (action.isEmpty()) return
            if (System.currentTimeMillis() > until) {
                note(this@HelperService, "「$action」等太久沒做完，停了。")
                action = ""; scrolls = 0
                return
            }
            if (!busy) try { step() } catch (ex: Exception) { note(this@HelperService, "出錯：${ex.javaClass.simpleName}") }
            h.postDelayed(this, 700)
        }
    }

    fun kick() {
        h.removeCallbacks(ticker)
        h.postDelayed(ticker, 800)
    }
    private var busy = false
    private var scrolls = 0
    private var lastAct = 0L

    override fun onServiceConnected() {
        running = this
        startRelay()
    }

    override fun onDestroy() {
        running = null
        try { server?.close() } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {
        // 實際動作由 ticker 定時做，這裡不用處理
    }

    private fun find(root: AccessibilityNodeInfo, words: List<String>): AccessibilityNodeInfo? {
        for (w in words) {
            val l = root.findAccessibilityNodeInfosByText(w)
            if (!l.isNullOrEmpty()) return l[0]
        }
        return null
    }

    private fun clickable(n: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        var c = n
        var i = 0
        while (c != null && i < 6) {
            if (c.isClickable) return c
            c = c.parent; i++
        }
        return n
    }

    private fun walk(n: AccessibilityNodeInfo?, f: (AccessibilityNodeInfo) -> Unit, depth: Int = 0) {
        if (n == null || depth > 30) return
        f(n)
        for (i in 0 until n.childCount) walk(n.getChild(i), f, depth + 1)
    }

    private fun texts(root: AccessibilityNodeInfo): String {
        val out = ArrayList<String>()
        walk(root, { n -> n.text?.toString()?.trim()?.let { if (it.isNotEmpty() && out.size < 40) out.add(it.take(60)) } })
        return out.joinToString(" | ")
    }

    private fun scrollDown(root: AccessibilityNodeInfo): Boolean {
        var sc: AccessibilityNodeInfo? = null
        walk(root, { n -> if (sc == null && n.isScrollable) sc = n })
        scrolls++
        return sc?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) == true
    }

    private fun step() {
        val root = rootInActiveWindow ?: return
        when (action) {
            "build" -> {
                val row = find(root, listOf("版本号", "版本號", "Build number", "Build Number"))
                if (row == null) {
                    if (scrolls > 20 || !scrollDown(root)) {
                        note(this, "找不到版本號那一行（捲了 $scrolls 次）。畫面上有：" + texts(root).take(300))
                        action = ""; scrolls = 0
                    }
                    return
                }
                val target = clickable(row)
                busy = true
                var n = 0
                val tick = object : Runnable {
                    override fun run() {
                        target?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        n++
                        if (n < 8) h.postDelayed(this, 350) else {
                            note(this@HelperService, "版本號已經幫你點了 8 次。回小幫手看最上面，開發者選項應該變成「開」。")
                            action = ""; scrolls = 0; busy = false
                        }
                    }
                }
                h.post(tick)
            }
            "pair" -> {
                // 無線偵錯那一頁裡，「使用配對碼配對裝置」排在 QR code 下面，鏡片上滑不到，替使用者捲過去點它
                val row = find(root, listOf("使用配对码", "使用配對碼", "配对码配对", "配對碼配對", "pairing code"))
                // 配對碼畫面已經出來了：讀六位數的碼和「位址:埠號」，交給手機
                val all = texts(root)
                val code = Regex("(?<!\\d)(\\d{6})(?!\\d)").find(all)?.groupValues?.get(1)
                val port = Regex("\\d+\\.\\d+\\.\\d+\\.\\d+:(\\d{4,5})").find(all)?.groupValues?.get(1)
                val isDialog = find(root, listOf("WLAN 配对码", "Wi-Fi 配對碼", "WiFi 配對碼", "配對碼", "配对码", "pairing code")) != null
                if (isDialog && code != null && port != null && find(root, listOf("QR", "二维码", "二維碼")) == null) {
                    offer = "$code $port"
                    offerAt = System.currentTimeMillis()
                    note(this, "讀到配對碼了，等手機上的 Rokid 探測來拿（30 秒內）。")
                    action = ""; scrolls = 0
                    return
                }
                if (row != null) {
                    if (System.currentTimeMillis() - lastAct > 2500) {
                        lastAct = System.currentTimeMillis()
                        clickable(row)?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    }
                    return
                }
                val inPage = find(root, listOf("QR", "二维码", "二維碼", "IP 地址和端口", "IP 位址和通訊埠", "IP address")) != null
                if (!inPage) {
                    val w = find(root, listOf("无线调试", "無線偵錯", "無線調試", "Wireless debugging"))
                    if (w != null) {
                        clickable(w)?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        return
                    }
                }
                if (scrolls > 45 || !scrollDown(root)) {
                    note(this, "找不到「使用配對碼配對裝置」（捲了 $scrolls 次）。畫面上有：" + texts(root).take(400))
                    action = ""; scrolls = 0
                }
            }
            "wdbg" -> {
                // 跳出「要不要允許在這個網路上無線調試」就按允許（這是使用者選了這個項目要做的事）
                find(root, listOf("始终允许", "一律允許", "Always allow"))?.let { /* 那個勾不動它 */ }
                val allow = find(root, listOf("允许", "允許", "Allow"))
                if (allow != null && allow.className?.toString()?.contains("Button") == true) {
                    allow.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    return
                }
                val inPage = find(root, listOf("使用配对码", "使用配對碼", "pairing code", "IP 地址和端口", "IP 位址和通訊埠", "IP address")) != null
                if (inPage) {
                    var sw: AccessibilityNodeInfo? = null
                    walk(root, { n -> if (sw == null && n.isCheckable) sw = n })
                    val s = sw
                    if (s != null && !s.isChecked) {
                        (if (s.isClickable) s else clickable(s))?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        return
                    }
                    note(this, "無線調試那一頁打開了。畫面上有：" + texts(root).take(500))
                    action = ""; scrolls = 0
                    return
                }
                val row = find(root, listOf("无线调试", "無線偵錯", "無線調試", "Wireless debugging"))
                if (row != null) {
                    clickable(row)?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    return
                }
                if (scrolls > 45 || !scrollDown(root)) {
                    note(this, "找不到無線調試那一行（捲了 $scrolls 次）。畫面上有：" + texts(root).take(300))
                    action = ""; scrolls = 0
                }
            }
        }
    }
}
