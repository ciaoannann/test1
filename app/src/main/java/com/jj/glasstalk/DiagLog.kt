package com.jj.glasstalk

import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 診斷紀錄：把連線、鏡像、錯誤的經過寫進 App 自己的資料夾，
 * 出問題時可以從主畫面一鍵傳出來。
 *
 * 只記「發生了什麼事」和文字長度，不記對話內容，也不記金鑰。
 */
object DiagLog {

    private const val FILE_NAME = "glasstalk-log.txt"
    private const val OLD_FILE_NAME = "glasstalk-log.old.txt"
    private const val MAX_BYTES = 200_000L
    private const val KEEP_BYTES = 60_000L
    private const val SHARE_MAX_CHARS = 30_000

    private val timeFmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    private val lock = Any()
    private var dir: File? = null

    fun init(context: Context) {
        dir = context.applicationContext.filesDir
        installCrashHandler()
        add("App", "啟動 版本=${appVersion(context)} 手機=${Build.MANUFACTURER} ${Build.MODEL} Android=${Build.VERSION.RELEASE}")
    }

    fun add(tag: String, message: String) {
        val base = dir ?: return
        val line = "${timeFmt.format(Date())} [$tag] $message\n"
        synchronized(lock) {
            try {
                val file = File(base, FILE_NAME)
                if (file.length() > MAX_BYTES) {
                    val old = File(base, OLD_FILE_NAME)
                    // 0.99.12：換新檔的時候把最後一段帶過去。12-27 20:24 JJ 說「又沒反應」，那幾秒剛好在換檔前，遠端只拿得到新的那一份，查不到
                    val tail = tailOf(file)
                    old.delete()
                    file.renameTo(old)
                    if (tail.isNotEmpty()) File(base, FILE_NAME).writeBytes(tail)
                }
                File(base, FILE_NAME).appendText(line)
            } catch (_: Throwable) {
                // 寫不進去就算了，不能因為記錄而讓 App 壞掉
            }
        }
    }

    /** 檔案最後 KEEP_BYTES 這一段，從完整的一行開始。讀不到就空的。 */
    private fun tailOf(f: File): ByteArray = try {
        java.io.RandomAccessFile(f, "r").use { r ->
            val from = maxOf(0L, r.length() - KEEP_BYTES)
            val b = ByteArray((r.length() - from).toInt())
            r.seek(from)
            r.readFully(b)
            val cut = if (from == 0L) 0 else b.indexOf('\n'.code.toByte()) + 1
            b.copyOfRange(cut, b.size)
        }
    } catch (_: Throwable) { ByteArray(0) }

    /** 接下來要寫一大段：先換一個新檔，免得寫到一半換檔、前半段抓不到。 */
    fun roll() {
        val base = dir ?: return
        synchronized(lock) {
            try { val f = File(base, FILE_NAME); if (f.length() > 60_000L) { File(base, OLD_FILE_NAME).delete(); f.renameTo(File(base, OLD_FILE_NAME)) } } catch (_: Throwable) {}
        }
    }

    fun error(tag: String, message: String, t: Throwable?) {
        add(tag, if (t == null) message else "$message：${t.javaClass.simpleName} ${t.message ?: ""}")
    }

    /** 組出要傳出去的文字：手機和版本資訊，加上最近的紀錄。 */
    fun exportText(context: Context): String {
        val base = dir ?: context.applicationContext.filesDir
        val body = synchronized(lock) {
            val sb = StringBuilder()
            try {
                val old = File(base, OLD_FILE_NAME)
                if (old.exists()) sb.append(old.readText())
                val file = File(base, FILE_NAME)
                if (file.exists()) sb.append(file.readText())
            } catch (_: Throwable) {
            }
            sb.toString()
        }
        val recent = if (body.length > SHARE_MAX_CHARS) "…（前面省略）\n" + body.takeLast(SHARE_MAX_CHARS) else body
        val header = StringBuilder()
        header.append("GlassTalk 診斷紀錄\n")
        header.append("版本：").append(appVersion(context)).append('\n')
        header.append("手機：").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
            .append("，Android ").append(Build.VERSION.RELEASE).append('\n')
        header.append("Hi Rokid：").append(hostVersion(context)).append('\n')
        header.append("眼鏡：服務=").append(GlassesLink.cxrlConnected)
            .append(" 藍牙=").append(GlassesLink.btConnected)
            .append(" 畫面=").append(GlassesLink.viewReady).append('\n')
        header.append("鏡像：權限=").append(MirrorService.isEnabled(context))
            .append(' ').append(MirrorState.diagnostics()).append('\n')
        header.append("設定：鏡像字體=").append(Prefs.mirrorTextSize)
            .append(" 鏡像每頁=").append(Prefs.mirrorChars)
            .append(" 對話字體=").append(Prefs.lensTextSize)
            .append(" 對話每頁=").append(Prefs.lensChars)
            .append(" 紀錄含文字開頭=").append(Prefs.snippetsOn())
            .append(" 只顯示Claude=").append(Prefs.mirrorOnlyClaude)
            .append(" 區域模式=").append(Prefs.mirrorRegion)
            .append(" 區域起點=").append(Prefs.mirrorRegionPercent).append("% 區域高度=").append(Prefs.mirrorRegionHeight).append("% 自動清空=").append(Prefs.mirrorAutoHide).append("秒 只在口袋顯示=").append(Prefs.mirrorPocketOnly).append(" 字幕模式=").append(Prefs.mirrorTranscript).append(" 每秒字數=").append(Prefs.mirrorRevealRate).append(" 自動語速=").append(Prefs.mirrorAutoRate).append(" 量到的語速=").append(Prefs.measuredRateX10 / 10.0).append("\n")
        header.append("──────── 紀錄 ────────\n")
        return header.toString() + recent
    }

    fun clear() {
        val base = dir ?: return
        synchronized(lock) {
            try {
                File(base, FILE_NAME).delete()
                File(base, OLD_FILE_NAME).delete()
            } catch (_: Throwable) {
            }
        }
    }

    private fun appVersion(context: Context): String = try {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        "${info.versionName} (${info.longVersionCode})"
    } catch (_: Throwable) {
        "?"
    }

    private fun hostVersion(context: Context): String = try {
        val pkg = GlassesLink.hostPackage(context)
        if (pkg == null) {
            "沒有安裝"
        } else {
            "$pkg ${context.packageManager.getPackageInfo(pkg, 0).versionName}"
        }
    } catch (_: Throwable) {
        "?"
    }

    /** App 閃退時把原因寫進紀錄，再交還給系統原本的處理。 */
    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val sw = StringWriter()
                error.printStackTrace(PrintWriter(sw))
                add("閃退", "執行緒=${thread.name}\n${sw.toString().take(4000)}")
            } catch (_: Throwable) {
            }
            previous?.uncaughtException(thread, error)
        }
    }
}
