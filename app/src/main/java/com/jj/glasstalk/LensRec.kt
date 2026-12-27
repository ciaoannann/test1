package com.jj.glasstalk

import android.content.Context

/**
 * 0.92.2（12-27 16:28 JJ：「為什麼現在錄鏡片的功能不能用？」16:30「你那個資料是對的，已經是填這樣子了」）。
 * 先前錄鏡片是「Rokid 探測」在做，它的畫面我看不到。這裡自己試錄一次（照探測同一套做法：請眼鏡自己的錄影服務錄），
 * 把眼鏡那邊的紀錄拿回來看卡在哪。只試一次；影片留在眼鏡上不拿回來，內容不看。
 */
object LensRec {
    private const val TRY_ID = "1227r1"
    private const val OUT = "/sdcard/Movies/ScreenRecord/gt-try.mp4"
    private const val RLOG = "/sdcard/Android/data/com.jj.glasshelper/files/rec.log"
    @Volatile private var busy = false

    fun tryOnce(ctx: Context) {
        if (busy || Prefs.recTry == TRY_ID) return
        busy = true
        Thread {
            try {
                Thread.sleep(20_000L)
                if (!HelperLink.connected) { DiagLog.add("錄鏡片", "小幫手沒連著，這次不試"); return@Thread }
                Prefs.recTry = TRY_ID
                fun run(name: String, vararg c: String) {
                    val o = Temple.look(ctx, c.toList())
                    if (o == null) { DiagLog.add("錄鏡片", "$name：連不進眼鏡"); return }
                    var used = 0
                    for (x in o) for (line in x.lines()) {
                        if (line.isBlank()) continue
                        used += line.length
                        if (used > 5_000) return
                        DiagLog.add("錄鏡片", "$name：${line.trim().take(260)}")
                    }
                }
                run("上次探測留下的", "cat $RLOG 2>&1 | tail -30", "ls -l /sdcard/Movies/ScreenRecord/ 2>&1 | tail -8", "cat /data/local/tmp/gt-rr.log 2>&1 | tail -5")
                run("眼鏡的狀況", "dumpsys package com.rokid.os.sprite.record | grep -e versionName -e lastUpdateTime -e enabled= | head -5", "df -h /sdcard | tail -1", "pidof com.rokid.os.sprite.record; dumpsys activity services com.rokid.os.sprite.record | grep -e ServiceRecord -e isForeground | head -6")
                DiagLog.add("錄鏡片", "試錄開始")
                run("開始", "logcat -c; am start-foreground-service -n com.jj.glasshelper/.RecService --ei ms 60000 --es out $OUT 2>&1")
                for (i in 25 downTo 1) { GlassesLink.showNotice(GlassesLink.Notice("", "試錄鏡片 " + "■".repeat(i % 12 + 1), "還有 $i 秒，不用做什麼"), 3_000L); Thread.sleep(1_000L) }
                GlassesLink.showNotice(null)
                run("停止", "am start-foreground-service -n com.jj.glasshelper/.RecService --ez stop true 2>&1")
                Thread.sleep(8_000L)
                run("小幫手的紀錄", "cat $RLOG 2>&1 | tail -40")
                run("檔案", "ls -l $OUT 2>&1; ls -l /sdcard/Movies/ScreenRecord/ 2>&1 | tail -6")
                run("錄影服務的紀錄", "logcat -d 2>/dev/null | grep -i -E 'RecordService|ScreenRecord|RecordingService|sprite.record|glasshelper|MediaProjection|MediaCodec' | grep -v -i 'audio' | tail -45 | cut -c1-240")
                DiagLog.add("錄鏡片", "試完了")
            } catch (t: Throwable) {
                DiagLog.add("錄鏡片", "中斷：${t.javaClass.simpleName}")
            } finally { busy = false }
        }.start()
    }
}
