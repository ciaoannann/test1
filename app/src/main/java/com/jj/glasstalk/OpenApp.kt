package com.jj.glasstalk

import java.util.concurrent.TimeUnit

/**
 * 0.88.5（12-27 14:10，JJ：「就像你叫 Claude 一樣，直接叫出來就可以了，那你就叫個 Messenger 我看一下」
 * 「小米有雙開，那是叫主要的那個，不是雙開的那一個」）。
 *
 * 只會打開寫死在這裡的 App，不收外面來的名字。只是打開，不讀裡面的字、不按裡面的東西。
 * 雙開的那一份住在另一個使用者（999）底下，主要的是使用者 0，所以指名使用者 0。
 * 用一般的叫法，小米會先跳一個「要用哪一個」出來；用系統的身分叫就不會。
 */
object OpenApp {
    private const val MESSENGER = "com.facebook.orca"

    fun messenger(done: (Boolean) -> Unit = {}) {
        Thread {
            val cmd = "c=\$(cmd package resolve-activity --user 0 --brief -c android.intent.category.LAUNCHER $MESSENGER | tail -1); " +
                "case \"\$c\" in $MESSENGER/*) am start --user 0 -f 0x10200000 -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n \"\$c\" 2>&1;; *) echo \"NO \$c\";; esac; " +
                "sleep 2; dumpsys activity activities | grep -m 1 -E 'topResumedActivity|mResumedActivity|ResumedActivity'"
            val out = try {
                val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
                val sb = StringBuffer()
                val t = Thread { try { sb.append(p.inputStream.bufferedReader().readText()) } catch (_: Throwable) {} }
                t.start()
                if (!p.waitFor(12, TimeUnit.SECONDS)) p.destroyForcibly()
                t.join(800)
                sb.toString().trim()
            } catch (e: Throwable) { "問不到：${e.javaClass.simpleName}" }
            val top = out.lines().lastOrNull { it.contains("Resumed") }?.trim() ?: ""
            val ok = top.contains(" u0 ") && top.contains("$MESSENGER/")
            DiagLog.add("叫App", (if (ok) "Messenger 出來了（主要的那個）" else "Messenger 沒出來") + "：" + out.replace('\n', ' ').take(300))
            done(ok)
        }.start()
    }
}
