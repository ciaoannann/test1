package com.jj.glasstalk

import android.content.Context

/**
 * 錄鏡片（12-27 16:28 JJ：「為什麼現在錄鏡片的功能不能用？」）。
 * 以前是「Rokid 探測」在做，今天它連不進眼鏡（眼鏡那邊沒有紀錄），這裡用 GlassTalk 自己跟眼鏡的連線做同一件事：
 * 請眼鏡自己的錄影服務錄鏡片畫面，停的時候把影片拿回手機相簿 Movies/GlassTalk。影片只存在他的手機，不送到別的地方。
 * 眼鏡自己的規矩：檔案不到 300 KB 會被它丟掉，所以太短、或鏡片都是暗的就錄不到。
 */
object LensRec {
    private const val OUT = "/sdcard/Movies/ScreenRecord/gt-rec.mp4"
    private const val MAX_MS = 300_000
    private const val RLOG = "/sdcard/Android/data/com.jj.glasshelper/files/rec.log"
    @Volatile private var busy = false

    /** 正在錄的話是開始的時間，沒在錄是 0。 */
    @Volatile var since = 0L
        private set(v) { field = v; Prefs.recSince = v }
    var onChange: (() -> Unit)? = null
    /** 給手機畫面跳字用。 */
    var say: (String) -> Unit = {}

    private val clock = android.os.Handler(android.os.Looper.getMainLooper())

    /** GlassTalk 重開過（更新、被系統關掉）也要記得還在錄。 */
    fun resume(ctx: Context) {
        val s = Prefs.recSince
        if (s == 0L || since != 0L) return
        val age = System.currentTimeMillis() - s
        if (age !in 0..3_600_000L) { Prefs.recSince = 0L; return }
        since = s
        later(ctx, s)
    }

    /** 五分鐘到了眼鏡會自己停，這裡接著把影片拿回來。 */
    private fun later(ctx: Context, s: Long) {
        clock.postDelayed({ if (since == s) stop(ctx) }, (s + MAX_MS + 3_000L - System.currentTimeMillis()).coerceAtLeast(3_000L))
    }

    /** 手機鎖著看不到字，用震動講：開始一下、影片拿到了兩下、沒成功長長一下。 */
    private fun buzz(ctx: Context, vararg t: Long) {
        try {
            val v = ctx.getSystemService(android.os.Vibrator::class.java) ?: return
            @Suppress("DEPRECATION")
            v.vibrate(android.os.VibrationEffect.createWaveform(t, -1), android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_ALARM).build())
        } catch (_: Throwable) {}
    }

    private fun one(ctx: Context, c: String): String? = Temple.look(ctx, listOf(c))?.firstOrNull()

    fun start(ctx: Context) {
        if (busy) return
        if (since != 0L && System.currentTimeMillis() - since < MAX_MS) { say("已經在錄了"); return }
        busy = true
        Thread {
            try {
                val o = one(ctx, "am start-foreground-service -n com.jj.glasshelper/.RecService --ei ms $MAX_MS --es out $OUT 2>&1; sleep 2; tail -3 $RLOG 2>&1")
                val ok = o != null && o.contains("result=1")
                since = if (ok) System.currentTimeMillis() else 0L
                DiagLog.add("錄鏡片", if (o == null) "連不進眼鏡，沒有開始" else if (ok) "開始錄了，最長五分鐘" else "眼鏡沒有開始錄：" + o.replace('\n', ' ').take(300))
                if (ok) { later(ctx, since); buzz(ctx, 0, 250) } else buzz(ctx, 0, 900)
                say(if (ok) "開始錄鏡片了" else if (o == null) "連不進眼鏡，沒有錄" else "眼鏡沒有開始錄")
            } finally { busy = false; onChange?.invoke() }
        }.start()
    }

    fun stop(ctx: Context) {
        if (busy) return
        busy = true
        Thread {
            try {
                val secs = if (since == 0L) 0L else (System.currentTimeMillis() - since) / 1000
                val a = one(ctx, "am start-foreground-service -n com.jj.glasshelper/.RecService --ez stop true 2>&1")
                if (a == null) { DiagLog.add("錄鏡片", "連不進眼鏡，停不了"); buzz(ctx, 0, 900); say("連不進眼鏡，還沒停"); return@Thread }
                since = 0L
                say("停了，正在把影片拿回來")
                Thread.sleep(7_000L)
                val r = one(ctx, "tail -4 $RLOG 2>&1; ls -l $OUT 2>&1") ?: ""
                if (r.contains("less than 300 KB")) {
                    DiagLog.add("錄鏡片", "錄了 $secs 秒，檔案太小，眼鏡自己丟掉了")
                    buzz(ctx, 0, 900)
                    say("沒有影片：太短，或鏡片是暗的，眼鏡把它丟掉了"); return@Thread
                }
                Prefs.recWant = true
                bring(ctx, "錄了 $secs 秒")
            } catch (t: Throwable) {
                DiagLog.add("錄鏡片", "中斷：${t.javaClass.simpleName} ${(t.message ?: "").take(80)}")
                say("錄鏡片中斷了")
            } finally { busy = false; onChange?.invoke() }
        }.start()
    }

    /**
     * 把眼鏡裡的影片拿回相簿。先放在自己的暫存，整段拿齊了才進相簿。
     * 0.99.76：12-30 17:22:01 錄了 91 秒，只拿到 32 KB 就斷，以前就放棄了。現在斷了等一下再拿，最多五次；還是不行，影片留在眼鏡裡，下次再拿。
     */
    private fun bring(ctx: Context, what: String) {
        val tmp = java.io.File(ctx.cacheDir, "gt-rec.mp4")
        var n = -1L
        for (k in 1..5) {
            n = try { tmp.outputStream().use { Temple.fetch(ctx, OUT, it) } } catch (_: Throwable) { -1L }
            if (n > 100_000L) break
            DiagLog.add("錄鏡片", "$what，第 $k 次拿影片斷了（$n）")
            if (k < 5) Thread.sleep(3_000L * k)
        }
        if (n <= 100_000L) {
            tmp.delete()
            DiagLog.add("錄鏡片", "$what，影片還在眼鏡裡，拿不回來")
            buzz(ctx, 0, 900)
            say("影片還在眼鏡裡，等一下說「停止錄鏡片」再拿一次")
            return
        }
        val name = "鏡片-" + java.text.SimpleDateFormat("MMdd-HHmmss", java.util.Locale.US).format(java.util.Date()) + ".mp4"
        val v = android.content.ContentValues().apply {
            put(android.provider.MediaStore.Video.Media.DISPLAY_NAME, name)
            put(android.provider.MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(android.provider.MediaStore.Video.Media.RELATIVE_PATH, "Movies/GlassTalk")
            put(android.provider.MediaStore.Video.Media.IS_PENDING, 1)
        }
        val cr = ctx.contentResolver
        val uri = cr.insert(android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v)
        val put = if (uri == null) -1L else cr.openOutputStream(uri)?.use { o -> tmp.inputStream().use { it.copyTo(o) } } ?: -1L
        tmp.delete()
        if (uri != null && put == n) {
            cr.update(uri, android.content.ContentValues().apply { put(android.provider.MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            Prefs.recWant = false
            DiagLog.add("錄鏡片", "$what，拿回來了：${n / 1024} KB")
            buzz(ctx, 0, 200, 200, 200)
            say("錄好了，在相簿的 GlassTalk 裡")
        } else {
            if (uri != null) cr.delete(uri, null, null)
            DiagLog.add("錄鏡片", "$what，拿到了可是放不進相簿（$put）")
            buzz(ctx, 0, 900)
            say("影片放不進相簿，我從紀錄看原因")
        }
    }

    /** 眼鏡裡有一段三小時內錄的、還沒拿回來的影片就去拿。沒有就什麼都不做。 */
    fun pick(ctx: Context) {
        if (busy || since != 0L || !Prefs.recWant) return
        busy = true
        Thread {
            try {
                val r = one(ctx, "echo \$(date +%s) \$(stat -c '%Y %s' $OUT 2>/dev/null)")?.trim()?.split(" ").orEmpty()
                val now = r.getOrNull(0)?.toLongOrNull(); val at = r.getOrNull(1)?.toLongOrNull(); val size = r.getOrNull(2)?.toLongOrNull()
                if (now == null) { DiagLog.add("錄鏡片", "連不進眼鏡，還不能拿上次的影片"); return@Thread }
                if (at == null || size == null || size < 100_000L || now - at > 10_800L) { Prefs.recWant = false; DiagLog.add("錄鏡片", "眼鏡裡沒有要拿的影片"); return@Thread }
                bring(ctx, "${(now - at) / 60} 分鐘前錄的那段（${size / 1024} KB）")
            } catch (t: Throwable) { DiagLog.add("錄鏡片", "拿上次的影片中斷：${t.javaClass.simpleName}")
            } finally { busy = false; onChange?.invoke() }
        }.start()
    }
}
