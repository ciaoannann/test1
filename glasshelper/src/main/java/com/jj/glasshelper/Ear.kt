package com.jj.glasshelper

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.BatteryManager
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 0.25.0 小幫手自己聽一句話：「回 Claude」（JJ 12-26 10:49 想到的）、「Hey Claude」（安安 12-26 12:18 想的，0.26.0）、「收音」（說過「靜音」之後開回來，0.27.0）。
 *
 * - 只有人退到 Rokid 那邊、說了「靜音」、或（0.31.0 起）正在跟 Claude 語音可是手機讀不到字幕，手機說「開始聽」（EAR ON）才聽；一回來（EAR OFF）、跟手機斷線、或聽滿一小時，就關掉麥克風。
 * - 聲音只在眼鏡的記憶體裡過一下就丟掉，不存檔、不送出去。送給手機的只有「聽到了」，跟次數、電量這些數字；
 *   開頭像「回…」「Hey…」但沒認到的短句，會把聽到的音（拼音）送去寫紀錄，拿來調準。
 * - 例外（0.50.0，JJ 12-28 10:48 自己在手機設定裡選的）：選了手機上的第二個模型，4.5 秒以內的短句才把那一句的聲音送到他的手機去認，認完就丟，不存、不上網。
 *   0.51.0（JJ 12-28 11:26「那起碼我現在沒叫他跑模型了」）：只選第二個的時候，眼鏡完全不跑辨識的模型，手機沒回答才自己認那一句（EAR SELF）。
 *   太長的只送開頭 2.6 秒，手機只看是不是「傳訊息給…」。
 * - 省電：先看有沒有聲音，有聲音才切成一句一句，而且只有短的（0.4 到 3.5 秒）才拿去認。長篇講話、講電話不會拿去認。
 * - 辨識用 sherpa-onnx（Apache 2.0）的小模型，放在小幫手裡面，不用網路。
 */
class Ear(private val svc: HelperService, private val say: (String) -> Unit) {

    companion object {
        private const val RATE = 16_000
        private const val FRAME = RATE / 10          // 一次看 0.1 秒
        private const val PRE = 4                    // 開口前多留 0.4 秒，第一個字才不會被切掉
        private const val QUIET = 6                  // 停 0.6 秒算講完
        private const val MIN_LOUD = 3
        private const val MAX_FRAMES = 45
        private const val LIMIT_MS = 3_600_000L
        private const val STAT_MS = 300_000L
        private const val DIR = "kws"
        // 0.26.0：旁邊有人講話的時候，四周的聲音一直不停，句子切不開。12-26 12:10 在早餐店講了好幾次都沒回來。
        // 戴眼鏡的人離麥克風近，聲音大很多，所以看「比這一句最大聲的小了多少」：小 12 分貝以上就當作他停下來了；
        // 忽然大了 8 分貝就當作他開口了，前面旁邊人的聲音不要。合成的人聲試過：旁邊有人聲時 50 次從認到 9 次變成 38 次。
        private const val JUMP_DB = 8.0
        private const val DROP_DB = 12.0
        // 0.45.0：小聲的先放大再認。12-27 21:06 JJ 鎖著手機小聲喊（-32 分貝），兩次整句都是空的，什麼音都沒聽出來。
        // 電腦上用合成人聲量過：-32 分貝 120 句認到 69 → 79，-40 分貝 38 → 70，整句空白的 36 → 0；420 句別的話一次都沒有誤認。
        // 只放大、不縮小，最多 30 分貝；一句一句自己算，四周多大聲不影響「有沒有人在講話」的判斷。
        private const val WANT_DB = -15.0
        // 0.52.0（JJ 12-28 11:52「周圍很大聲，卻沒有傳到手機的，有嗎？」）：四周一直吵的時候，看大小聲切不出他的話。
        // 電腦上用真的引擎、風、火車、雨聲疊口令（他的聲音比四周大 5 到 15 分貝）：看大小聲 516 次切出 131 次，改聽像不像人聲 407 次；
        // 噪音本身一次都沒有被當成口令。所以最近五秒最安靜的那一下都還超過 -50 分貝，就算很吵，改用人聲判斷；最近兩秒有低於 -54 再換回來。
        // 0.52.1：本來是兩秒，可是有人連續講兩秒沒停也會被當成很吵，一分鐘白換好幾次（12-28 12:12 的紀錄），改五秒。
        // 安靜的地方完全照舊。旁邊有人一直講話的，人聲判斷分不出是誰，還是靠他比較大聲（JUMP_DB、DROP_DB）。
        private const val NOISY_ON = -50.0
        private const val NOISY_OFF = -54.0
        private const val MAX_GAIN_DB = 30.0
        // 0.53.0（JJ 12-28 11:56「如果他收到很小聲人聲也要傳，這也不行吧？」）：小模型優先的時候，像人聲之外還要夠大聲。
        // 不跟四周比，吵的地方不用喊。
        // 0.53.1：0.53.0 訂 -38，太高了。12-28 13:15 到 13:17 JJ 靜音中小聲說了兩三次「收音」都沒反應：麥克風有開，
        // 可是六段都不到 -38，當成遠處的人丟掉了。電腦上量過：-42 分貝的口令，線訂 -38 一句都送不出去，訂 -50 全部送得出去、也認得對。
        // 多送幾段旁邊人的話沒有關係，手機會擋（到今天一百多段平常講話沒有一段當成口令）；漏掉他自己的才嚴重。
        private const val LINE_DB = -50.0
        private const val LOW_DB = LINE_DB - 6       // 低於這個小模型連開都不用開，安靜的時候不多花電
        private const val HANG = 10                  // 掉到線下面之後，小模型再聽一秒
    }

    /**
     * 0.53.0：把一直進來的聲音切成一句一句。mode：0＝自動（安靜看大小聲，很吵才換小模型）、1＝小模型優先、2＝小幫手優先（只看大小聲，原本的）。
     * JJ 12-28 11:56「在設定裡給我一個按鈕…小模型優先，小幫手優先」。抽出來是為了練習的時候兩種同時切同一句，才比得準。
     */
    private class Cut(val mode: Int) {
        class Seg(val kind: String, val f: List<FloatArray>, val peak: Double, val loud: Int)
        var talking = false; private set
        private val pre = ArrayDeque<FloatArray>()
        private val cur = ArrayList<FloatArray>()
        private var loudN = 0; private var quietN = 0; private var peak = -120.0

        /** sv＝這 0.1 秒像人聲幾分，noisy＝四周很吵。講完一段就回傳，還沒講完回 null。 */
        fun feed(f: FloatArray, db: Double, gate: Double, sv: Int, noisy: Boolean): Seg? {
            val model = mode == 1 || (mode == 0 && noisy)
            if (!talking) {
                pre.addLast(f); while (pre.size > PRE + 1) pre.removeFirst()
                if (if (model) sv >= 50 && db > LOW_DB else db > gate) { talking = true; cur.clear(); cur.addAll(pre); pre.clear(); loudN = 1; quietN = 0; peak = db }
                return null
            }
            if (db > peak + JUMP_DB && cur.size > PRE + 2) { val keep = cur.takeLast(PRE); cur.clear(); cur.addAll(keep); loudN = 0; quietN = 0 }
            peak = max(peak, db)
            if (cur.size <= MAX_FRAMES) cur.add(f)       // 太長的不留，反正不認
            if (if (model) sv >= 50 && db > peak - DROP_DB else db > max(gate, peak - DROP_DB)) { loudN++; quietN = 0 } else quietN++
            if (quietN < QUIET) return null
            talking = false
            val s = Seg(if (model && peak < LINE_DB) "far" else if (cur.size > MAX_FRAMES) "long" else if (loudN < MIN_LOUD) "short" else "ok", ArrayList(cur), peak, loudN)
            cur.clear()
            return s
        }
    }

    /** 0.45.0 練習：聽到的每一句都只把「音」跟大小聲送回手機，不當口令。聲音一樣不存、不送。 */
    @Volatile var teach = false
    /**
     * 0.49.0：練習的時候，把那一句的聲音也送回手機存成錄音檔（JJ 12-28 10:08「也要錄音，錄音然後留他錄音檔」）。
     * 只有手機說要（EAR TEACH KEEP）才送，平常聽口令一樣只在記憶體裡過一下就丟掉。
     */
    @Volatile var keep = false
    /** 0.50.0：短句也送給手機上的第二個模型認，要不要做由手機決定。0＝不送，1＝眼鏡也認，2＝眼鏡不認、只送（0.51.0）。 */
    @Volatile var share = 0
    /** 0.51.0：即時看收音。一秒五次報大小聲跟像不像人聲，每一段報為什麼送、為什麼不送。不當口令。 */
    @Volatile var watch = false
    /** 手機說沒回答，要眼鏡自己認第幾段。 */
    @Volatile var self = -1

    /** 0.53.0：怎麼知道有人在講話，見 Cut。手機設定裡選的。 */
    @Volatile var cut = 0
    /** 練習跟即時看收音：小模型優先、小幫手優先兩種同時切，每一段都說是誰切的（by=m／by=h）。 */
    @Volatile var pair = false

    @Volatile private var gen = 0
    @Volatile private var live = false

    // 0.29.0：小模型每次要 2.5 秒才準備好，這段時間說的聽不到（JJ：「上次很久就有了」）。
    // 用完先留著十分鐘，下次馬上就能聽；十分鐘都沒用到才放掉，不一直佔記憶體。留著的時候麥克風是關的。
    private val hold = Any()
    private var kept: OnlineRecognizer? = null
    private var keptAt = 0L

    private fun take(): OnlineRecognizer = synchronized(hold) { val k = kept; kept = null; k } ?: load()

    private fun stash(a: OnlineRecognizer) {
        val at = SystemClock.elapsedRealtime()
        val old = synchronized(hold) { val o = kept; kept = a; keptAt = at; o }
        try { old?.release() } catch (_: Throwable) {}
        Thread {
            try { Thread.sleep(600_000L) } catch (_: Throwable) {}
            val gone = synchronized(hold) { if (kept === a && keptAt == at) { kept = null; a } else null }
            try { gone?.release() } catch (_: Throwable) {}
        }.apply { isDaemon = true; name = "ear-keep" }.start()
    }

    fun start() {
        if (svc.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) { say("EAR ERR no RECORD_AUDIO permission"); return }
        val my = ++gen
        Thread { run(my) }.apply { isDaemon = true; name = "ear" }.start()
    }

    fun stop() { gen++ }

    private var vox: Voice? = null
    private var voxLive: Voice? = null
    private fun vox(): Voice? = vox ?: try { Voice(svc.assets).also { vox = it } } catch (t: Throwable) { say("EAR voice ERR ${t.javaClass.simpleName}"); null }
    private fun voiced(f: List<FloatArray>): Int = try { vox()?.score(f) ?: -1 } catch (_: Throwable) { -1 }

    private fun batt() = try { (svc.getSystemService(Context.BATTERY_SERVICE) as BatteryManager).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) } catch (_: Throwable) { -1 }

    private fun load(): OnlineRecognizer = OnlineRecognizer(
        svc.assets,
        OnlineRecognizerConfig(
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(encoder = "$DIR/encoder.onnx", decoder = "$DIR/decoder.onnx", joiner = "$DIR/joiner.onnx"),
                tokens = "$DIR/tokens.txt", numThreads = 1, provider = "cpu", modelType = "zipformer2"
            ),
            enableEndpoint = false, decodingMethod = "greedy_search"
        )
    )

    private fun run(my: Int) {
        val w0 = SystemClock.elapsedRealtime()
        while (live && SystemClock.elapsedRealtime() - w0 < 3000L) Thread.sleep(50)      // 上一次還在收
        if (live || my != gen) return
        live = true
        var rec: AudioRecord? = null
        var asr: OnlineRecognizer? = null
        val t0 = SystemClock.elapsedRealtime()
        val b0 = batt()
        var tried = 0; var tooLong = 0; var hits = 0; var cpuMs = 0L
        var short = 0; var far = 0; var noisyN = 0L; var ambient = -120.0; var vadN = 0L
        var human = 0; var scored = 0                // 有打人聲分數的幾段、其中幾段像人聲
        var sid = 0; var last: List<FloatArray>? = null; var lastDb = 0
        var frames = 0L; var recAt = 0L
        val pm = svc.getSystemService(Context.POWER_SERVICE) as PowerManager
        fun lens() = if (try { pm.isInteractive } catch (_: Throwable) { true }) "on" else "off"
        // lost＝這段時間少收到幾毫秒的聲音（鏡片暗掉之後眼鏡如果睡著，這個數字會變大）
        fun stat(tag: String) = say("EAR $tag mins=${(SystemClock.elapsedRealtime() - t0) / 60_000} tried=$tried long=$tooLong short=$short far=$far hits=$hits voice=$human/$scored cut=$cut secs=${(SystemClock.elapsedRealtime() - t0) / 1000} vad=${vadN / 10}s noisy=${noisyN / 10}s amb=${ambient.toInt()} ms=$cpuMs batt=$b0>${batt()} lost=${if (recAt == 0L) 0 else SystemClock.elapsedRealtime() - recAt - frames * 100} lens=${lens()}")
        var wake: PowerManager.WakeLock? = null
        try {
            // 0.33.0：先開麥克風、再準備小模型。模型第一次要兩三秒，這段時間說的先留在收音的暫存裡，準備好馬上補認。
            // JJ 12-26 19:35 要的「Hi Rokid」接著「Hey Claude」，兩句靠得很近，以前那兩三秒講的整句會不見。
            val fgs = MicService.up(svc)
            rec = open()
            if (rec == null) { say("EAR ERR microphone did not open"); return }
            recAt = SystemClock.elapsedRealtime()
            // 只送給手機認的時候，眼鏡這邊不用準備模型
            if (share != 2 || (teach && !watch)) asr = take()
            val loadMs = SystemClock.elapsedRealtime() - t0
            if (my != gen) return
            // 鏡片暗掉之後也要繼續聽：不讓眼鏡睡著（鏡片照樣會暗，只是處理器醒著）
            wake = try { pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "glasshelper:ear").apply { setReferenceCounted(false); acquire(LIMIT_MS + 60_000L) } } catch (_: Throwable) { null }
            say("EAR on load=${loadMs}ms fgs=$fgs batt=$b0 awake=${wake != null}")
            var lensWas = lens(); var lensAt = 0L
            // 0.35.2（JJ 12-26 20:37 問的：「眼鏡的麥克風是不是也讓給 Rokid 了？」）：系統有沒有把我們這邊的收音消成沒聲音，直接問系統，有變就說一聲
            var hush: Boolean? = null
            var topDb = -120.0; var topAt = t0

            fun eng(): OnlineRecognizer = asr ?: take().also { asr = it }
            fun score(f: List<FloatArray>): Int { val v = voiced(f); if (v >= 0) { scored++; if (v >= 50) human++ }; return v }
            fun report(heard: String, ms: Long, db: Int, at: Long) {
                val l = lens()
                if (EarWords.hit(heard)) { hits++; say("EAR hit ms=$ms lens=$l db=$db [$heard]") }
                else if (EarWords.rec(heard)) { hits++; say("EAR rec ms=$ms lens=$l db=$db [$heard]") }
                else if (EarWords.cmd(heard) != null) { hits++; say("EAR cmd ${EarWords.cmd(heard)} ms=$ms lens=$l db=$db" + (if (EarWords.cmd(heard) == "msg") "" else " [$heard]")) }
                else if (EarWords.near(heard)) say("EAR near lens=$l db=$db [$heard]")
                // 別的話：內容不送，只說有一段、多長、多大聲、第幾秒，才分得出是沒聽到還是沒認出來
                // 0.36.0：只在前半分鐘說，不然靜音的時候整晚都在寫，把前面的紀錄洗掉（12-26 晚上就是這樣）
                else if (at - t0 < 31_000L) say("EAR other at=${(at - t0) / 1000}s tokens=${if (heard.isBlank()) 0 else heard.trim().split(' ').size} db=$db")
            }
            fun stream(): Voice? = voxLive ?: try { Voice(svc.assets).also { voxLive = it } } catch (_: Throwable) { null }
            val lv = if (watch) stream() else null
            lv?.reset()
            var lvTop = 0
            var noisy = false
            val hist = ArrayDeque<Double>()
            val buf = ShortArray(FRAME)
            var have = 0
            var floor = -70.0                       // 四周平常多大聲，慢慢跟著變
            var one = Cut(cut)                      // 平常用的那一種
            val m = Cut(1); val h = Cut(2)          // 兩種一起比的時候用
            val lead = ArrayDeque<FloatArray>()     // 小模型剛開的時候，先補前面 0.3 秒給它聽
            var hang = 0
            var lastData = SystemClock.elapsedRealtime()
            var statAt = t0 + STAT_MS
            while (my == gen) {
                val now = SystemClock.elapsedRealtime()
                if (now - t0 > LIMIT_MS) { say("EAR limit (1 hour), microphone off"); break }
                if (now > statAt) { statAt = now + STAT_MS; stat("stat") }
                val q = self
                if (q >= 0) {
                    self = -1
                    val l = last
                    if (q == sid && l != null) { val c1 = SystemClock.elapsedRealtime(); val h = decode(eng(), l); cpuMs += SystemClock.elapsedRealtime() - c1; report(h, SystemClock.elapsedRealtime() - c1, lastDb, c1) }
                    last = null
                }
                val k = rec.read(buf, have, FRAME - have, AudioRecord.READ_NON_BLOCKING)
                if (k < 0) { say("EAR ERR read $k"); break }
                if (k == 0) { if (now - lastData > 5000L) { say("EAR ERR no sound data for 5s"); break }; Thread.sleep(40); continue }
                lastData = now
                have += k
                if (have < FRAME) continue
                have = 0
                frames++
                if (now - lensAt > 1000L) {
                    lensAt = now; val l = lens(); if (l != lensWas) { lensWas = l; say("EAR lens $l") }
                    val q = try { rec.activeRecordingConfiguration?.isClientSilenced } catch (_: Throwable) { null }
                    if (q != hush) { hush = q; say("EAR mic at=${(now - t0) / 1000}s silenced=${q ?: "?"} others=${others()}") }
                    // 前半分鐘每五秒報一次最大聲多大：一直是 -120 就是完全沒聲音
                    if (now - t0 < 31_000L && now - topAt > 5_000L) { say("EAR level at=${(now - t0) / 1000}s top=${topDb.toInt()} floor=${floor.toInt()}"); topAt = now; topDb = -120.0 }
                }
                val f = FloatArray(FRAME); var sum = 0.0
                for (i in 0 until FRAME) { val v = buf[i] / 32768f; f[i] = v; sum += v * v }
                val db = 20 * log10(max(1e-6, sqrt(sum / FRAME)))
                topDb = max(topDb, db)
                floor = if (db < floor) floor * 0.7 + db * 0.3 else min(floor + 0.15, db)
                val gate = max(-58.0, floor + 12)
                hist.addLast(db); if (hist.size > 50) hist.removeFirst()
                ambient = if (hist.size == 50) hist.min() else -120.0
                val lull = hist.takeLast(20).min()
                if (one.mode != cut && !one.talking) one = Cut(cut)
                val auto = one.mode == 0 && !pair
                if (auto && !noisy && ambient > NOISY_ON && stream() != null) { noisy = true; hang = 0; say("EAR noisy on at=${(now - t0) / 1000}s amb=${ambient.toInt()}") }
                else if (noisy && (!auto || (lull < NOISY_OFF && !one.talking))) { noisy = false; say("EAR noisy off at=${(now - t0) / 1000}s amb=${lull.toInt()}") }
                if (noisy) noisyN++
                // 小模型什麼時候開：即時看收音一直開；小模型優先（或四周很吵），過了最低那條線才開
                var sv = 0
                if (lv != null || noisy || one.mode == 1 || pair) try {
                    if (lv != null) { sv = lv.feed(f); vadN++ }
                    else {
                        if (db > LOW_DB) { if (hang == 0) stream()?.let { v -> v.reset(); for (p in lead) v.feed(p); vadN += lead.size }; hang = HANG }
                        if (hang > 0) { hang--; sv = stream()?.feed(f) ?: 0; vadN++ }
                    }
                } catch (_: Throwable) {}
                lead.addLast(f); while (lead.size > 3) lead.removeFirst()
                if (lv != null) {
                    lvTop = max(lvTop, sv)
                    if (frames % 2 == 0L) { say("EAR teach live db=${db.toInt()} gate=${gate.toInt()} talk=${if (if (pair) m.talking || h.talking else one.talking) 1 else 0} v=$lvTop noisy=${if (ambient > NOISY_ON) 1 else 0}"); lvTop = 0 }
                }
                if (pair) {
                    // 兩種同時切同一句：各自切到就各自送，手機那邊配成一對來比
                    for (c in arrayOf(m, h)) {
                        val g = c.feed(f, db, gate, sv, false) ?: continue
                        val by = if (c === m) "m" else "h"
                        val len = g.f.size - QUIET
                        if (g.kind == "ok") {
                            val v = score(g.f); tried++
                            val heard = if (share == 2 && watch) null else decode(eng(), g.f)
                            say("PCM " + pack(g.f))
                            val got = if (heard == null) "~ []" else "${if (EarWords.hit(heard)) "hey" else if (EarWords.rec(heard)) "rec" else EarWords.cmd(heard) ?: "-"} [$heard]"
                            if (watch) say("EAR teach seg ok db=${g.peak.toInt()} len=$len v=$v as=$got by=$by")
                            else say("EAR teach db=${g.peak.toInt()} floor=${max(floor, ambient).toInt()} as=$got v=$v by=$by")
                        } else if (watch) say("EAR teach seg ${g.kind} db=${g.peak.toInt()} len=$len" + (if (g.kind == "long") " v=${score(g.f.take(26))}" else "") + " by=$by")
                        else if (g.kind == "long") say("EAR teach long db=${g.peak.toInt()} by=$by")
                    }
                    continue
                }
                val g = one.feed(f, db, gate, sv, noisy) ?: continue
                val cur = g.f; val peak = g.peak; val loudN = g.loud
                // 丟掉的也記一筆多大聲、像不像人聲（不記內容），之後他說「喊了沒反應」才查得到
                if ((g.kind == "far" || g.kind == "short") && !teach && far + short < 40) say("EAR drop ${g.kind} at=${(now - t0) / 1000}s db=${peak.toInt()} len=${cur.size - QUIET} floor=${floor.toInt()}")
                if (g.kind == "far") { far++; if (teach && watch) say("EAR teach seg far db=${peak.toInt()} len=${cur.size - QUIET}"); continue }
                if (g.kind == "long") {
                    tooLong++
                    if (teach && watch) { say("EAR teach seg long db=${peak.toInt()} v=${score(cur.take(26))}"); continue }
                    if (teach) { say("EAR teach long db=${peak.toInt()}"); continue }
                    if (share == 2) {
                        if (loudN >= MIN_LOUD) { last = null; sid++; val top = cur.take(26); say("EAR2 long db=${peak.toInt()} lens=$lensWas,v=${score(top)} id=$sid ${pack(top)} []") }
                        continue
                    }
                    // 0.41.0：「傳訊息給誰，說什麼」整句常常超過 4.5 秒。太長的只聽開頭 2.6 秒，只認這一種
                    if (loudN >= MIN_LOUD && EarWords.cmd(decode(eng(), cur.take(26))) == "msg") { hits++; say("EAR cmd msg long lens=$lensWas db=${peak.toInt()}") }
                    continue
                }
                if (g.kind == "short") { short++; if (teach && watch) say("EAR teach seg short db=${peak.toInt()} len=${cur.size - QUIET}"); continue }
                val c0 = SystemClock.elapsedRealtime()
                val v = if (teach || share != 0) score(cur) else -1
                if (share == 2 && (watch || !teach)) {
                    tried++
                    if (teach) { say("PCM " + pack(cur)); say("EAR teach seg ok db=${peak.toInt()} len=${cur.size - QUIET} v=$v as=~ []") }
                    else { last = cur; lastDb = peak.toInt(); sid++; say("EAR2 ~ db=${peak.toInt()} lens=$lensWas,v=$v id=$sid ${pack(cur)} []") }
                    cpuMs += SystemClock.elapsedRealtime() - c0
                    continue
                }
                val heard = decode(eng(), cur)
                if (teach && (keep || watch)) say("PCM " + pack(cur))
                val snd = if (share == 1 && !teach) pack(cur) else null
                val len = cur.size - QUIET
                cpuMs += SystemClock.elapsedRealtime() - c0
                tried++
                if (teach && watch) { say("EAR teach seg ok db=${peak.toInt()} len=$len v=$v as=${if (EarWords.hit(heard)) "hey" else if (EarWords.rec(heard)) "rec" else EarWords.cmd(heard) ?: "-"} [$heard]"); continue }
                if (teach) { say("EAR teach db=${peak.toInt()} floor=${floor.toInt()} as=${if (EarWords.hit(heard)) "hey" else if (EarWords.rec(heard)) "rec" else EarWords.cmd(heard) ?: "-"} [$heard] v=$v"); continue }
                if (snd != null) {
                    val c = if (EarWords.hit(heard)) "hey" else if (EarWords.rec(heard)) "rec" else EarWords.cmd(heard) ?: "-"
                    if (c != "-") hits++
                    val show = c != "msg" && (c != "-" || EarWords.near(heard))
                    say("EAR2 $c db=${peak.toInt()} lens=$lensWas,v=$v ms=${SystemClock.elapsedRealtime() - c0} $snd ${if (show) "[$heard]" else "[]"}")
                    continue
                }
                report(heard, SystemClock.elapsedRealtime() - c0, peak.toInt(), c0)
            }
        } catch (t: Throwable) {
            say("EAR ERR ${t.javaClass.simpleName} ${(t.message ?: "").take(80)}")
        } finally {
            try { rec?.stop() } catch (_: Throwable) {}
            try { rec?.release() } catch (_: Throwable) {}
            MicService.down(svc)
            try { wake?.release() } catch (_: Throwable) {}
            asr?.let { stash(it) }
            live = false
            stat("off")
        }
    }

    /** 眼鏡上現在誰在收音：只看用途的代號跟有沒有被消音，看不到內容。 */
    private fun others(): String = try {
        (svc.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager).activeRecordingConfigurations
            .joinToString(",") { "src" + it.clientAudioSource + (if (it.isClientSilenced) "(off)" else "") }.ifEmpty { "none" }
    } catch (_: Throwable) { "?" }

    private fun decode(asr: OnlineRecognizer, frames: List<FloatArray>): String {
        val s = asr.createStream()
        try {
            var top = -120.0
            for (f in frames) { var e = 0.0; for (v in f) e += v * v; top = max(top, 20 * log10(max(1e-6, sqrt(e / f.size)))) }
            val k = Math.pow(10.0, min(MAX_GAIN_DB, max(0.0, WANT_DB - top)) / 20).toFloat()
            for (f in frames) s.acceptWaveform(if (k == 1f) f else FloatArray(f.size) { f[it] * k }, RATE)
            s.acceptWaveform(FloatArray(RATE * 6 / 10), RATE)
            s.inputFinished()
            while (asr.isReady(s)) asr.decode(s)
            return asr.getResult(s).tokens.joinToString(" ")
        } finally {
            s.release()
        }
    }

    /** 一句話的聲音：16 位元、16k、單聲道，用 base64 裝成一行。 */
    private fun pack(frames: List<FloatArray>): String {
        val b = java.nio.ByteBuffer.allocate(frames.sumOf { it.size } * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        for (f in frames) for (v in f) b.putShort((v * 32768f).toInt().coerceIn(-32768, 32767).toShort())
        return android.util.Base64.encodeToString(b.array(), android.util.Base64.NO_WRAP)
    }

    private fun open(): AudioRecord? = try {
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        // 12-26 11:24 量到：Claude 的語音還連著的時候，「語音辨識用」的來源完全沒聲音，「一般麥克風」有
        @Suppress("MissingPermission")
        val r = AudioRecord(MediaRecorder.AudioSource.MIC, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(min, RATE * 2 * 8))
        if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); null } else { r.startRecording(); if (r.recordingState == AudioRecord.RECORDSTATE_RECORDING) r else { r.release(); null } }
    } catch (t: Throwable) { say("EAR ERR open ${t.javaClass.simpleName}"); null }
}

/** 收音的那段時間要以「前景服務（麥克風）」的身分跑，鏡片暗掉的時候眼鏡才不會把麥克風收走。只在退到 Rokid 那邊、等「回 Claude」的時候開著。 */
class MicService : Service() {

    companion object {
        @Volatile private var state = "?"

        /** 回傳 ok 或為什麼開不起來。開不起來也照樣試著收音，靠無障礙服務的身分。 */
        fun up(c: Context): String {
            state = "?"
            try { c.startForegroundService(Intent(c, MicService::class.java)) } catch (t: Throwable) { return t.javaClass.simpleName }
            for (i in 0 until 20) { if (state != "?") break; Thread.sleep(50) }
            return state
        }

        fun down(c: Context) {
            try { c.stopService(Intent(c, MicService::class.java)) } catch (_: Throwable) {}
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        state = try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(NotificationChannel("mic", "聽一句話", NotificationManager.IMPORTANCE_MIN))
            val note = Notification.Builder(this, "mic")
                .setContentTitle("設定小幫手：在聽「Hey Claude」")
                .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
                .build()
            startForeground(9, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            "ok"
        } catch (t: Throwable) {
            stopSelf()
            t.javaClass.simpleName
        }
        return START_NOT_STICKY
    }
}
