package com.jj.glasshelper

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * 0.37.0：手機有訊息來，Rokid 會在鏡片上跳一個訊息框，可是我們的畫面蓋在最上面，看不到。
 * 這裡只管一件事：框跳出來就請 [onHold] 讓開，框收掉就請它回來。
 *
 * JJ 12-27 10:08 同意的範圍：只看「有沒有跳」。系統通知裡會夾著訊息的字，這裡一個字都不讀、不存、不傳。
 *
 * 框什麼時候收掉，系統不會來說，所以每 0.3 秒問一次「那個視窗還在不在」；問不到的話就照 Rokid 平常的 5 秒算。
 */
class MsgBox(private val onHold: (Boolean, String) -> Unit) {
    companion object {
        private const val PKG = "com.rokid.os.sprite.assistserver"
        private const val TICK = 300L
        private const val PLAIN_MS = 5_600L   // Rokid 平常放 5 秒，加上進出的動畫
        private const val MAX_MS = 30_000L    // 不管怎樣，最多讓這麼久

        fun isBox(pkg: String, cls: String) =
            pkg == PKG && (cls.endsWith(".MobileMsgDialog") || cls.endsWith(".MobileMsgDialog2"))
    }

    private val h = Handler(Looper.getMainLooper())
    private var win: AccessibilityNodeInfo? = null
    private var since = 0L
    private var seen = false     // 有問到過「還在」，才能相信之後的「不在了」

    /**
     * 0.40.2：Hi Rokid 裡「顯示時長」設幾秒（手機查到了會送過來）。12-27 17:25 JJ 設 10 秒，我們照 5 秒算，太早回來，後面四秒被蓋住。
     * 多留 0.7 秒給進出的動畫。框已經在鏡片上的時候送來，這一次就照新的算。
     */
    @Volatile var plainMs = PLAIN_MS
        set(v) { field = v.coerceIn(2_000L, MAX_MS - 1_000L) }

    val holding get() = since != 0L

    /** 主執行緒叫。 */
    fun event(e: AccessibilityEvent) {
        if (e.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        if (!isBox(e.packageName?.toString().orEmpty(), e.className?.toString().orEmpty())) return
        val again = holding
        since = SystemClock.uptimeMillis()
        seen = false
        win = try { e.source } catch (_: Throwable) { null }
        h.removeCallbacks(tick)
        h.postDelayed(tick, TICK)
        if (!again) onHold(true, "box")
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!holding) return
            val ms = SystemClock.uptimeMillis() - since
            val there = try { win?.refresh() ?: false } catch (_: Throwable) { false }
            if (there) seen = true
            val over = if (seen) !there else ms >= plainMs
            if (over || ms >= MAX_MS) { stop("${ms}ms ${if (seen) "seen" else "timer"}"); return }
            h.postDelayed(this, TICK)
        }
    }

    fun stop(why: String) {
        if (!holding) return
        since = 0L
        win = null
        h.removeCallbacks(tick)
        onHold(false, why)
    }
}
