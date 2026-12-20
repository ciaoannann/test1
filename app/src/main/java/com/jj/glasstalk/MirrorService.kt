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

    /** 收到幾次 Claude App 的畫面變化（診斷用）。 */
    var events = 0

    /** 最近一次畫面變化來自哪個 App（診斷用，只記名稱，不讀內容）。 */
    var lastPackage = ""

    /** 認到的 Claude App 套件名稱。 */
    var claudePackage = ""

    /** 最近一次掃描卡在哪一步（診斷用）。 */
    var lastIssue = ""

    fun diagnostics(): String =
        "服務=${if (active) "開" else "關"} 事件=$events 文字=$lastCount" +
            (if (lastPackage.isNotEmpty()) " 畫面=$lastPackage" else "") +
            (if (lastIssue.isNotEmpty()) " 狀況=$lastIssue" else "")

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
        /** Claude App 的套件名稱開頭。只處理這個開頭的 App，其他 App 的事件直接丟掉。 */
        private const val CLAUDE_PKG_PREFIX = "com.anthropic"
        private const val SCAN_DELAY_MS = 250L
        private const val RECONNECT_INTERVAL_MS = 10_000L
        private const val MAX_NODES = 3000
        private const val STATUS = "Claude 鏡像"
        private const val MS_PER_CHAR = 220L
        private const val MIN_PAGE_MS = 2500L
        private const val IDLE_REOPEN_MS = 20_000L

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
        } catch (t: Throwable) {
            // 畫面剛好在切換時節點可能失效，下一次事件再掃就好
            issue("掃描出錯 ${t.javaClass.simpleName}")
        }
    }

    private fun issue(text: String) {
        if (MirrorState.lastIssue == text) return
        DiagLog.add("鏡像", "狀況：$text")
        MirrorState.lastIssue = text
        MirrorState.changed()
    }

    /** 認到 Claude App 之後，請系統之後只送它的事件過來。 */
    private fun narrowTo(pkg: String) {
        try {
            val info = serviceInfo ?: return
            info.packageNames = arrayOf(pkg)
            serviceInfo = info
        } catch (_: Throwable) {
        }
    }

    /** 找出 Claude App 的視窗。語音通話時它不一定是系統認定的「作用中視窗」，所以也逐一找。 */
    private fun findClaudeRoot(): AccessibilityNodeInfo? {
        val active = try {
            rootInActiveWindow
        } catch (_: Throwable) {
            null
        }
        if (active?.packageName?.toString()?.startsWith(CLAUDE_PKG_PREFIX) == true) return active
        try {
            for (window in windows) {
                val root = window.root ?: continue
                if (root.packageName?.toString()?.startsWith(CLAUDE_PKG_PREFIX) == true) return root
            }
        } catch (_: Throwable) {
        }
        return null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        MirrorState.active = true
        DiagLog.add("鏡像", "無障礙服務已啟動")
        MirrorState.changed()
        ensureGlasses()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString() ?: return
        if (!pkg.startsWith(CLAUDE_PKG_PREFIX)) {
            // 別的 App：只在還沒認到 Claude App 之前記下名稱供診斷，內容完全不讀
            if (MirrorState.claudePackage.isEmpty() && pkg != packageName && pkg != MirrorState.lastPackage) {
                MirrorState.lastPackage = pkg
                MirrorState.changed()
            }
            return
        }
        MirrorState.events++
        MirrorState.lastPackage = pkg
        MirrorState.sawClaude = true
        if (MirrorState.claudePackage != pkg) {
            DiagLog.add("鏡像", "認到 Claude App：$pkg")
            MirrorState.claudePackage = pkg
            narrowTo(pkg)
        }
        if (scanPosted) return
        scanPosted = true
        main.postDelayed(scanRunnable, SCAN_DELAY_MS)
    }

    override fun onInterrupt() {
    }

    override fun onDestroy() {
        main.removeCallbacks(scanRunnable)
        main.removeCallbacks(pageRunnable)
        DiagLog.add("鏡像", "無障礙服務已停止")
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
        DiagLog.add("鏡像", "眼鏡沒連著，嘗試重新連線")
        GlassesLink.connect(this, token)
    }

    private fun scan() {
        // API 對話模式在跑的時候鏡片歸它用
        if (TalkState.running) return
        val root = findClaudeRoot()
        if (root == null) {
            issue("找不到 Claude 視窗")
            return
        }

        val texts = ArrayList<String>()
        collect(root, texts, intArrayOf(0))
        val fresh = texts.filter { it !in previous }
        previous = texts.toHashSet()
        MirrorState.lastCount = texts.size
        MirrorState.lastIssue = if (texts.isEmpty()) "畫面上沒有可讀的文字" else ""
        ensureGlasses()

        if (!primed) {
            // 第一次看到畫面：上面全是舊內容，不顯示，只記下來當比對基準
            primed = true
            DiagLog.add("鏡像", "第一次看到 Claude 畫面，文字 ${texts.size} 段")
            GlassesLink.useMirrorLayout(true)
            GlassesLink.setStatusAndBody(STATUS, "已就緒，請在 Claude App 說話")
            MirrorState.changed()
            return
        }
        val newest = fresh.lastOrNull()
        if (newest == null) {
            MirrorState.changed()
            return
        }
        val text = TextChunker.clean(newest)
        if (text.isEmpty()) return
        showText(text)
    }

    // ───────────── 分頁：長的回答一頁一頁照閱讀速度往下翻，不直接跳到最後 ─────────────

    private var pageText = ""
    private var pageStart = 0
    private var pageShownAt = 0L

    private val pageRunnable = Runnable { advancePage() }

    /** 同一則訊息還在變長就留在原頁繼續補字；換了一則就從頭開始。 */
    private fun showText(text: String) {
        val growing = pageText.isNotEmpty() && text.startsWith(pageText.take(minOf(pageText.length, 12)))
        if (!growing) {
            pageStart = 0
            pageShownAt = 0L
            // 新的一則訊息：如果鏡片很久沒更新（例如中間有來電），先把畫面重開
            GlassesLink.reopenIfIdle(IDLE_REOPEN_MS)
            DiagLog.add(
                "鏡像",
                "新訊息 長度=${text.length} 眼鏡=${GlassesLink.linkReady} 畫面=${GlassesLink.viewReady}"
            )
        }
        pageText = text
        if (pageStart >= text.length) pageStart = 0
        renderPage()
    }

    private fun renderPage() {
        val max = Prefs.mirrorChars
        val end = minOf(pageStart + max, pageText.length)
        val body = pageText.substring(pageStart, end)
        val pages = (pageText.length + max - 1) / max
        val status = if (pages > 1) "$STATUS ${pageStart / max + 1}/$pages" else STATUS
        if (pageShownAt == 0L) pageShownAt = System.currentTimeMillis()
        MirrorState.lastText = body
        GlassesLink.useMirrorLayout(true)
        GlassesLink.setStatusAndBody(status, body)
        MirrorState.changed()
        main.removeCallbacks(pageRunnable)
        if (end < pageText.length) {
            // 這一頁寫滿了、後面還有：照大約每秒四到五個字的速度停留，再翻下一頁
            val dwell = maxOf(MIN_PAGE_MS, body.length * MS_PER_CHAR)
            val wait = pageShownAt + dwell - System.currentTimeMillis()
            main.postDelayed(pageRunnable, maxOf(200L, wait))
        }
    }

    private fun advancePage() {
        val max = Prefs.mirrorChars
        if (pageStart + max >= pageText.length) return
        pageStart += max
        pageShownAt = 0L
        DiagLog.add("鏡像", "翻頁 ${pageStart / max + 1}/${(pageText.length + max - 1) / max}")
        renderPage()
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
