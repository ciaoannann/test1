package com.jj.glasstalk

import android.content.Context

/**
 * 12-27 17:20 JJ：「沒看到訊息」。訊息從手機到鏡片要過好幾關，這裡一次看完，看卡在哪一關。只看、不改。
 * 不看任何訊息的內容、也不看是誰傳的：只有 App 的名字、時間、開關。眼鏡那邊的紀錄裡夾著標題的那幾行，一律不拿。
 */
object MsgLook {
    private const val ID = "1227m1"
    private const val HI = "com.rokid.sprite.global.aiapp"
    private const val APPS = "com.facebook.orca|jp.naver.line.android|com.linecorp.lineoa"

    private fun root(cmd: String): String {
        for (w in listOf(listOf("su", "-mm", "-c"), listOf("su", "-c"))) try {
            val p = ProcessBuilder(w + cmd).redirectErrorStream(true).start()
            val o = p.inputStream.bufferedReader().readText().trim()
            p.waitFor()
            if (o.isNotEmpty()) return o
        } catch (_: Throwable) {}
        return ""
    }

    private fun put(name: String, out: String, max: Int = 14) {
        val l = out.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (l.isEmpty()) DiagLog.add("查訊息", "$name：（沒有）")
        l.takeLast(max).forEach { DiagLog.add("查訊息", "$name：" + it.take(190)) }
    }

    /** 訊息框跳出來的時候叫一次：眼鏡自己的紀錄裡寫了這次要放多久，跟上次不一樣才告訴小幫手。只拿那個數字。 */
    fun time(ctx: Context) {
        Thread {
            try {
                val o = Temple.look(ctx, listOf("logcat -d -v time -t 3000 | grep -o -E 'mMsgShowingTimeout:[0-9]+' | tail -1"))?.firstOrNull() ?: return@Thread
                val ms = o.substringAfter(':', "").trim().toLongOrNull() ?: return@Thread
                if (ms !in 1_000L..28_000L || ms == Prefs.boxMs) return@Thread
                Prefs.boxMs = ms
                HelperLink.boxTime(ms)
                DiagLog.add("訊息框", "Rokid 的訊息框一次放 ${ms / 1000} 秒，照這個算")
            } catch (_: Throwable) {}
        }.start()
    }

    fun once(ctx: Context) {
        if (Prefs.msgLook == ID) return
        Thread { try { Thread.sleep(20_000L); run(ctx); Prefs.msgLook = ID } catch (_: Throwable) {} }.start()
    }

    fun run(ctx: Context) {
        try {
            put("手機 誰可以看通知", root("settings get secure enabled_notification_listeners | tr ':' '\\n' | cut -d/ -f1"))
            put("手機 真的接上的", root("dumpsys notification | grep -A 40 -i 'Live notification listeners' | grep -i -E 'Live|rokid|glasstalk' | cut -c1-150"))
            put("手機 Hi Rokid", root("pidof $HI; dumpsys package $HI | grep -m1 versionName; dumpsys deviceidle whitelist | grep -i rokid"))
            put("手機 這幾個 App 的通知開關", root("dumpsys notification | grep -o -E 'AppSettings: ($APPS) \\([0-9]+\\)( importance=[A-Z]+)?' | sort -u"))
            put("手機 現在掛著的通知", root("dumpsys notification | grep -o -E 'NotificationRecord\\([^ ]+ pkg=[^ ]+' | sed 's/.*pkg=//' | sort | uniq -c"), 30)
            put("手機 最近跳過的", root("dumpsys usagestats | grep -E 'NOTIFICATION_INTERRUPTION' | grep -E '$APPS|glasstalk' | sed -E 's/.*time=\"([^\"]*)\".*package=([^ ]+).*/\\1 \\2/' | tail -14"))
            put("手機 Hi Rokid 送過幾次", root("logcat -d -v time | grep -E 'Ntf_SendNewMsg' | cut -c1-18 | tail -10; echo 共 \$(logcat -d | grep -c 'Ntf_SendNewMsg') 行"))
            put("手機 Hi Rokid 的開關", root("cat /data/user/0/$HI/shared_prefs/*.xml 2>/dev/null | grep -o -i -E '<(boolean|int) name=\"[^\"]*(notif|notice|ntf|msg|message)[^\"]*\" value=\"[^\"]*\"' | sort -u; ls /data/user/0/$HI/files | tr '\\n' ' '"), 40)
            val r = Temple.look(ctx, listOf(
                "getprop vendor.rkd.glasses.is_take_on; logcat -d -v time -b main | head -2 | tail -1 | cut -c1-18",
                "logcat -d -v time | grep -E 'showMobileMsg (is[A-Z][A-Za-z]+|type|msgDisplayMode):' | sed -E 's/^(.{14}).*(showMobileMsg [A-Za-z]+:[A-Za-z_0-9]*).*/\\1 \\2/' | tail -48",
                "logcat -d -v time | grep -E 'headUpMessageShow   scene' | sed -E 's/^(.{14}).*(scene: [a-z]+).*/\\1 \\2/' | tail -6",
                "logcat -d -v time | grep -o -E '^.{14}|CALL_STATE_[A-Z]+' | grep -B1 CALL_STATE | grep -v '^--' | paste - - | tail -16",
                "dumpsys window windows | grep -o -E 'MobileMsgDialog2?' | sort | uniq -c"
            ))
            if (r == null) { DiagLog.add("查訊息", "連不進眼鏡，這次只看了手機"); return }
            val names = listOf("眼鏡 戴著嗎、紀錄從幾點開始", "眼鏡 收到訊息時的判斷", "眼鏡 抬頭顯示", "眼鏡 以為在講電話", "眼鏡 訊息框")
            r.forEachIndexed { i, s -> put(names[i], s, 48) }
            DiagLog.add("查訊息", "看完了")
        } catch (t: Throwable) { DiagLog.add("查訊息", "中斷：${t.javaClass.simpleName}") }
    }
}
