package com.jj.glasstalk

import android.content.Context

/**
 * 12-27 16:51 JJ：「你去查吧，沒查過還講。」探測為什麼有時候連不到眼鏡：只看、不改，更新後跑一次就好。
 * 看三件事：手機上裝的探測是哪一版；探測跟 GlassTalk 用的是不是同一把配對鑰匙（只寫一樣或不一樣，不寫內容）；
 * 眼鏡那邊有沒有收到它的連線、為什麼不收（adbd 的紀錄，拿掉指令內容）。
 */
object ProbeLook {
    private const val ID = "1227p1"

    private fun root(cmd: String): String {
        for (w in listOf(listOf("su", "-mm", "-c"), listOf("su", "-c"))) try {
            val p = ProcessBuilder(w + cmd).redirectErrorStream(true).start()
            val o = p.inputStream.bufferedReader().readText().trim()
            p.waitFor()
            if (o.isNotEmpty() && !o.contains("No such file")) return o
        } catch (_: Throwable) {}
        return ""
    }

    fun once(ctx: Context) {
        if (Prefs.probeLook == ID) return
        Thread {
            try {
                Thread.sleep(25_000L)
                fun put(t: String) = DiagLog.add("查探測", t)
                val v = root("dumpsys package com.jj.rokidprobe | grep -E 'versionName|versionCode|firstInstallTime|lastUpdateTime|signatures='")
                v.lines().take(8).forEach { put("手機上的探測：" + it.trim().take(160)) }
                val a = root("sha256sum /data/user/0/com.jj.rokidprobe/files/wadb.key").substringBefore(' ')
                val b = root("sha256sum /data/user/0/com.jj.glasstalk/files/wadb.key").substringBefore(' ')
                put("兩邊的配對鑰匙：" + if (a.length != 64 || b.length != 64) "看不到（${a.length}、${b.length}）" else if (a == b) "同一把" else "不是同一把")
                val r = Temple.look(ctx, listOf(
                    "logcat -d -v time -b main,system,crash -s adbd:V | grep -v -E 'daemon_service_to_fd' | cut -c1-170 | tail -70",
                    "logcat -d -v time -b main,system,crash -s adbd:V | grep -c .; logcat -d -v time -b main | head -2 | cut -c1-60",
                    "dumpsys adb 2>/dev/null | grep -v -i -E 'key|fingerprint|=.*[A-Za-z0-9+/]{40}' | head -30 | cut -c1-160"
                ))
                if (r == null) { put("連不進眼鏡，這次沒看到"); return@Thread }
                val names = listOf("眼鏡 adbd", "紀錄有多長", "無線偵錯")
                r.forEachIndexed { i, s -> s.lines().filter { it.isNotBlank() }.forEach { put(names[i] + "：" + it.trim().take(180)) } }
                Prefs.probeLook = ID
                put("看完了")
            } catch (t: Throwable) { DiagLog.add("查探測", "中斷：${t.javaClass.simpleName}") }
        }.start()
    }
}
