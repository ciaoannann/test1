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
            // 0.37.1：以前只寫在眼鏡上，手機跟 Claude 都看不到卡在哪一步。也送一份給手機（配對碼本身從來不寫在這裡）。
            // 「畫面上有：」後面是鏡片上的字，只留在眼鏡，不送；按鍵計數、連線那種太吵，也不送。
            if (!s.startsWith("鏡")) try { running?.lens?.send("NOTE auto: " + s.substringBefore("畫面上有").replace('\n', ' ').take(120)) } catch (_: Throwable) {}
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

    // ── 把鏡腿的動作告訴手機 ──
    // 鏡腿觸控板點一下、滑一下，眼鏡系統會當成按鍵。這裡平常只「聽」是哪個鍵（不攔、不改，眼鏡自己照常反應；只有小幫手自己的畫面蓋在鏡片上時才攔，見 onKeyEvent），
    // 把鍵的名字用區域網路的廣播丟出去，手機上的 GlassTalk 收到就知道你點了還是滑了。
    // 這樣就不用開無線偵錯。丟出去的只有鍵名（例如 KEY_ENTER），沒有別的內容；只在眼鏡連著的那個網路裡傳。
    private val PORT = 47812
    private val sendQ = java.util.concurrent.LinkedBlockingQueue<String>()
    @Volatile private var sending = false

    private fun startSender() {
        if (sending) return
        sending = true
        Thread {
            var sock: java.net.DatagramSocket? = null
            var lastBeat = 0L
            var sent = 0
            var lastNoteAt = 0L
            while (sending) {
                try {
                    val msg = sendQ.poll(5, java.util.concurrent.TimeUnit.SECONDS)
                    val now = System.currentTimeMillis()
                    val out = ArrayList<String>()
                    if (msg != null) out.add("GT1 K $msg")
                    // 每 10 秒報一次「我在」，手機才知道鏡腿現在能用（鏡片上那個扇形記號）
                    if (now - lastBeat >= 10_000L) { lastBeat = now; out.add("GT1 H") }
                    if (out.isEmpty()) continue
                    if (sock == null || sock.isClosed) sock = java.net.DatagramSocket().apply { broadcast = true }
                    val targets = LinkedHashSet<java.net.InetAddress>()
                    try {
                        for (ni in java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())) {
                            if (!ni.isUp || ni.isLoopback) continue
                            for (ia in ni.interfaceAddresses) ia.broadcast?.let { targets.add(it) }
                        }
                    } catch (_: Exception) {
                    }
                    targets.add(java.net.InetAddress.getByName("255.255.255.255"))
                    // 上一版只用廣播，手機開熱點的時候收不到。眼鏡連手機熱點時，「閘道」就是手機本人，
                    // 所以另外直接送一份給閘道（一般的直送，比廣播可靠）。
                    try {
                        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
                        for (n in cm.allNetworks) {
                            val lp = cm.getLinkProperties(n) ?: continue
                            for (r in lp.routes) {
                                val g = r.gateway
                                if (r.isDefaultRoute && g is java.net.Inet4Address && !g.isAnyLocalAddress) targets.add(g)
                            }
                        }
                    } catch (_: Exception) {
                    }
                    sent++
                    if (now - lastNoteAt > 30_000L) {
                        lastNoteAt = now
                        note(this, "鏡腿：已送出 $sent 次，送給 " + targets.joinToString(" ") { it.hostAddress ?: "?" })
                    }
                    for (m in out) {
                        val b = m.toByteArray()
                        for (t in targets) try { sock.send(java.net.DatagramPacket(b, b.size, t, PORT)) } catch (_: Exception) {}
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (_: Exception) {
                    try { sock?.close() } catch (_: Exception) {}
                    sock = null
                    try { Thread.sleep(2000) } catch (_: Exception) {}
                }
            }
            try { sock?.close() } catch (_: Exception) {}
        }.apply { isDaemon = true; name = "temple-send" }.start()
    }

    // 鏡腿送出的按鍵，照硬體的代號認（探測量到的）：點一下 28、方向 103/105/106/108、手指碰到 204
    private fun keyName(e: android.view.KeyEvent): String? = when (e.scanCode) {
        28 -> "KEY_ENTER"
        103 -> "KEY_UP"
        105 -> "KEY_LEFT"
        106 -> "KEY_RIGHT"
        108 -> "KEY_DOWN"
        204 -> "KEY_DASHBOARD"
        158 -> "KEY_BACK"      // 連點兩下：眼鏡系統當成「返回」。12-24 量到：在 Rokid 桌面上按返回，鏡片會熄掉
        else -> when (e.keyCode) {
            android.view.KeyEvent.KEYCODE_ENTER, android.view.KeyEvent.KEYCODE_DPAD_CENTER -> "KEY_ENTER"
            android.view.KeyEvent.KEYCODE_DPAD_UP -> "KEY_UP"
            android.view.KeyEvent.KEYCODE_DPAD_LEFT -> "KEY_LEFT"
            android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> "KEY_RIGHT"
            android.view.KeyEvent.KEYCODE_DPAD_DOWN -> "KEY_DOWN"
            android.view.KeyEvent.KEYCODE_BACK -> "KEY_BACK"
            else -> null
        }
    }

    // 我們的畫面開著時被攔下來的鍵（按下去被攔的，放開也要攔，不然眼鏡系統只收到半個鍵）
    private val eaten = HashSet<Int>()

    override fun onKeyEvent(event: android.view.KeyEvent?): Boolean {
        try {
            if (event != null) {
                val name = keyName(event)
                val l = lens
                // 小幫手自己的畫面蓋在鏡片上的時候：鏡腿的鍵攔下來，不讓底下的 Rokid 桌面收到
                //（不然點一下鏡腿，Rokid 會把翻譯打開）。畫面一收起來就照舊放行。
                // 這段時間鍵只走鏡片連線那條線，不走廣播；連點三下＝把我們的畫面關掉。
                if (name != null && l != null) {
                    val id = event.scanCode * 1000 + event.keyCode
                    if (event.action == android.view.KeyEvent.ACTION_DOWN) {
                        if (l.isShown() || event.eventTime < l.eatUntil) {
                            eaten.add(id)
                            if (event.repeatCount == 0) {
                                l.send("KEY $name ${event.eventTime} eaten")
                                l.templeKey(name, event.eventTime)
                            }
                            return true
                        }
                    } else if (event.action == android.view.KeyEvent.ACTION_UP) {
                        if (eaten.remove(id)) return true
                    }
                }
                if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0 && name != null) {
                    if (sendQ.size < 50) sendQ.offer(name)
                    // 鏡片連線連著的時候，同一個鍵也走那條線送一份（原本那條廣播照舊，不受影響）
                    l?.send("KEY $name ${event.eventTime} pass")
                    l?.backKey(name, event.eventTime)
                    l?.cam?.key(name)
                }
            }
        } catch (_: Exception) {
        }
        return false   // 其他時候不攔：眼鏡自己該怎麼反應照舊
    }

    private val h = Handler(Looper.getMainLooper())

    // 有些頁面打開之後不會再送事件過來，所以上膛期間每 0.7 秒自己看一次
    // 0.37.1：12-27 JJ 點了「打開配對碼畫面」兩次都沒成，紀錄裡兩次都是最後一次碰鏡腿之後十一秒鏡片就熄了，
    // 而這裡要一頁一頁往下捲，十一秒捲不完。所以自動動作的這段時間撐著鏡片，做完就放掉（最多一分鐘）。
    private var lit: android.os.PowerManager.WakeLock? = null
    private fun keepLit(on: Boolean) {
        try {
            if (on) {
                if (lit?.isHeld == true) return
                val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
                @Suppress("DEPRECATION")
                lit = pm.newWakeLock(android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP, "glasshelper:auto").apply { setReferenceCounted(false); acquire(65_000L) }
            } else { lit?.let { if (it.isHeld) it.release() }; lit = null }
        } catch (_: Throwable) {
        }
    }

    /** 手機說要重新配對：自己打開開發者選項，後面跟點星號那一行一樣。主執行緒叫。 */
    fun openPair() {
        arm("pair")
        try {
            startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
            note(this, "打開開發者選項，去找配對碼")
        } catch (e: Throwable) { note(this, "開發者選項打不開：${e.javaClass.simpleName}") }
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (action.isEmpty()) { keepLit(false); return }
            if (System.currentTimeMillis() > until) {
                note(this@HelperService, "「$action」等太久沒做完，停了。")
                action = ""; scrolls = 0
                keepLit(false)
                return
            }
            if (!busy) try { step() } catch (ex: Exception) { note(this@HelperService, "出錯：${ex.javaClass.simpleName}") }
            h.postDelayed(this, 700)
        }
    }

    fun kick() {
        h.removeCallbacks(ticker)
        h.post { keepLit(true) }
        h.postDelayed(ticker, 800)
    }
    private var busy = false
    private var scrolls = 0
    private var lastAct = 0L

    @Volatile var lens: LensLink? = null
        private set

    override fun onServiceConnected() {
        running = this
        // 0.37.3：無障礙一開起來，就把「報門號、顧著無線偵錯」的那一段也叫起來。以前只有眼鏡開機才會起來，12-27 被強制停止之後就一直沒有。
        try { startForegroundService(android.content.Intent(this, BootService::class.java)) } catch (_: Throwable) {}
        startRelay()
        startSender()
        try { lens = LensLink(this).also { it.start() } } catch (_: Throwable) {}
    }

    override fun onDestroy() {
        running = null
        sending = false
        try { lens?.stop() } catch (_: Throwable) {}
        lens = null
        try { server?.close() } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {
        // 設定頁的動作由 ticker 定時做，這裡不用處理；拍照頁開著的時候要知道它開了沒、收了沒
        if (e != null) try { lens?.cam?.event(e) } catch (_: Throwable) {}
        if (e != null && lens?.boxOn == true) try { lens?.msg?.event(e) } catch (_: Throwable) {}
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
