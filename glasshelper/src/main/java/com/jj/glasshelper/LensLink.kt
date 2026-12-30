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
        val VERSION: String = BuildConfig.VERSION_NAME
        const val GREEN = 0xFF40FF5E.toInt()
        const val DIM = 0xFF1E8A32.toInt()
    }

    @Volatile private var running = false
    @Volatile private var out: OutputStream? = null
    private val sender = Executors.newSingleThreadExecutor { r -> Thread(r, "lens-send").apply { isDaemon = true } }
    private val ui = Handler(Looper.getMainLooper())
    private var view: LensView? = null
    private val hider = Runnable { hide("timeout") }
    private val orphan = Runnable { hide("link lost") }
    /** 0.23.0：替手機打開／關掉 Rokid 自己的拍照頁 */
    val cam = RokidCam(svc) { send(it) }
    /** 0.25.0：人在 Rokid 那邊時，聽「回 Claude」這一句 */
    private val ear = Ear(svc) { send(it) }

    fun start() {
        if (running) return
        running = true
        try { svc.registerReceiver(screenRx, android.content.IntentFilter(android.content.Intent.ACTION_SCREEN_OFF).apply { addAction(android.content.Intent.ACTION_SCREEN_ON) }); rxOn = true } catch (_: Throwable) {}
        worn = try { Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, "vendor.rkd.glasses.is_take_on") as? String != "0" } catch (_: Throwable) { true }
        try { svc.registerReceiver(wearRx, android.content.IntentFilter("com.rokid.sprite.ACTION_TAKE_STATUS_CHANGED")); wearOn = true } catch (_: Throwable) {}
        Thread { loop() }.apply { isDaemon = true; name = "lens-link" }.start()
    }

    fun stop() {
        running = false
        ear.stop()
        if (rxOn) { rxOn = false; try { svc.unregisterReceiver(screenRx) } catch (_: Throwable) {} }
        if (wearOn) { wearOn = false; try { svc.unregisterReceiver(wearRx) } catch (_: Throwable) {} }
        try { out?.close() } catch (_: Exception) {}
        ui.post { msg.stop("stop"); hide("stop") }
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

    /**
     * 0.37.0：Rokid 的訊息框跳出來了，我們的畫面先收起來，框收掉再放回來。
     * 只是藏起來（視窗還在），內容照收、鏡腿照舊歸我們，框收掉馬上是最新的畫面。手機聽到 MSG 1 會先停住放字。
     */
    private var held = false
    @Volatile var boxOn = false
    val msg = MsgBox { on, why ->
        held = on
        view?.visibility = if (on) View.INVISIBLE else View.VISIBLE
        send("MSG ${if (on) 1 else 0} $why ours=${view != null}")
    }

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

    /**
     * 0.56.0：人在 Rokid 那邊的時候，也由小幫手自己數連點三下（以前只有手機在數）。
     * JJ 12-30 08:08「剛剛我點了好幾次，點三下都沒有回到這邊來」。08:07:23 量到：鏡片暗著，08:07:23.250 亮起來，之後只來兩下。
     * 鏡片暗著的時候，第一下被系統拿去把鏡片點亮，不會送給任何 App，所以只剩兩下。這裡把「剛剛亮起來」算成第一下。
     * 另外手機是照收到的時間數，無線會讓兩下擠在一起、少算一下；這裡用眼鏡自己的時間，不會。主執行緒叫。
     */
    private val back = ArrayList<Long>()
    private var wakeAt = 0L
    private var lostAt = 0L
    fun backKey(name: String, at: Long) {
        if (name == "KEY_LEFT" || name == "KEY_UP" || name == "KEY_RIGHT" || name == "KEY_DOWN") { back.clear(); wakeAt = 0L; return }
        if (name != "KEY_DASHBOARD" || view != null) return
        if (back.isNotEmpty() && at - back.last() > 600L) back.clear()
        if (back.isEmpty() && wakeAt != 0L && at - wakeAt in 0L..700L) back.add(wakeAt)
        wakeAt = 0L
        back.add(at)
        backDone(at)
    }
    private fun backWake() {
        if (view != null) return
        val now = android.os.SystemClock.uptimeMillis()
        // 「亮了」的通知有時候比第二下還晚到：已經有剛剛的幾下，就補在它們前面
        if (back.isNotEmpty() && now - back.last() < 700L) { back.add(0, back[0] - 200L); wakeAt = 0L; backDone(now) } else wakeAt = now
    }
    private fun backDone(at: Long) {
        if (back.size < 3) return
        val gaps = "${back[1] - back[0]},${back[2] - back[1]}"
        back.clear()
        eatUntil = at + 700L
        if (out == null) lostAt = at          // 手機那邊剛好在重開：記著，連上再補送
        send("TRIPLE gaps=$gaps")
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
                    ear.stop()
                    try { s?.close() } catch (_: Exception) {}
                }
            }
            // 0.42.0（JJ 12-27 18:07「為什麼畫面又跳到 Rokid？你在裝東西啊？」）：手機那邊斷線多半是在裝新版，幾秒就回來。
            // 先把原本的畫面留著 15 秒，接回來就換成新的；真的沒回來才收掉
            if (did) ui.post { ui.removeCallbacks(orphan); ui.postDelayed(orphan, 15_000L) }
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
        val late = android.os.SystemClock.uptimeMillis() - lostAt
        if (lostAt != 0L && late < 20_000L) send("TRIPLE late=$late")
        lostAt = 0L
        send("WEAR ${if (worn) 1 else 0}")
        while (running) {
            val line = readLine(ins) ?: break
            val w = line.trim().split(' ')
            when (w[0]) {
                "PING" -> send("PONG " + w.getOrElse(1) { "" })
                "STAT" -> send("STAT " + stat())
                "HIDE" -> ui.post { hide("asked") }
                // 0.54.0：VOL <手機現在的通話音量> <手機的最大>：回報眼鏡自己的三條音量；手機已經在最大、眼鏡的通話音量卻比較小，就補到最大
                "VOL" -> vol(w.getOrNull(1)?.toIntOrNull() ?: -1, w.getOrNull(2)?.toIntOrNull() ?: 0)
                "PAIR" -> ui.post { svc.openPair() }
                // 訊息框讓開：要 JJ 看過圖說好才打開，手機沒說 ON 就跟以前一樣
                "BOX" -> { boxOn = w.getOrNull(1) == "ON"; w.getOrNull(2)?.toLongOrNull()?.let { msg.plainMs = it + 700L }; if (!boxOn) ui.post { msg.stop("switched off") } }
                "CAM" -> when (w.getOrNull(1)) {
                    "OPEN" -> ui.post { hide("camera"); cam.open() }
                    "CLOSE" -> ui.post { cam.close("asked") }
                }
                // 0.44.0：GHOST ON <毫秒> <base64 的字>、GHOST OFF
                // 0.46.0：字分兩行（用換行隔開）就是「練習」那種：上面小字、下面大字；後面可以再接 <幾個實心>/<共幾個> 的點
                "GHOST" -> when (w.getOrNull(1)) {
                    "ON" -> {
                        val ms = (w.getOrNull(2)?.toLongOrNull() ?: 5000L).coerceIn(500L, 15_000L)
                        val raw = try { String(android.util.Base64.decode(w.getOrElse(3) { "" }, android.util.Base64.NO_WRAP), Charsets.UTF_8) } catch (_: Exception) { "" }
                        val t = if (raw.contains('\n')) raw.take(40) else raw.take(12)
                        val d = w.getOrNull(4)?.split('/')
                        val all = (d?.getOrNull(1)?.toIntOrNull() ?: 0).coerceIn(0, 10)
                        // 0.55.0：最後面多一個 ROBOT＝畫小機器人（ChatGPT 用的），沒寫就是小幽靈
                        val robot = w.getOrNull(5) == "ROBOT"
                        ui.post { ghostOn(ms, t, d?.getOrNull(0)?.toIntOrNull() ?: 0, all, robot) }
                    }
                    "OFF" -> ui.post { ghostOff() }
                }
                // 0.47.0：JJ 錄完同意加進去的唸法，手機整份送來（一行一種「哪一句|音」）。整句一模一樣才算
                "LEARN" -> {
                    val m = HashMap<String, String>()
                    try { String(android.util.Base64.decode(w.getOrElse(1) { "" }, android.util.Base64.NO_WRAP), Charsets.UTF_8) } catch (_: Exception) { "" }
                        .lines().forEach { l -> val i = l.indexOf('|'); if (i > 0 && l.length - i > 5 && m.size < 200) m[l.substring(i + 1).trim()] = l.substring(0, i) }
                    EarWords.learned = m
                    send("LEARNED ${m.size}")
                }
                "EAR" -> when (w.getOrNull(1)) {
                    "SHARE" -> { ear.share = w.getOrNull(2)?.toIntOrNull()?.coerceIn(0, 2) ?: 0; send("NOTE ear share=${ear.share}") }
                    "CUT" -> { ear.cut = w.getOrNull(2)?.toIntOrNull()?.coerceIn(0, 2) ?: 0; send("NOTE ear cut=${ear.cut}") }
                    "SELF" -> ear.self = w.getOrNull(2)?.toIntOrNull() ?: -1
                    "ON" -> { ear.teach = false; ear.keep = false; ear.watch = false; ear.pair = false; ear.start() }
                    "OFF" -> { ear.stop(); ear.teach = false; ear.keep = false; ear.watch = false; ear.pair = false }
                    "TEACH" -> { ear.teach = true; ear.keep = w.getOrNull(2) == "KEEP"; ear.watch = w.getOrNull(2) == "LIVE"; ear.pair = w.getOrNull(3) == "PAIR"; ear.start() }
                }
                "SNAP" -> ui.post {
                    // 0.17.0：把小幫手自己現在畫在鏡片上的那張畫面，原樣畫一份成圖傳回手機。
                    // 不是截整個眼鏡的螢幕（那要多一項權限），只有小幫手自己畫的東西；
                    // 用的是同一段畫圖程式、同一套字型，所以一格一格跟鏡片上的一樣。
                    val v = view
                    if (v == null || v.width <= 0 || v.height <= 0) send("SNAP none")
                    else try {
                        val bm = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
                        v.draw(Canvas(bm))
                        val bo = java.io.ByteArrayOutputStream()
                        bm.compress(Bitmap.CompressFormat.PNG, 100, bo)
                        bm.recycle()
                        send("SNAP ${v.width}x${v.height} " + android.util.Base64.encodeToString(bo.toByteArray(), android.util.Base64.NO_WRAP))
                    } catch (e: Throwable) { send("SNAP error " + e.javaClass.simpleName) }
                }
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

    /**
     * 0.54.0（JJ 12-29 07:46「為什麼還是這麼小聲呢」）：Hi Rokid 裡看到的「眼鏡音量」是媒體那一條。
     * 講電話用的是另一條「通話」，那一條要靠手機用藍牙通知才會跟著變，通話斷掉、重開機的時候可能沒通知到，手機寫 15、眼鏡還停在很小。
     * 只有手機自己已經在最大的時候才補；手機調小（點三下出去會壓到最小）的時候不動，照手機的。
     */
    private fun vol(cur: Int, max: Int) {
        try {
            val am = svc.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            fun v(t: Int) = try { "${am.getStreamVolume(t)}/${am.getStreamMaxVolume(t)}" } catch (_: Throwable) { "?" }
            val was = "mode=${am.mode} call=${v(0)} sco=${v(6)} media=${v(3)}"
            var now = ""
            if (max > 0 && cur >= max && am.getStreamVolume(0) < am.getStreamMaxVolume(0)) {
                am.setStreamVolume(0, am.getStreamMaxVolume(0), 0)
                now = " raised call=${v(0)} sco=${v(6)}"
            }
            send("NOTE vol $was$now")
        } catch (e: Throwable) { send("NOTE vol error " + e.javaClass.simpleName) }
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
        ui.removeCallbacks(orphan)
        ghostOwn = false
        try {
            val wm = svc.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            // 畫面上有東西要看的時候才不讓鏡片睡著；內容是空的（全黑）就照眼鏡平常的規矩讓它睡
            soft = cap?.optBoolean("rest") ?: false
            val wantKeep = (cap?.optBoolean("keepOn", true) ?: true) && (!soft || worn)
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
                if (held) v.visibility = View.INVISIBLE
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

    /** 小幽靈出來的時候我們的畫面不在，臨時開了一塊空白的：小幽靈走了就收掉。 */
    private var ghostOwn = false

    private fun ghostOn(ms: Long, text: String, dots: Int = 0, all: Int = 0, robot: Boolean = false) {
        val now = android.os.SystemClock.uptimeMillis()
        if (view == null) {
            show("", null, ms + 500L, true, org.json.JSONObject().put("idle", true).put("keepOn", true))
            ghostOwn = true
        }
        val v = view ?: return
        if (v.cap == null) { send("GHOST busy"); return }      // 整張圖正在上面，不蓋它
        // 0.46.0：練習的時候一直換字，已經在了就不要重新淡入
        if (v.ghostUntil <= now) v.ghostFrom = now
        v.ghostText = text; v.ghostUntil = now + ms; v.ghostDots = dots; v.ghostAll = all; v.ghostRobot = robot
        // 臨時開的那塊畫面是照第一次的時間收的，延長了就跟著延
        if (ghostOwn) { ui.removeCallbacks(hider); ui.postDelayed(hider, ms + 500L) }
        keepFlag(true)
        wakeLens()
        v.invalidate()
        send("GHOST shown own=$ghostOwn held=$held" + (if (robot) " robot" else ""))
    }

    private fun ghostOff() {
        val v = view ?: return
        val now = android.os.SystemClock.uptimeMillis()
        if (v.ghostUntil <= now) { if (ghostOwn) hide("ghost over"); return }
        v.ghostUntil = minOf(v.ghostUntil, now + 180L)      // 淡掉
        v.invalidate()
        if (ghostOwn) ui.postDelayed({ if (ghostOwn) hide("ghost over") }, 250L)
        else { val c = v.cap; keepFlag((c?.optBoolean("keepOn", true) ?: true) && (!soft || worn)) }
    }

    @Volatile private var keepOn = false
    /** 0.32.0：現在只留眼鏡電量。鏡片亮著就讓它亮，眼鏡自己要熄（拿下來了）就由它，不叫醒。 */
    @Volatile private var soft = false

    // 眼鏡系統的規矩（12-26 讀 sysconfig 的 PsensorObserver）：戴上會自己把鏡片叫醒，拿下來卻不會去關，只等時間到自己熄。
    // 所以只留電量的時候，一拿下來就不能再撐著，不然放在桌上會一直亮。戴回來再撐著。
    @Volatile private var worn = true
    private var wearOn = false
    private val wearRx = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context?, i: android.content.Intent?) {
            val on = i?.getStringExtra("glasses_take_state") ?: return
            worn = on != "0"
            send("WEAR ${if (worn) 1 else 0}")
            if (!soft) return
            send(if (worn) "NOTE put on, battery stays up" else "NOTE taken off, letting the lens sleep")
            keepFlag(worn)
        }
    }

    /** 主執行緒叫。 */
    private fun keepFlag(on: Boolean) {
        val v = view ?: return
        if (on == keepOn) return
        keepOn = on
        try {
            val cur = v.layoutParams as WindowManager.LayoutParams
            cur.flags = if (on) cur.flags or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON else cur.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON.inv()
            (svc.getSystemService(Context.WINDOW_SERVICE) as WindowManager).updateViewLayout(v, cur)
        } catch (_: Throwable) {
        }
    }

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
            if (i?.action == android.content.Intent.ACTION_SCREEN_ON) { backWake(); return }
            if (i?.action != android.content.Intent.ACTION_SCREEN_OFF) return
            if (view == null) return
            if (!keepOn) { send("NOTE lens went off while our blank screen was up (left alone)"); return }
            // 0.35.0：Rokid 的助理結束後六七秒會自己把鏡片關掉（12-26 19:17、20:04 都是），電量就跟著不見。
            // 還戴著就叫醒，拿下來了才由它熄
            if (soft && !worn) { send("NOTE lens went off while only the battery was up, glasses are off (left alone)"); return }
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
        ui.removeCallbacks(orphan)
        ui.removeCallbacks(hider)
        val v = view ?: return
        view = null
        keepOn = false
        ghostOwn = false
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
        // 0.44.0：小幽靈（見 Ghost）。它在的時候上面那幾行字先不畫，最底一排照舊
        var ghostText = ""
        var ghostFrom = 0L
        var ghostUntil = 0L
        var ghostDots = 0
        var ghostAll = 0
        var ghostRobot = false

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
        // 0.22.0：充電的閃電改成有轉折的（JJ：原本那個只是一條斜線，方向也怪）。
        // 上半從右上往左下、中間橫一筆、下半再從右邊往左下。寬 5、高 11，畫在圖示裡面（左起第 2 格、上起第 3 格）。
        // 眼鏡電池跟手機圖示用同一顆。
        private val BOLT2 = arrayOf("...XX", "..XX.", "..XX.", ".XX..", ".XX..", "XXXXX", "...XX", "..XX.", "..XX.", ".XX..", ".X...")
        private val fill = Paint()
        private var idleTickAt = 0L

        /**
         * 0.19.0：左下角「時間 天氣圖示 溫度」照 Rokid 自己桌面最下面那一行排（12-24 晚上量它的截圖：
         * 圖示跟數字一樣高、時間到圖示 8、圖示到溫度 5，數字高 13；我們的數字高 16，等比例是 10 跟 6）。
         * 原本：圖示是彩色表情字，高 24，比數字高出一截，兩邊間距 15 跟 9。
         * 做法：圖示（連同後面那個空白）縮成三分之二，再往上提一點讓它上下緣對齊數字；時間後面兩個空白收成一個。
         * 圖示還是原本那顆（JJ：「原本的太陽比較好看」），只是縮小。
         */
        private fun layClock(text: String, sp: Float, color: Int, width: Int): StaticLayout {
            val p = TextPaint(Paint.ANTI_ALIAS_FLAG)
            p.color = color
            p.textSize = sp * resources.displayMetrics.scaledDensity
            var t = if (text.isEmpty()) " " else text
            var a = -1
            for (i in t.indices) if (t[i].code >= 0x2000) { a = i; break }
            val out: CharSequence
            if (a < 0) out = t else {
                if (a >= 2 && t[a - 1] == ' ' && t[a - 2] == ' ') { t = t.removeRange(a - 1, a); a -= 1 }
                var b = a
                while (b < t.length && t[b].code >= 0x2000) b++
                if (b < t.length && t[b] == ' ') b++
                val sb = android.text.SpannableString(t)
                val full = p.textSize
                sb.setSpan(object : android.text.style.MetricAffectingSpan() {
                    private fun apply(tp: TextPaint) { tp.textSize = full * 2f / 3f; tp.baselineShift -= (full * 0.12f).toInt() }
                    override fun updateDrawState(tp: TextPaint) = apply(tp)
                    override fun updateMeasureState(tp: TextPaint) = apply(tp)
                }, a, b, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                out = sb
            }
            return StaticLayout.Builder.obtain(out, 0, out.length, p, width.coerceAtLeast(20))
                .setAlignment(Layout.Alignment.ALIGN_NORMAL).setIncludePad(true).build()
        }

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

        // ── 卡片：天氣（12-24 JJ 看過圖選的，A＝未來幾天一排、B＝今天每幾小時的溫度線加降雨長條）──
        // 畫在字幕那一塊的正上方。尺寸是照 480×640 的設計圖訂的，別的寬度就等比例縮放。
        private val CDD = 0xFF005A00.toInt()
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        private val solid = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val rf = android.graphics.RectF()

        private fun tp(px: Float, color: Int, bold: Boolean = false) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = px; this.color = color
            if (bold) typeface = android.graphics.Typeface.DEFAULT_BOLD
        }

        /** 把字的「頂端」放在 y（跟設計圖的量法一樣），x 是左邊；center=true 時 x 是中心。 */
        private fun txt(cv: Canvas, s: String, x: Float, y: Float, p: TextPaint, center: Boolean = false) {
            val w = p.measureText(s)
            cv.drawText(s, if (center) x - w / 2 else x, y - p.fontMetrics.ascent * 0.92f, p)
        }

        private fun arc(cv: Canvas, l: Float, t: Float, r: Float, b: Float, start: Float, sweep: Float) {
            rf.set(l, t, r, b); cv.drawArc(rf, start, sweep, false, line)
        }

        private fun icSun(cv: Canvas, cx: Float, cy: Float, r: Float) {
            cv.drawCircle(cx, cy, r, line)
            for (i in 0 until 8) {
                val a = i * Math.PI / 4
                val ca = Math.cos(a).toFloat(); val sa = Math.sin(a).toFloat()
                cv.drawLine(cx + ca * (r + r * 0.4f), cy + sa * (r + r * 0.4f), cx + ca * (r + r * 0.9f), cy + sa * (r + r * 0.9f), line)
            }
        }

        private fun icCloud(cv: Canvas, x: Float, y: Float, s: Float) {
            arc(cv, x, y + s * 0.35f, x + s * 0.6f, y + s, 90f, 180f)
            arc(cv, x + s * 0.25f, y, x + s * 0.95f, y + s * 0.75f, 180f, 160f)
            arc(cv, x + s * 0.8f, y + s * 0.3f, x + s * 1.5f, y + s, 270f, 180f)
            cv.drawLine(x + s * 0.3f, y + s, x + s * 1.15f, y + s, line)
        }

        /** 圖示畫在 (x,y) 起、寬約 1.5s、高約 s 的框裡。認不得的名字就畫雲。 */
        private fun icon(cv: Canvas, name: String, x: Float, y: Float, s: Float, color: Int, stroke: Float) {
            line.color = color; line.strokeWidth = stroke
            when (name) {
                "sun" -> icSun(cv, x + s * 0.75f, y + s * 0.5f, s * 0.3f)
                "rain" -> {
                    icCloud(cv, x, y, s * 0.8f)
                    for (i in 0 until 3) {
                        val xx = x + s * 0.35f + i * s * 0.3f
                        cv.drawLine(xx, y + s * 0.92f, xx - s * 0.1f, y + s * 1.2f, line)
                    }
                }
                "partly" -> { icSun(cv, x + s * 1.0f, y + s * 0.3f, s * 0.22f); icCloud(cv, x, y + s * 0.2f, s * 0.8f) }
                else -> icCloud(cv, x, y, s)
            }
        }

        /** 回傳卡片的上緣（給診斷用）。capTop 是字幕那一塊的上緣。 */
        private fun drawWeather(cv: Canvas, wx: org.json.JSONObject, capTop: Int): Int {
            val k = width / 480f
            val x0 = 18f * k; val x1 = 462f * k
            val hgt = 290f * k
            // 0.15.0：卡片釘在鏡片最上面不動（原本跟著字幕高度上下移，使用者說「跳來跳去的好難看」）
            val y0 = 8f * k
            val y1 = y0 + hgt
            line.color = CD; line.strokeWidth = 2f * k
            rf.set(x0, y0, x1, y1); cv.drawRoundRect(rf, 16f * k, 16f * k, line)
            txt(cv, wx.optString("place"), x0 + 18 * k, y0 + 12 * k, tp(18 * k, CD))
            val hours = wx.optJSONArray("hours")
            val days = wx.optJSONArray("days")
            if (hours != null && hours.length() >= 2) {
                // B：今天＋每幾小時
                icon(cv, wx.optString("icon"), x0 + 22 * k, y0 + 46 * k, 50 * k, CG, 2f * k)
                txt(cv, wx.optString("temp"), x0 + 120 * k, y0 + 38 * k, tp(52 * k, CG, true))
                txt(cv, wx.optString("cond"), x0 + 226 * k, y0 + 48 * k, tp(22 * k, CG))
                txt(cv, (wx.optString("range") + "   " + wx.optString("rain")).trim(), x0 + 226 * k, y0 + 78 * k, tp(17 * k, CD))
                val n = hours.length().coerceAtMost(8)
                val gx0 = x0 + 40 * k; val gx1 = x1 - 30 * k
                val gy0 = y0 + 150 * k; val gy1 = y0 + 222 * k
                var lo = Double.MAX_VALUE; var hi = -Double.MAX_VALUE
                for (i in 0 until n) { val t = hours.getJSONObject(i).optDouble("t", 0.0); lo = minOf(lo, t); hi = maxOf(hi, t) }
                lo -= 1; hi += 1
                val xs = FloatArray(n) { gx0 + (gx1 - gx0) * it / (n - 1) }
                val ys = FloatArray(n) { (gy1 - (hours.getJSONObject(it).optDouble("t", 0.0) - lo) / (hi - lo) * (gy1 - gy0)).toFloat() }
                line.color = CG; line.strokeWidth = 3f * k
                for (i in 0 until n - 1) cv.drawLine(xs[i], ys[i], xs[i + 1], ys[i + 1], line)
                solid.color = CG
                val pt = tp(17 * k, CG)
                for (i in 0 until n) {
                    cv.drawCircle(xs[i], ys[i], 4f * k, solid)
                    val t = hours.getJSONObject(i).optDouble("t", 0.0)
                    txt(cv, "${Math.round(t)}°", xs[i], ys[i] - 26 * k, pt, true)
                }
                val by = y0 + 262 * k
                solid.color = CD
                for (i in 0 until n) {
                    val p = hours.getJSONObject(i).optDouble("rain", 0.0).coerceIn(0.0, 100.0)
                    val bh = (p * 0.28 * k).toFloat().coerceAtLeast(2f * k)
                    rf.set(xs[i] - 9 * k, by - bh, xs[i] + 9 * k, by); cv.drawRoundRect(rf, 3f * k, 3f * k, solid)
                }
                line.color = CDD; line.strokeWidth = 1f * k
                cv.drawLine(gx0 - 16 * k, by, gx1 + 16 * k, by, line)
                val ph = tp(15 * k, CD)
                for (i in 0 until n) txt(cv, hours.getJSONObject(i).optString("h"), xs[i], by + 4 * k, ph, true)
                txt(cv, "雨", x0 + 18 * k, by - 26 * k, tp(14 * k, CD))
            } else {
                // A：今天＋未來幾天
                icon(cv, wx.optString("icon"), x0 + 22 * k, y0 + 52 * k, 64 * k, CG, 2f * k)
                txt(cv, wx.optString("temp"), x0 + 140 * k, y0 + 40 * k, tp(64 * k, CG, true))
                txt(cv, wx.optString("cond"), x0 + 262 * k, y0 + 56 * k, tp(22 * k, CG))
                txt(cv, wx.optString("range"), x0 + 262 * k, y0 + 88 * k, tp(18 * k, CD))
                txt(cv, wx.optString("rain"), x0 + 262 * k, y0 + 112 * k, tp(18 * k, CD))
                line.color = CDD; line.strokeWidth = 1f * k
                cv.drawLine(x0 + 16 * k, y0 + 150 * k, x1 - 16 * k, y0 + 150 * k, line)
                val n = (days?.length() ?: 0).coerceAtMost(6)
                if (n > 0) {
                    val cw = (x1 - x0 - 20 * k) / n
                    val pd = tp(17 * k, CD); val phi = tp(20 * k, CG); val plo = tp(16 * k, CD)
                    for (i in 0 until n) {
                        val d = days!!.getJSONObject(i)
                        val cx = x0 + 10 * k + cw * i + cw / 2
                        txt(cv, d.optString("d"), cx, y0 + 160 * k, pd, true)
                        icon(cv, d.optString("icon"), cx - 24 * k, y0 + 190 * k, 34 * k, CG, 2f * k)
                        txt(cv, d.optString("hi"), cx, y0 + 232 * k, phi, true)
                        txt(cv, d.optString("lo"), cx, y0 + 258 * k, plo, true)
                    }
                }
            }
            return y0.toInt()
        }

        private fun drawCap(cv: Canvas, c: org.json.JSONObject) {
            val den = resources.displayMetrics.density
            fun dp(v: Float) = (v * den).toInt()
            val w = width
            val h = height
            val padL = dp(12f); val padR = dp(12f); val padT = dp(8f); val padB = dp(12f)
            val cw = w - padL - padR
            val gh = android.os.SystemClock.uptimeMillis() < ghostUntil
            val user = if (gh) "" else c.optString("user"); val body = if (gh) "" else c.optString("body"); val card = if (gh) "" else c.optString("card")
            val step = if (gh) "" else c.optString("step"); val clock = c.optString("clock")
            val batt = c.optString("batt"); val charging = c.optBoolean("charging"); val temple = c.optBoolean("temple")
            val size = c.optDouble("size", 15.0).toFloat()

            // 使用者那句最多留 3 行，超過只留最後 3 行（原本講多少排多少，一直往上擠）
            var lUser = lay(user, 12f, CD, cw - dp(60f))
            if (lUser.lineCount > 3) {
                val from = lUser.getLineStart(lUser.lineCount - 3)
                lUser = lay("…" + user.substring(from.coerceIn(0, user.length)), 12f, CD, cw - dp(60f))
                if (lUser.lineCount > 3) lUser = lay(user.substring(from.coerceIn(0, user.length)), 12f, CD, cw - dp(60f))
            }
            // 0.39.0：傳訊息的時候，內容上面一行暗字「Messenger　傳給 誰」，靠左（12-27 15:36 JJ 看圖說「先把鏡片的顯示弄上去」）。
            // 有這一行就不畫右上那句，兩個不會同時出現；沒有這一行就跟以前完全一樣
            val head = if (gh) "" else c.optString("head")
            val lHead = if (head.isEmpty()) null else lay(head, 12f, CD, cw)
            val topH = if (lHead != null) lHead.height + dp(2f) else lUser.height + dp(6f)
            val lBody = lay(body, size, CG, cw)
            val lCard = lay(card, 10f, CD, cw)
            val lStep = lay(step, 12f, CD, cw)
            val lClock = layClock(clock, 14f, CG, cw)
            // 0.18.0：字幕清掉之後（idle），整片全黑、只留右下角這一排，亮度八分之三——
            // 使用者看一眼就知道「現在是我們的字幕模式」；整片都沒有＝在 Rokid 那邊。
            val idle = c.optBoolean("idle")
            // 0.32.0：rest＝不在口袋模式、也沒開語音，只畫眼鏡電量。手機電量只拿來空出位置，這樣電量跟平常那一排同一格，不會跳。
            val rest = c.optBoolean("rest")
            val SC = if (idle || rest) 0xFF005F00.toInt() else CG
            val lNum = lay(batt, 14f, SC, cw)
            val total = topH + lBody.height + lCard.height + dp(4f) + lStep.height + lClock.height
            var y = h - padB - total
            capInfo = "lines=${lBody.lineCount} top=$y"
            // 測試畫面的記號：左上角一行小小的暗字（12-24：假的字幕跟真的分不出來，嚇到使用者）
            val tag = c.optString("tag")
            if (tag.isNotEmpty()) txt(cv, tag, padL.toFloat(), dp(8f).toFloat(), tp(16f * w / 480f, CD))
            val wx = c.optJSONObject("wx")
            var clipTop = padT
            if (wx != null) {
                val ct = drawWeather(cv, wx, y)
                // 字只在卡片下面那一塊畫；放不下就從最上面（最舊的）切掉，不會畫進卡片裡
                clipTop = (ct + (290f + 8f) * w / 480f).toInt()
                capInfo += " card=weather cardTop=$ct textTop=$clipTop cut=${if (y < clipTop) clipTop - y else 0}"
            }
            cv.save()
            cv.clipRect(0, clipTop, w, h)
            // 右上：使用者那句。這一塊整個靠右，裡面的字從左排
            if (lHead != null) { cv.save(); cv.translate(padL.toFloat(), y.toFloat()); lHead.draw(cv); cv.restore() }
            else {
                val uw = widest(lUser)
                cv.save(); cv.translate((padL + cw - uw).toFloat(), y.toFloat()); lUser.draw(cv); cv.restore()
            }
            y += topH
            cv.save(); cv.translate(padL.toFloat(), y.toFloat()); lBody.draw(cv); cv.restore()
            y += lBody.height
            cv.save(); cv.translate(padL.toFloat(), y.toFloat()); lCard.draw(cv); cv.restore()
            y += lCard.height + dp(4f)
            cv.save(); cv.translate(padL.toFloat(), y.toFloat()); lStep.draw(cv); cv.restore()
            y += lStep.height
            // 最底一行
            // 0.20.0：最底這一排（時間、天氣、右邊的圖示跟電量）整排縮成 Rokid 自己桌面那一行的大小。
            // 12-24 晚上量 Rokid 的截圖：它的數字高 13，我們是 16，所以整排乘 13/16。
            // 只縮「畫出來的大小」：左邊貼齊原本的左緣、右邊貼齊原本的右緣、下緣不動；
            // 這一行佔的高度照舊算，上面的字幕位置完全不變。
            val iy = y + dp(5f)
            val rowK = 13f / 16f
            val rowBottom = (iy + 16).toFloat()
            cv.save(); cv.scale(rowK, rowK, padL.toFloat(), rowBottom)
            cv.translate(padL.toFloat(), y.toFloat()); lClock.draw(cv); cv.restore()
            var x = padL + cw
            cv.save(); cv.scale(rowK, rowK, (padL + cw).toFloat(), rowBottom)
            fill.isAntiAlias = true
            // 0.16.0 手機電量：排在最右邊（眼鏡電量的右邊）。一個小手機＋數字，一直顯示。
            // 小手機跟電池同樣寬 9、高 16、同一條上下緣；跟眼鏡電量數字的距離＝扇形到電池的距離（4dp）。
            val pbatt = c.optString("pbatt")
            if (pbatt.isNotEmpty()) {
                val lP = lay(pbatt, 14f, SC, cw)
                x -= widest(lP)
                if (!rest) { cv.save(); cv.translate(x.toFloat(), y.toFloat()); lP.draw(cv); cv.restore() }
                x -= dp(2f)
                x -= 9
                fill.color = if (rest) Color.BLACK else SC
                fun p(l: Int, t: Int, rw: Int, rh: Int) = cv.drawRect((x + l).toFloat(), (iy + t).toFloat(), (x + l + rw).toFloat(), (iy + t + rh).toFloat(), fill)
                p(0, 0, 9, 1); p(0, 15, 9, 1)       // 上下邊
                p(0, 0, 1, 16); p(8, 0, 1, 16)      // 左右邊
                if (c.optBoolean("pcharging")) {
                    // 0.22.0：手機插著電 → 裡面換成閃電（聽筒跟按鍵先不畫），跟眼鏡電池充電時同一種畫法
                    for (bi in BOLT2.indices) for (bj in 0 until 5) if (BOLT2[bi][bj] == 'X') p(2 + bj, 3 + bi, 1, 1)
                } else {
                    p(3, 2, 3, 1)                       // 聽筒
                    p(3, 12, 3, 2)                      // 下面那顆鍵
                }
                if (batt.isNotEmpty()) x -= dp(4f)
            }
            if (batt.isNotEmpty()) {
                val nw = widest(lNum)
                x -= nw
                cv.save(); cv.translate(x.toFloat(), y.toFloat()); lNum.draw(cv); cv.restore()
                x -= dp(2f)
                // 電池：寬 9、高 16（凸點 1＋本體 15）。本體裡 5 列小格（高 3,1,3,1,3），每列 3 格。
                x -= 9
                fill.color = SC
                fun r(l: Int, t: Int, rw: Int, rh: Int) = cv.drawRect((x + l).toFloat(), (iy + t).toFloat(), (x + l + rw).toFloat(), (iy + t + rh).toFloat(), fill)
                r(2, 0, 4, 1)                       // 凸點
                r(0, 1, 1, 15); r(8, 1, 1, 15)      // 左右邊
                r(1, 1, 7, 1); r(1, 15, 7, 1)       // 上下邊
                val n = batt.filter { it.isDigit() }.toIntOrNull() ?: 0
                val rows = when { n >= 80 -> 5; n >= 60 -> 4; n >= 40 -> 3; n >= 20 -> 2; n >= 5 -> 1; else -> 0 }
                val hs = intArrayOf(3, 1, 3, 1, 3)
                var ty = 3
                if (charging) {
                    for (bi in BOLT2.indices) for (bj in 0 until 5) if (BOLT2[bi][bj] == 'X') r(2 + bj, 3 + bi, 1, 1)
                } else for (row in 0 until 5) {
                    for (col in 0 until 3) {
                        if (row >= 5 - rows) r(3 + col, ty, 1, hs[row])
                    }
                    ty += hs[row]
                }
            }
            // 0.18.0 狀態圖示（照 JJ 12-24 手繪的順序：扇形、麥克風、口袋、眼鏡電量、手機電量）。都跟數字一樣高（16）。
            // 口袋：pk=1 在口袋模式；pk=0 不在→加一條斜線；沒有 pk 這一欄（舊版 GlassTalk）就不畫。
            val pk = if (rest) -1 else c.optInt("pk", -1)
            if (pk >= 0) {
                x -= 4          // 0.21.0：口袋到電池收緊（畫面上 4 格→3 格）
                x -= 13
                fill.color = SC
                fun q(l: Int, t: Int, rw: Int, rh: Int) = cv.drawRect((x + l).toFloat(), (iy + t).toFloat(), (x + l + rw).toFloat(), (iy + t + rh).toFloat(), fill)
                q(3, 0, 7, 1); q(3, 0, 1, 5); q(9, 0, 1, 5)             // 手機露出袋口的一小截
                q(0, 5, 13, 1)                                           // 袋口
                q(0, 5, 1, 7); q(12, 5, 1, 7)                            // 兩邊
                q(1, 12, 1, 2); q(11, 12, 1, 2); q(2, 14, 1, 1); q(10, 14, 1, 1); q(3, 15, 7, 1)   // 圓底
                if (pk == 0) {
                    line.color = SC; line.strokeWidth = 2f
                    cv.drawLine((x - 1).toFloat(), (iy + 16).toFloat(), (x + 13).toFloat(), (iy - 1).toFloat(), line)
                }
            }
            // 麥克風：Claude 語音畫面那顆麥克風開著（有在聽）才畫；沒在通話、靜音都不畫。
            if (c.optBoolean("mic")) {
                x -= dp(4f)
                x -= 11
                fill.color = SC
                fun m(l: Int, t: Int, rw: Int, rh: Int) = cv.drawRect((x + l).toFloat(), (iy + t).toFloat(), (x + l + rw).toFloat(), (iy + t + rh).toFloat(), fill)
                m(4, 0, 3, 1); m(3, 1, 5, 8); m(4, 9, 3, 1)             // 膠囊
                m(1, 6, 1, 4); m(9, 6, 1, 4); m(2, 10, 1, 1); m(8, 10, 1, 1); m(3, 11, 5, 1)   // U 形托
                m(5, 12, 1, 3); m(2, 15, 7, 1)                           // 腳
            }
            // 0.38.0（JJ 12-27 13:07「我希望可以在鏡片上正確分出來」，13:11 看過圖）：語音開著、可是靜音中＝空心的麥克風加一條斜線。
            // 什麼都沒畫＝語音沒開。斜線旁邊先擦掉一點，才看得清楚。
            else if (c.optBoolean("mm")) {
                x -= dp(4f)
                x -= 11
                fill.color = SC
                fun m(l: Int, t: Int, rw: Int, rh: Int) = cv.drawRect((x + l).toFloat(), (iy + t).toFloat(), (x + l + rw).toFloat(), (iy + t + rh).toFloat(), fill)
                m(4, 0, 3, 1); m(3, 1, 1, 8); m(7, 1, 1, 8); m(4, 9, 3, 1)
                m(1, 6, 1, 4); m(9, 6, 1, 4); m(2, 10, 1, 1); m(8, 10, 1, 1); m(3, 11, 5, 1)
                m(5, 12, 1, 3); m(2, 15, 7, 1)
                line.color = Color.BLACK; line.strokeWidth = 3.4f
                cv.drawLine((x - 1).toFloat(), (iy + 16).toFloat(), (x + 12).toFloat(), (iy - 1).toFloat(), line)
                line.color = SC; line.strokeWidth = 1.7f
                cv.drawLine((x - 1).toFloat(), (iy + 16).toFloat(), (x + 12).toFloat(), (iy - 1).toFloat(), line)
                x -= 2          // 斜線會伸出來一點，扇形讓開
            }
            if (temple) {
                x -= if (c.optBoolean("mic") || c.optBoolean("mm")) 3 else 4   // 0.21.0：扇形到麥克風收緊（畫面上 5 格→3 格）；麥克風到口袋維持 5 格
                x -= 19
                fill.color = SC
                for (ry in WIFI.indices) for (rx in 0 until 19) if (WIFI[ry][rx] == '#')
                    cv.drawRect((x + rx).toFloat(), (iy + ry).toFloat(), (x + rx + 1).toFloat(), (iy + ry + 1).toFloat(), fill)
            }
            // 0.21.0：字幕清掉之後那排暗暗的圖示，最左邊（扇形左邊）加上時鐘，一樣是暗的。
            // 這時候手機不送時間過來（整片是清空的），所以小幫手自己看眼鏡的時鐘，每分鐘自己重畫一次。
            // 0.36.0（JJ 12-27 09:36 要的，09:49 看圖同意）：只留眼鏡電量的時候（rest）也在電量左邊放時間，一樣暗、同樣的間距。
            if (idle || rest) {
                val lT = lay(java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date()), 14f, SC, cw)
                x -= 6
                x -= widest(lT)
                cv.save(); cv.translate(x.toFloat(), y.toFloat()); lT.draw(cv); cv.restore()
                val now = System.currentTimeMillis()
                if (now >= idleTickAt) {
                    val wait = 60_000L - now % 60_000L + 300L
                    idleTickAt = now + wait
                    postInvalidateDelayed(wait)
                }
            }
            fill.isAntiAlias = false
            cv.restore()   // 最底一排的縮放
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
                val now = android.os.SystemClock.uptimeMillis()
                if (ghostUntil != 0L) {
                    if (now < ghostUntil) { Ghost.draw(cv, w, h, ghostText, now - ghostFrom, ghostUntil - now, ghostDots, ghostAll, ghostRobot); postInvalidateDelayed(60L) }
                    else ghostUntil = 0L
                }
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
