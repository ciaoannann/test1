package com.jj.glasstalk

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.audiofx.LoudnessEnhancer
import android.os.Handler
import android.os.Looper
import java.util.concurrent.TimeUnit

/**
 * 0.99.50：把 Claude 講話的聲音本身放大（JJ 12-29 07:46「為什麼還是這麼小聲呢」、07:48「那邊音量已經最大聲了」）。
 *
 * 手機的通話音量、眼鏡自己的音量、Claude 自己的音量三個都到頂了，再按音量鍵沒有用。
 * 等化器 App（Wavelet 那一類）的做法：找到那個 App 正在放的那一條聲音（系統給的編號），在上面掛一個系統本來就有的「加大」效果。
 * 只掛在 Claude 那一條，而且只有聲音走眼鏡（藍牙通話）的時候；電話、LINE、音樂都不碰。通話結束就拿掉，不留東西。
 *
 * 不知道的：有些手機的網路通話走的是直通的線，效果掛不上去。所以每次都把「走哪一種線、掛上了沒、前後多大聲」寫進紀錄，看數字，不用猜。
 * 紀錄只有數字跟狀態，沒有聲音、沒有內容。
 */
object ClaudeLoud {
    private const val PKG = "com.anthropic.claude"
    val NAMES = arrayOf("不加", "加一點", "加多一點")
    private val GAIN = intArrayOf(0, 600, 1000)          // 百分之一分貝

    private val main = Handler(Looper.getMainLooper())
    private var fx: LoudnessEnhancer? = null
    private var on = 0                                    // 現在掛在哪一條
    @Volatile private var bad = 0                         // 掛不上去的那一條：不要一直試、一直記
    @Volatile private var job = 0
    @Volatile private var busy = false
    var state = ""
        private set

    private fun log(s: String) = DiagLog.add("加大聲", s)

    private fun toGlasses(ctx: Context): Boolean = try {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.mode == AudioManager.MODE_IN_COMMUNICATION && am.communicationDevice?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
    } catch (_: Throwable) { false }

    /** 聲音模式變了、出口換了、有人開始或停止出聲：過一下再看。 */
    fun changed(ctx: Context, wait: Long = 2_500L) {
        val my = ++job
        val c = ctx.applicationContext
        main.postDelayed({ if (my == job) look(c) }, wait)
    }

    private var volAt = 0L
    /** 通話剛接到眼鏡：看眼鏡自己的通話音量有沒有跟上手機的。 */
    private fun glasses(ctx: Context) {
        val t = System.currentTimeMillis()
        if (t - volAt < 4_000L) return
        volAt = t
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val st = if (am.isBluetoothScoOn) 6 else AudioManager.STREAM_VOICE_CALL
            val cur = am.getStreamVolume(st); val max = am.getStreamMaxVolume(st)
            log("手機的通話音量 $cur/$max，問眼鏡的")
            HelperLink.vol(cur, max)
        } catch (_: Throwable) {}
    }

    private fun look(ctx: Context) {
        if (toGlasses(ctx)) glasses(ctx)
        val gain = GAIN.getOrElse(Prefs.claudeLoud) { 0 }
        // 0.99.52：12-29 07:58 量到 Claude 那一條走的是手機的「快車道」（紀錄裡開頭是 F），系統不讓外面的效果掛上去，所以先收起來，設定預設不加。
        // 量到的大小：最大 -9 分貝，還有空間可以放大，只是這條路進不去。
        if (gain == 0 || !toGlasses(ctx)) { drop(if (gain == 0) "設定是不加" else "通話停了，或聲音不是走眼鏡"); return }
        if (busy) { changed(ctx, 3_000L); return }
        busy = true
        Thread {
            var next = 0
            try {
                val uid = try { ctx.packageManager.getPackageUid(PKG, 0) } catch (_: Throwable) { -1 }
                val p = root("dumpsys audio | grep 'AudioPlaybackConfiguration'").lines().filter { it.contains("u/pid:$uid/") }.distinct()
                val live = p.filter { it.contains("state:started") }
                next = (live.ifEmpty { p }).firstNotNullOfOrNull { Regex("sessionId:(\\d+)").find(it)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { n -> n > 0 } } ?: 0
                // 0.99.51：12-29 07:54 實際看到 Claude 用的是 AAudio 那一種，上面那裡不寫編號（-1）。混音那邊還是有給它編號，用行程號碼去找
                if (next == 0) Regex("u/pid:$uid/(\\d+)").find((live.ifEmpty { p }).firstOrNull().orEmpty())?.groupValues?.get(1)?.let { pid ->
                    val rows = Regex("(?m)^.*?\\b(yes|no)\\s+$pid\\s+(\\d+)\\s.*$").findAll(root("dumpsys media.audio_flinger")).toList()
                    next = (rows.firstOrNull { it.groupValues[1] == "yes" } ?: rows.firstOrNull())?.groupValues?.get(2)?.toIntOrNull() ?: 0
                    if (next != on && (next == 0 || next != bad)) log("混音那邊找到 ${rows.size} 條，用 $next：" + rows.firstOrNull()?.value.orEmpty().replace(Regex("\\s+"), " ").trim().take(200))
                }
                if ((next != on || fx == null) && (next == 0 || next != bad)) {
                    log("Claude 有 ${p.size} 條聲音，正在放 ${live.size} 條，編號 $next：" + (live.ifEmpty { p }).firstOrNull().orEmpty().replace(Regex("\\s+"), " ").trim().take(260))
                    if (next != 0) log("加大以前：" + power(next))
                }
            } catch (t: Throwable) { DiagLog.error("加大聲", "找不到 Claude 的聲音", t) }
            val id = next
            main.post { busy = false; attach(ctx, id, gain) }
        }.start()
    }

    private fun attach(ctx: Context, id: Int, gain: Int) {
        if (!toGlasses(ctx)) { drop("通話停了"); return }
        if (id == 0) { state = "找不到 Claude 的聲音"; return }
        if (id == bad) return
        if (id == on && fx != null) { try { fx?.setTargetGain(gain) } catch (_: Throwable) {}; return }
        drop("")
        try {
            val e = LoudnessEnhancer(id)
            e.setTargetGain(gain)
            val r = e.setEnabled(true)
            fx = e; on = id
            state = "加了 ${gain / 100} 分貝"
            log("掛上去了：編號 $id，加 ${gain / 100} 分貝，開啟=${e.enabled}（$r）歸我管=${e.hasControl()}")
            val my = id
            for (s in longArrayOf(6_000L, 25_000L, 60_000L)) main.postDelayed({ if (on == my && fx != null) Thread { log("加大以後 ${s / 1000} 秒：" + power(my)) }.start() }, s)
        } catch (t: Throwable) {
            state = "這支手機掛不上去"
            bad = id
            DiagLog.error("加大聲", "掛不上去（編號 $id）", t)
        }
    }

    fun drop(why: String) {
        val e = fx ?: return
        fx = null; on = 0; state = ""
        try { e.enabled = false } catch (_: Throwable) {}
        try { e.release() } catch (_: Throwable) {}
        if (why.isNotEmpty()) log("拿掉了：$why")
    }

    /** 系統的混音那邊：這一條走哪一種線、有沒有掛效果、最近多大聲。 */
    private fun power(id: Int): String {
        val all = root("dumpsys media.audio_flinger")
        val blocks = all.split(Regex("(?m)^(?=(?:Output|Input) thread |\\s*(?:Output|Input) thread 0x)"))
        val mine = blocks.filter { b -> b.trimStart().startsWith("Output thread") && b.lines().any { l -> Regex("\\b(?:yes|no)\\s+\\d+\\s+$id\\b").containsMatchIn(l) } }
        if (mine.isEmpty()) return "混音那邊找不到這一條（共 ${blocks.size} 段，${all.length} 字）"
        return mine.joinToString("；") { b ->
            val head = Regex("type (\\d+) \\((\\w+)\\)").find(b)?.groupValues?.get(2) ?: "不明"
            val rate = Regex("Sample rate: (\\d+)").find(b)?.groupValues?.get(1).orEmpty()
            val dev = Regex("Output devices?: (.*)").find(b)?.groupValues?.get(1).orEmpty().trim().take(60)
            val flag = Regex("AudioStreamOut:.*?flags (.*)").find(b)?.groupValues?.get(1).orEmpty().trim().take(80)
            val fxs = Regex("(\\d+) Effect Chains").find(b)?.groupValues?.get(1) ?: "0"
            val has = if (Regex("(?i)effects? for session $id\\b").containsMatchIn(b)) "有我們的" else "沒看到我們的"
            val hist = b.substringAfter("Signal power history", "").lines().drop(1).takeWhile { it.isBlank() || it.contains("[") || Regex("-?\\d+\\.\\d").containsMatchIn(it) }.takeLast(40)
            val v = hist.flatMap { l -> Regex("-\\d+\\.\\d+").findAll(l.replace(Regex("sum\\([^)]*\\)"), "").substringAfter('[')).map { it.value.toDouble() }.toList() }
            val loud = v.filter { it > -60 }
            "線=$head 取樣=$rate 出口=$dev 旗標=$flag 效果串=$fxs/$has 大小聲=" + (if (v.isEmpty()) "沒有數字" else "最大 ${v.max()}，有聲音的平均 ${if (loud.isEmpty()) "沒有" else "%.1f".format(loud.average())}（${loud.size}/${v.size} 格）")
        }.take(700)
    }

    private fun root(cmd: String): String = try {
        val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        val sb = StringBuffer()
        val t = Thread { try { sb.append(p.inputStream.bufferedReader().readText()) } catch (_: Throwable) {} }
        t.start()
        if (!p.waitFor(12, TimeUnit.SECONDS)) p.destroyForcibly()
        t.join(1_000)
        sb.toString()
    } catch (_: Throwable) { "" }
}
