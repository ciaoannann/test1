package com.jj.glasshelper

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.View
import android.view.WindowManager
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors

/**
 * 小實驗（第一步）：眼鏡主動連到手機，手機說「顯示這行字／這張圖」，這裡就直接畫在鏡片上。
 *
 * - 連線：眼鏡連手機熱點時，「閘道」就是手機本人，所以每幾秒試著連閘道的 47820。連上就一直連著，斷了再連。
 *   連不上（手機那邊沒人在聽）什麼事都不會發生。只在眼鏡連著的那個網路裡傳，不連外面的網站。
 * - 畫：用無障礙服務才有的「疊層」蓋在鏡片最上面。不能點、不搶焦點。
 *   畫面開著的時候鏡腿的鍵由 HelperService 攔下來（不然會漏給底下的 Rokid 桌面）；連點三下鏡腿＝關掉這個畫面。
 *   畫面最長 2 分鐘一定自己收起來，所以不會卡住出不去。
 * - 收到的只有「要顯示的字／圖」跟「收起來」，沒有別的指令；不會改眼鏡任何設定。
 */
class LensLink(private val svc: HelperService) {

    companion object {
        const val PORT = 47820
        const val VERSION = "0.13.2"
        const val GREEN = 0xFF40FF5E.toInt()
        const val DIM = 0xFF1E8A32.toInt()
    }

    @Volatile private var running = false
    @Volatile private var out: OutputStream? = null
    private val sender = Executors.newSingleThreadExecutor { r -> Thread(r, "lens-send").apply { isDaemon = true } }
    private val ui = Handler(Looper.getMainLooper())
    private var view: LensView? = null
    private val hider = Runnable { hide("timeout") }

    fun start() {
        if (running) return
        running = true
        try { svc.registerReceiver(screenRx, android.content.IntentFilter(android.content.Intent.ACTION_SCREEN_OFF)); rxOn = true } catch (_: Throwable) {}
        Thread { loop() }.apply { isDaemon = true; name = "lens-link" }.start()
    }

    fun stop() {
        running = false
        if (rxOn) { rxOn = false; try { svc.unregisterReceiver(screenRx) } catch (_: Throwable) {} }
        try { out?.close() } catch (_: Exception) {}
        ui.post { hide("stop") }
    }

    /** 任何執行緒都可以叫；真的送出去是在另一條執行緒（主執行緒不能碰網路）。沒連線就丟掉。 */
    fun send(line: String) {
        val o = out ?: return
        sender.execute {
            try {
                synchronized(o) { o.write((line + "\n").toByteArray(Charsets.UTF_8)); o.flush() }
            } catch (_: Exception) {
            }
        }
    }

    fun connected() = out != null

    /** 主執行緒叫：我們的畫面現在是不是蓋在鏡片上 */
    fun isShown() = view != null

    // 連點三下鏡腿＝關掉我們的畫面。規則跟手機上 GlassTalk 的完全一樣（MirrorService.tripleTap）：
    // 每碰一下鏡腿，眼鏡都會先送一個 KEY_DASHBOARD（手指碰到的那一下）；連點很快的時候 KEY_ENTER 不一定每下都有
    //（12-24 量到：連點三下只來 1 個 ENTER、卻有 3 個 DASHBOARD）。所以數的是 DASHBOARD：0.6 秒內接著來的算同一串，滿三下就關。
    // 滑動也會先送 DASHBOARD，所以一看到方向鍵就把這串作廢。主執行緒叫。
    private val taps = ArrayList<Long>()
    @Volatile var eatUntil = 0L
    fun templeKey(name: String, at: Long) {
        if (name == "KEY_LEFT" || name == "KEY_UP" || name == "KEY_RIGHT" || name == "KEY_DOWN") { taps.clear(); return }
        if (name != "KEY_DASHBOARD") return
        if (taps.isNotEmpty() && at - taps.last() > 600L) taps.clear()
        taps.add(at)
        if (taps.size >= 3) {
            val gaps = "${taps[1] - taps[0]},${taps[2] - taps[1]}"
            taps.clear()
            // 第三下的「點擊」鍵會比「碰到」晚一點到；畫面關掉後再多攔 0.7 秒，不然那一個會漏給 Rokid（12-24 量到）
            eatUntil = at + 700L
            hide("triple-tap gaps=$gaps")
        }
    }

    private fun gateways(): List<String> {
        val res = LinkedHashSet<String>()
        try {
            val cm = svc.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            for (n in cm.allNetworks) {
                val lp = cm.getLinkProperties(n) ?: continue
                for (r in lp.routes) {
                    val g = r.gateway
                    if (r.isDefaultRoute && g is java.net.Inet4Address && !g.isAnyLocalAddress) g.hostAddress?.let { res.add(it) }
                }
            }
        } catch (_: Exception) {
        }
        return res.toList()
    }

    private fun loop() {
        var tries = 0
        while (running) {
            var did = false
            for (g in gateways()) {
                if (!running) break
                var s: Socket? = null
                try {
                    s = Socket()
                    s.connect(InetSocketAddress(g, PORT), 1500)
                    did = true
                    tries = 0
                    session(s, g)
                } catch (_: Exception) {
                } finally {
                    out = null
                    try { s?.close() } catch (_: Exception) {}
                }
            }
            if (did) ui.post { hide("link lost") }
            tries++
            // 沒人在聽的時候不要一直敲：前一分鐘每 3 秒，之後每 10 秒
            try { Thread.sleep(if (tries < 20) 3000L else 10_000L) } catch (_: Exception) { break }
        }
    }

    private fun readLine(ins: InputStream): String? {
        val bo = java.io.ByteArrayOutputStream()
        while (true) {
            val b = ins.read()
            if (b < 0) return if (bo.size() == 0) null else bo.toString("UTF-8")
            if (b == '\n'.code) return bo.toString("UTF-8")
            if (bo.size() < 200_000) bo.write(b)
        }
    }

    private fun session(s: Socket, host: String) {
        s.tcpNoDelay = true
        s.keepAlive = true
        s.soTimeout = 45_000   // 手機那邊每幾秒會送一次東西；45 秒都沒有就當作斷了
        val ins = BufferedInputStream(s.getInputStream(), 1 shl 16)
        out = s.getOutputStream()
        HelperService.note(svc, "鏡片連線：連上手機 $host")
        send("HELLO helper $VERSION ${stat()}")
        while (running) {
            val line = readLine(ins) ?: break
            val w = line.trim().split(' ')
            when (w[0]) {
                "PING" -> send("PONG " + w.getOrElse(1) { "" })
                "STAT" -> send("STAT " + stat())
                "HIDE" -> ui.post { hide("asked") }
                "SHOW" -> {
                    // SHOW <毫秒> <要不要叫醒 0/1> <base64 的字>
                    val ms = w.getOrNull(1)?.toLongOrNull() ?: 8000L
                    val wake = w.getOrNull(2) == "1"
                    val text = try { String(android.util.Base64.decode(w.getOrElse(3) { "" }, android.util.Base64.NO_WRAP), Charsets.UTF_8) } catch (_: Exception) { "" }
                    ui.post { show(text, null, ms, wake) }
                }
                "CAP" -> {
                    // CAP <毫秒> <要不要叫醒 0/1> <base64 的 JSON>：字幕畫面（跟 GlassTalk 現在「一問一答」的排法一樣）
                    val ms = w.getOrNull(1)?.toLongOrNull() ?: 15000L
                    val wake = w.getOrNull(2) == "1"
                    val js = try { org.json.JSONObject(String(android.util.Base64.decode(w.getOrElse(3) { "" }, android.util.Base64.NO_WRAP), Charsets.UTF_8)) } catch (_: Exception) { null }
                    if (js == null) send("ERR bad caption") else ui.post { show("", null, ms, wake, js) }
                }
                "IMG" -> {
                    // IMG <毫秒> <要不要叫醒 0/1> <位元組數>，後面緊接著那麼多位元組的圖檔
                    val ms = w.getOrNull(1)?.toLongOrNull() ?: 8000L
                    val wake = w.getOrNull(2) == "1"
                    val len = w.getOrNull(3)?.toIntOrNull() ?: -1
                    if (len <= 0 || len > 4_000_000) { send("ERR bad image size"); break }
                    val buf = ByteArray(len)
                    var off = 0
                    val t0 = System.currentTimeMillis()
                    while (off < len) {
                        val n = ins.read(buf, off, len - off)
                        if (n < 0) break
                        off += n
                    }
                    if (off < len) break
                    val took = System.currentTimeMillis() - t0
                    val bm = try { BitmapFactory.decodeByteArray(buf, 0, len) } catch (_: Throwable) { null }
                    if (bm == null) send("ERR image decode failed") else {
                        send("GOTIMG bytes=$len recv_ms=$took size=${bm.width}x${bm.height}")
                        ui.post { show("", bm, ms, wake) }
                    }
                }
                else -> send("ERR unknown " + w[0].take(12))
            }
        }
    }

    private fun stat(): String {
        val batt = try { (svc.getSystemService(Context.BATTERY_SERVICE) as BatteryManager).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) } catch (_: Exception) { -1 }
        val on = try { (svc.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive } catch (_: Exception) { false }
        val rt = Runtime.getRuntime()
        val usedMb = (rt.totalMemory() - rt.freeMemory()) / 1_048_576
        val disp = try {
            when ((svc.getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager).getDisplay(android.view.Display.DEFAULT_DISPLAY).state) {
                android.view.Display.STATE_ON -> "on"; android.view.Display.STATE_OFF -> "off"
                android.view.Display.STATE_DOZE -> "doze"; android.view.Display.STATE_DOZE_SUSPEND -> "doze-suspend"
                else -> "other"
            }
        } catch (_: Exception) { "?" }
        return "batt=$batt screen=${if (on) "on" else "off"} disp=$disp shown=${view != null} keep=$keepOn mem=${usedMb}MB"
    }

    // ── 下面都在主執行緒 ──

    private fun show(text: String, bm: Bitmap?, ms: Long, wake: Boolean, cap: org.json.JSONObject? = null) {
        try {
            val wm = svc.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            // 畫面上有東西要看的時候才不讓鏡片睡著；內容是空的（全黑）就照眼鏡平常的規矩讓它睡
            val wantKeep = cap?.optBoolean("keepOn", true) ?: true
            var v = view
            var added = false
            if (v != null && wantKeep != keepOn) {
                try {
                    val cur = v.layoutParams as WindowManager.LayoutParams
                    cur.flags = if (wantKeep) cur.flags or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON else cur.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON.inv()
                    wm.updateViewLayout(v, cur)
                } catch (_: Throwable) {
                }
            }
            keepOn = wantKeep
            if (v == null) {
                v = LensView(svc)
                val lp = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or (if (wantKeep) WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON else 0),
                    PixelFormat.OPAQUE
                )
                wm.addView(v, lp)
                view = v
                added = true
            }
            v.text = text
            v.bitmap = bm
            v.cap = cap
            v.onDrawn = { w, h -> send("SHOWN ${if (cap != null) "caption" else if (bm != null) "image" else "text"} view=${w}x$h new=$added ${v.capInfo} ${stat()}") }
            v.invalidate()
            if (wake) wakeLens()
            ui.removeCallbacks(hider)
            ui.postDelayed(hider, ms.coerceIn(500L, 120_000L))
        } catch (e: Throwable) {
            send("ERR show ${e.javaClass.simpleName} ${(e.message ?: "").take(80)}")
        }
    }

    @Volatile private var keepOn = false

    private fun wakeLens() {
        try {
            val pm = svc.getSystemService(Context.POWER_SERVICE) as PowerManager
            @Suppress("DEPRECATION")
            pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "glasshelper:lens").acquire(3000L)
        } catch (e: Exception) {
            send("ERR wake " + e.javaClass.simpleName)
        }
    }

    // 12-24：字幕明明畫著、鏡片卻暗掉，要碰一下鏡腿才看得到。這裡盯著「鏡片熄了」這件事：
    // 我們的畫面開著、而且上面有東西要看的時候鏡片熄掉，就馬上再叫醒，並回報給手機寫進紀錄。
    // 20 秒內最多叫 4 次，免得眼鏡真的該睡（例如拿下來了）還一直跟它搶。
    private val wakes = ArrayList<Long>()
    private val screenRx = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context?, i: android.content.Intent?) {
            if (i?.action != android.content.Intent.ACTION_SCREEN_OFF) return
            if (view == null) return
            if (!keepOn) { send("NOTE lens went off while our blank screen was up (left alone)"); return }
            val now = android.os.SystemClock.uptimeMillis()
            wakes.removeAll { now - it > 20_000L }
            if (wakes.size >= 4) { send("NOTE lens went off while captions were up; already woke it ${wakes.size} times in 20s, leaving it"); return }
            wakes.add(now)
            wakeLens()
            send("NOTE lens went off while captions were up; woke it again (${wakes.size})")
        }
    }
    private var rxOn = false

    private fun hide(why: String) {
        ui.removeCallbacks(hider)
        val v = view ?: return
        view = null
        keepOn = false
        taps.clear()
        try { (svc.getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(v) } catch (_: Throwable) {}
        send("HIDDEN $why")
    }

    /** 鏡片上的那一層：黑底（鏡片上黑色＝透明），綠字或一張圖。 */
    class LensView(c: Context) : View(c) {
        var text = ""
        var bitmap: Bitmap? = null
        var onDrawn: ((Int, Int) -> Unit)? = null
        private val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = GREEN; textSize = 30f }
        private val small = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = DIM; textSize = 18f }
        private val bp = Paint(Paint.FILTER_BITMAP_FLAG)

        var cap: org.json.JSONObject? = null
        var capInfo = ""

        // ── 字幕畫面：照 GlassTalk 的 GlassesLink.buildLayoutJson（一問一答排法）一項一項對著畫 ──
        // 整塊貼著鏡片底。由上到下：右上使用者那句（暗、12sp）→ 回答（亮）→ 卡片名稱（暗、10sp）→ 正在做什麼（暗、12sp）
        // → 最底一行：左邊時間天氣（14sp），右邊鏡腿記號、電池、電量數字。內距：左右 12dp、上 8dp、下 12dp。
        private val CG = 0xFF00FF00.toInt()
        private val CD = 0xFF009600.toInt()
        private val WIFI = arrayOf(
            "......#######......", "...#############...", ".####.........####.", "###.............###",
            "........###........", ".....#########.....", "...####.....####...", "...##.........##...",
            "...................", ".......#####.......", "......###.###......", "...................",
            "...................", ".........#.........", "........###........", "........###........"
        )
        private val BOLT = arrayOf("001", "011", "111", "110", "100")
        private val fill = Paint()

        private fun lay(text: String, sp: Float, color: Int, width: Int): StaticLayout {
            val p = TextPaint(Paint.ANTI_ALIAS_FLAG)
            p.color = color
            p.textSize = sp * resources.displayMetrics.scaledDensity
            val t = if (text.isEmpty()) " " else text
            return StaticLayout.Builder.obtain(t, 0, t.length, p, width.coerceAtLeast(20))
                .setAlignment(Layout.Alignment.ALIGN_NORMAL).setIncludePad(true).build()
        }

        private fun widest(l: StaticLayout): Int {
            var m = 0f
            for (i in 0 until l.lineCount) m = maxOf(m, l.getLineWidth(i))
            return Math.ceil(m.toDouble()).toInt()
        }

        private fun drawCap(cv: Canvas, c: org.json.JSONObject) {
            val den = resources.displayMetrics.density
            fun dp(v: Float) = (v * den).toInt()
            val w = width
            val h = height
            val padL = dp(12f); val padR = dp(12f); val padT = dp(8f); val padB = dp(12f)
            val cw = w - padL - padR
            val user = c.optString("user"); val body = c.optString("body"); val card = c.optString("card")
            val step = c.optString("step"); val clock = c.optString("clock")
            val batt = c.optString("batt"); val charging = c.optBoolean("charging"); val temple = c.optBoolean("temple")
            val size = c.optDouble("size", 15.0).toFloat()

            val lUser = lay(user, 12f, CD, cw - dp(60f))
            val lBody = lay(body, size, CG, cw)
            val lCard = lay(card, 10f, CD, cw)
            val lStep = lay(step, 12f, CD, cw)
            val lClock = lay(clock, 14f, CG, cw)
            val lNum = lay(batt, 14f, CG, cw)
            val total = lUser.height + dp(6f) + lBody.height + lCard.height + dp(4f) + lStep.height + lClock.height
            var y = h - padB - total
            capInfo = "lines=${lBody.lineCount} top=$y"
            cv.save()
            cv.clipRect(0, padT, w, h)
            // 右上：使用者那句。這一塊整個靠右，裡面的字從左排
            val uw = widest(lUser)
            cv.save(); cv.translate((padL + cw - uw).toFloat(), y.toFloat()); lUser.draw(cv); cv.restore()
            y += lUser.height + dp(6f)
            cv.save(); cv.translate(padL.toFloat(), y.toFloat()); lBody.draw(cv); cv.restore()
            y += lBody.height
            cv.save(); cv.translate(padL.toFloat(), y.toFloat()); lCard.draw(cv); cv.restore()
            y += lCard.height + dp(4f)
            cv.save(); cv.translate(padL.toFloat(), y.toFloat()); lStep.draw(cv); cv.restore()
            y += lStep.height
            // 最底一行
            cv.save(); cv.translate(padL.toFloat(), y.toFloat()); lClock.draw(cv); cv.restore()
            var x = padL + cw
            val iy = y + dp(5f)
            if (batt.isNotEmpty()) {
                val nw = widest(lNum)
                x -= nw
                cv.save(); cv.translate(x.toFloat(), y.toFloat()); lNum.draw(cv); cv.restore()
                x -= dp(2f)
                // 電池：寬 9、高 16（凸點 1＋本體 15）。本體裡 5 列小格（高 3,1,3,1,3），每列 3 格。
                x -= 9
                fill.color = CG
                fun r(l: Int, t: Int, rw: Int, rh: Int) = cv.drawRect((x + l).toFloat(), (iy + t).toFloat(), (x + l + rw).toFloat(), (iy + t + rh).toFloat(), fill)
                r(2, 0, 4, 1)                       // 凸點
                r(0, 1, 1, 15); r(8, 1, 1, 15)      // 左右邊
                r(1, 1, 7, 1); r(1, 15, 7, 1)       // 上下邊
                val n = batt.filter { it.isDigit() }.toIntOrNull() ?: 0
                val rows = when { n >= 80 -> 5; n >= 60 -> 4; n >= 40 -> 3; n >= 20 -> 2; n >= 5 -> 1; else -> 0 }
                val hs = intArrayOf(3, 1, 3, 1, 3)
                var ty = 3
                for (row in 0 until 5) {
                    for (col in 0 until 3) {
                        val on = if (charging) BOLT[row][col] == '1' else row >= 5 - rows
                        if (on) r(3 + col, ty, 1, hs[row])
                    }
                    ty += hs[row]
                }
            }
            if (temple) {
                x -= dp(4f)
                x -= 19
                fill.color = CG
                for (ry in WIFI.indices) for (rx in 0 until 19) if (WIFI[ry][rx] == '#')
                    cv.drawRect((x + rx).toFloat(), (iy + ry).toFloat(), (x + rx + 1).toFloat(), (iy + ry + 1).toFloat(), fill)
            }
            cv.restore()
        }

        override fun onDraw(cv: Canvas) {
            cv.drawColor(Color.BLACK)
            val w = width
            val h = height
            val bm = bitmap
            val c = cap
            if (c != null) {
                drawCap(cv, c)
            } else if (bm != null) {
                // 等比例放到最大、置中
                val sc = minOf(w.toFloat() / bm.width, h.toFloat() / bm.height)
                val dw = (bm.width * sc).toInt()
                val dh = (bm.height * sc).toInt()
                val l = (w - dw) / 2
                val t = (h - dh) / 2
                cv.drawBitmap(bm, null, Rect(l, t, l + dw, t + dh), bp)
            } else {
                val pad = 40
                val sl = StaticLayout.Builder.obtain(text, 0, text.length, tp, (w - pad * 2).coerceAtLeast(50))
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL).setLineSpacing(6f, 1f).build()
                cv.save()
                cv.translate(pad.toFloat(), 60f)
                sl.draw(cv)
                cv.restore()
                cv.drawText("小幫手 · 連線實驗 $VERSION", pad.toFloat(), (h - 30).toFloat(), small)
            }
            onDrawn?.let { onDrawn = null; it(w, h) }
        }
    }
}
