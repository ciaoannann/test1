package com.jj.glasstalk

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/** 鏡像模式給手機畫面看的狀態。只在主執行緒讀寫。 */
object MirrorState {
    /** 無障礙服務目前有沒有在跑。 */
    var active = false

    /** 有沒有看過 Claude App 的畫面。 */
    var sawClaude = false

    /** 最近一次送到鏡片的文字。 */
    var lastText = ""

    /** 最近一次掃到幾段文字（診斷用）。 */
    var lastCount = 0

    var listener: (() -> Unit)? = null

    fun changed() {
        listener?.invoke()
    }
}

/**
 * Claude 鏡像：讀 Claude App 畫面上剛出現或剛變動的文字，顯示在鏡片上。
 *
 * 對話本身完全在 Claude App 裡進行（用訂閱，不經過 API）。這裡只負責顯示。
 * 做法是每次畫面有變化就把看得到的文字掃一遍，和上一次比對，
 * 取「新出現或內容變了」的最後一段，也就是正在長出來的那則訊息。
 */
class MirrorService : AccessibilityService() {

    companion object {
        const val CLAUDE_PKG = "com.anthropic.claude"
        private const val SCAN_DELAY_MS = 250L
        private const val RECONNECT_INTERVAL_MS = 10_000L
        private const val MAX_NODES = 3000
        private const val STATUS = "Claude 鏡像"

        /** 使用者有沒有在系統設定裡把這個服務打開。 */
        fun isEnabled(context: Context): Boolean {
            val me = ComponentName(context, MirrorService::class.java)
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            return enabled.split(':').any { ComponentName.unflattenFromString(it) == me }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var scanPosted = false
    private var previous: Set<String> = emptySet()
    private var primed = false
    private var lastConnectAt = 0L

    private val scanRunnable = Runnable {
        scanPosted = false
        try {
            scan()
        } catch (_: Throwable) {
            // 畫面剛好在切換時節點可能失效，下一次事件再掃就好
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        MirrorState.active = true
        MirrorState.changed()
        ensureGlasses()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.packageName?.toString() != CLAUDE_PKG) return
        if (scanPosted) return
        scanPosted = true
        main.postDelayed(scanRunnable, SCAN_DELAY_MS)
    }

    override fun onInterrupt() {
    }

    override fun onDestroy() {
        main.removeCallbacks(scanRunnable)
        MirrorState.active = false
        MirrorState.changed()
        super.onDestroy()
    }

    private fun ensureGlasses() {
        if (GlassesLink.linkReady || GlassesLink.connecting) return
        val token = Prefs.token
        if (token.isBlank()) return
        val now = System.currentTimeMillis()
        if (now - lastConnectAt < RECONNECT_INTERVAL_MS) return
        lastConnectAt = now
        GlassesLink.connect(this, token)
    }

    private fun scan() {
        // API 對話模式在跑的時候鏡片歸它用
        if (TalkState.running) return
        val root = rootInActiveWindow ?: return
        if (root.packageName?.toString() != CLAUDE_PKG) return

        val texts = ArrayList<String>()
        collect(root, texts, intArrayOf(0))
        val fresh = texts.filter { it !in previous }
        previous = texts.toHashSet()
        MirrorState.lastCount = texts.size
        if (!MirrorState.sawClaude) MirrorState.sawClaude = true
        ensureGlasses()

        if (!primed) {
            // 第一次看到畫面：上面全是舊內容，不顯示，只記下來當比對基準
            primed = true
            GlassesLink.setStatusAndBody(STATUS, "已就緒，請在 Claude App 說話")
            MirrorState.changed()
            return
        }
        val newest = fresh.lastOrNull()
        if (newest == null) {
            MirrorState.changed()
            return
        }
        val body = lastPage(TextChunker.clean(newest), Prefs.lensChars)
        if (body.isEmpty()) return
        MirrorState.lastText = body
        GlassesLink.setStatusAndBody(STATUS, body)
        MirrorState.changed()
    }

    /** 文字超過鏡片一頁時只顯示最後一頁；一頁寫滿才翻頁，字不會一直往左擠。 */
    private fun lastPage(text: String, max: Int): String {
        if (text.length <= max) return text
        val start = ((text.length - 1) / max) * max
        return text.substring(start)
    }

    private fun collect(node: AccessibilityNodeInfo?, out: ArrayList<String>, count: IntArray) {
        if (node == null || count[0] >= MAX_NODES) return
        count[0]++
        if (!node.isVisibleToUser) return
        val cls = node.className?.toString() ?: ""
        val skipOwnText = node.isEditable || cls.endsWith("Button") || cls.endsWith("EditText")
        if (!skipOwnText) {
            val text = node.text?.toString()?.trim()
            if (text != null && isContent(text)) out.add(text)
        }
        for (i in 0 until node.childCount) {
            collect(node.getChild(i), out, count)
        }
    }

    /** 濾掉計時器、純符號這類不是對話內容、卻會一直變動的文字。 */
    private fun isContent(text: String): Boolean {
        if (text.length < 2) return false
        return text.any { Character.isLetter(it) }
    }
}
