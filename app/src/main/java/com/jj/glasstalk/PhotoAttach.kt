package com.jj.glasstalk

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast

/**
 * 把最新一張 Rokid 照片帶進 Claude 的語音通話。照 JJ 12-26 錄下來的步驟按：
 * 加號 → 照片 →（系統選檔案的畫面）三條線 → 「Rokid 最新照片」→ 回到 Claude，照片浮在畫面中間，等他開口。
 *
 * 全部認名稱、不認第幾個。每一步都有時限，哪一步卡住就停在哪裡、把那個畫面的結構記下來，不亂按別的東西。
 * 跟字幕那一套完全分開：這裡只借用無障礙服務來看畫面和按按鈕。
 */
object PhotoAttach {

    @Volatile var service: AccessibilityService? = null
    @Volatile var handedOver = false
    @Volatile private var armedUntil = 0L

    const val ENTRY = "Rokid 最新照片"
    private const val CLAUDE = "com.anthropic"
    private const val PICKER = "documentsui"
    private const val TICK_MS = 150L

    fun armed(): Boolean = System.currentTimeMillis() < armedUntil

    private val main = Handler(Looper.getMainLooper())
    private var step = 0
    private var startedAt = 0L
    private var stepAt = 0L
    private var scrolls = 0
    private var openedDrawer = 0
    val running: Boolean get() = step != 0
    private var onDone: ((Boolean) -> Unit)? = null
    private var holdUntil = 0L

    /** 正在帶照片（或剛做完、正在退回 Claude）：這幾秒 Claude 不在最前面是我們自己造成的，口袋模式跟鏡片上的字都先撐著。 */
    fun holding(): Boolean = running || System.currentTimeMillis() < holdUntil

    fun start(done: ((Boolean) -> Unit)? = null) {
        if (running) return
        onDone = done
        handedOver = false
        scrolls = 0
        openedDrawer = 0
        startedAt = System.currentTimeMillis()
        armedUntil = startedAt + 40_000L
        val mode = try { (service?.getSystemService(android.content.Context.AUDIO_SERVICE) as? android.media.AudioManager)?.mode ?: -1 } catch (_: Throwable) { -1 }
        DiagLog.add("照片", "開始：把最新的 Rokid 照片帶進通話，現在的聲音模式=" + AudioSnap.modeName(mode))
        go(1)
        main.postDelayed(tick, 600L)
    }

    private fun go(n: Int) {
        step = n
        stepAt = System.currentTimeMillis()
    }

    private val tick = object : Runnable {
        override fun run() {
            if (step == 0) return
            try {
                look()
            } catch (t: Throwable) {
                DiagLog.error("照片", "第 $step 步出錯", t)
                stop("出錯了，紀錄裡有寫")
            }
            if (step != 0) main.postDelayed(this, TICK_MS)
        }
    }

    private fun took() = "（這步 ${System.currentTimeMillis() - stepAt} 毫秒，共 ${System.currentTimeMillis() - startedAt} 毫秒）"

    private fun look() {
        val s = service ?: return stop("Claude 鏡像沒有開")
        val limit = if (step == 1 || step == 5) 8_000L else 5_000L
        if (System.currentTimeMillis() - stepAt > limit) return stuck(s)
        when (step) {
            // 1. Claude 畫面上的加號
            1 -> {
                val plus = find(s, CLAUDE) { d -> d.contains("新增檔案") || d.contains("新增文件") || d.contains("添加文件") || d.lowercase().contains("add files") } ?: return
                if (!click(plus)) return
                DiagLog.add("照片", "1 按了加號${took()}"); go(2)
            }
            // 2. 選單裡的「照片」。要同時看得到「相機」和「檔案」才算是那張選單，免得按到對話裡的字
            2 -> {
                val menu = find(s, CLAUDE) { it in CAMERA } != null && find(s, CLAUDE) { it in FILES } != null
                if (!menu) return
                val photo = find(s, CLAUDE) { it in PHOTOS } ?: return
                if (!click(photo)) return
                DiagLog.add("照片", "2 按了照片${took()}"); go(3)
            }
            // 3. 系統選檔案的畫面：打開左邊那排清單
            3 -> {
                if (front(s)?.contains(PICKER) != true) return
                fresh(s)
                if (drawerOpen(s)) { DiagLog.add("照片", "3 左邊的清單出來了${took()}"); go(4); return }
                if (System.currentTimeMillis() - stepAt < 400L + openedDrawer * 1500L) return
                val b = burger(s) ?: return
                if (click(b)) { openedDrawer++; DiagLog.add("照片", "3 按了三條線${took()}") }
            }
            // 4. 清單裡的「Rokid 最新照片」，看不到就往下捲
            4 -> {
                fresh(s)
                val e = find(s, PICKER) { it == ENTRY }
                if (e != null) {
                    if (click(e)) { DiagLog.add("照片", "4 點了「$ENTRY」，捲了 $scrolls 次${took()}"); go(5) }
                    return
                }
                if (System.currentTimeMillis() - stepAt < 500L + scrolls * 450L) return
                if (scrolls >= 6) return
                val list = drawerList(s) ?: return
                scrolls++
                if (!list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
                    DiagLog.add("照片", "4 清單已經到底，沒有看到「$ENTRY」")
                    stuck(s)
                }
            }
            // 5. 照片交出去、回到 Claude
            5 -> {
                if (!handedOver || front(s)?.startsWith(CLAUDE) != true) return
                DiagLog.add("照片", "5 回到 Claude 了${took()}")
                go(6)
            }
            // 6. 看到「移除 img-…」那顆，才算照片真的掛上去了
            6 -> {
                if (find(s, CLAUDE) { d -> (d.startsWith("移除") || d.startsWith("Remove")) && d.contains("img-") } == null) return
                DiagLog.add("照片", "6 照片掛上去了${took()}")
                DiagLog.add("照片", "完成，總共 ${(System.currentTimeMillis() - startedAt) / 100 / 10.0} 秒")
                step = 0
                armedUntil = 0L
                holdUntil = System.currentTimeMillis() + 2_000L
                toast(s, "照片帶進來了，直接開口問")
                finish(true)
            }
        }
    }

    private val CAMERA = setOf("相機", "相机", "Camera")
    private val PHOTOS = setOf("照片", "Photos")
    private val FILES = setOf("檔案", "文件", "Files")

    private fun stuck(s: AccessibilityService) {
        DiagLog.add("照片", "卡在第 $step 步，前景=${front(s)}")
        note(s, "卡住時")
        stop("這次沒成功，停在第 $step 步")
        // 只有還停在選檔案的畫面時才幫忙退回去，別的畫面一律不碰
        for (i in 1..3) main.postDelayed({
            if (front(s)?.contains(PICKER) == true) s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        }, i * 700L)
    }

    private fun stop(why: String) {
        step = 0
        armedUntil = 0L
        holdUntil = System.currentTimeMillis() + 4_000L
        DiagLog.add("照片", "停止：$why")
        service?.let { toast(it, why) }
        finish(false)
    }

    private fun finish(ok: Boolean) {
        val f = onDone
        onDone = null
        f?.invoke(ok)
    }

    private fun toast(s: AccessibilityService, text: String) {
        try { Toast.makeText(s, text, Toast.LENGTH_LONG).show() } catch (_: Throwable) {}
    }

    // ───────── 看畫面、按按鈕 ─────────

    private fun front(s: AccessibilityService): String? = try { s.rootInActiveWindow?.packageName?.toString() } catch (_: Throwable) { null }

    /** 系統只送 Claude 的畫面變化給我們，別的 App 的畫面會停在舊的，所以每次看之前先丟掉暫存。 */
    private fun fresh(s: AccessibilityService) {
        if (Build.VERSION.SDK_INT >= 33) try { s.clearCache() } catch (_: Throwable) {}
    }

    private fun roots(s: AccessibilityService, pkg: String): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        try { for (w in s.windows) w.root?.let { if (it.packageName?.toString()?.contains(pkg) == true) out.add(it) } } catch (_: Throwable) {}
        if (out.isEmpty()) try { s.rootInActiveWindow?.let { if (it.packageName?.toString()?.contains(pkg) == true) out.add(it) } } catch (_: Throwable) {}
        return out
    }

    private fun walk(n: AccessibilityNodeInfo?, depth: Int, visit: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (n == null || depth > 45) return null
        if (visit(n)) return n
        for (i in 0 until n.childCount) {
            val hit = walk(try { n.getChild(i) } catch (_: Throwable) { null }, depth + 1, visit)
            if (hit != null) return hit
        }
        return null
    }

    private fun find(s: AccessibilityService, pkg: String, match: (String) -> Boolean): AccessibilityNodeInfo? {
        for (r in roots(s, pkg)) {
            val hit = walk(r, 0) { n ->
                n.isVisibleToUser && (n.text?.toString()?.trim()?.let(match) == true || n.contentDescription?.toString()?.trim()?.let(match) == true)
            }
            if (hit != null) return hit
        }
        return null
    }

    private fun click(node: AccessibilityNodeInfo): Boolean {
        var n: AccessibilityNodeInfo? = node
        var hops = 0
        while (n != null && hops < 6) {
            if (n.isClickable) return try { n.performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (_: Throwable) { false }
            n = n.parent
            hops++
        }
        return false
    }

    private fun drawerList(s: AccessibilityService): AccessibilityNodeInfo? {
        val r = Rect()
        for (root in roots(s, PICKER)) {
            root.getBoundsInScreen(r)
            val full = r.width()
            val hit = walk(root, 0) { n ->
                if (!n.isScrollable || !n.isVisibleToUser) return@walk false
                n.getBoundsInScreen(r)
                r.left <= full * 0.05f && r.width() < full * 0.9f && r.height() > r.width()
            }
            if (hit != null) return hit
        }
        return null
    }

    private fun drawerOpen(s: AccessibilityService): Boolean =
        find(s, PICKER) { it == "選擇檔案開啟位置" || it == "最近" || it == "Open from" || it == "Recent" } != null && drawerList(s) != null

    /** 左上角三條線：不靠名稱，認「左上角那顆沒有字的小按鈕」。 */
    private fun burger(s: AccessibilityService): AccessibilityNodeInfo? {
        val r = Rect()
        for (root in roots(s, PICKER)) {
            root.getBoundsInScreen(r)
            val w = r.width(); val h = r.height()
            val hit = walk(root, 0) { n ->
                if (!n.isClickable || !n.isVisibleToUser || !n.text.isNullOrEmpty()) return@walk false
                n.getBoundsInScreen(r)
                r.left < w * 0.05f && r.right < w * 0.2f && r.top < h * 0.1f && r.width() > w * 0.05f
            }
            if (hit != null) return hit
        }
        return null
    }

    /** 記下畫面的結構。檔名只留前 4 個字，信箱整個遮掉。 */
    private fun note(s: AccessibilityService, whenText: String) {
        try {
            fresh(s)
            val out = ArrayList<String>()
            val r = Rect()
            val wins = s.windows.joinToString(" ") { "[" + it.type + " " + (it.root?.packageName ?: "無") + "]" }
            val f = front(s).orEmpty()
            val pkg = if (f.startsWith(CLAUDE)) CLAUDE else f
            for (root in roots(s, pkg)) walk(root, 0) { n ->
                if (n.isVisibleToUser && out.size < 60) {
                    val d = n.contentDescription?.toString()?.trim().orEmpty()
                    val t = n.text?.toString()?.trim().orEmpty()
                    if (n.isClickable || n.isScrollable || d.isNotEmpty() || t.isNotEmpty()) {
                        n.getBoundsInScreen(r)
                        out.add(n.className?.toString()?.substringAfterLast('.') + "@" + r.top + "," + r.left + "-" + r.right +
                            (if (n.isClickable) "可按" else "") + (if (n.isScrollable) "可捲" else "") + mask(d, 24, "名") + mask(t, 4, "字"))
                    }
                }
                false
            }
            DiagLog.add("照片", "$whenText：前景=$f 視窗=$wins 結構：" + out.joinToString(" "))
        } catch (t: Throwable) {
            DiagLog.error("照片", "記結構出錯", t)
        }
    }

    private fun mask(v: String, keep: Int, tag: String): String = when {
        v.isEmpty() -> ""
        v.contains("@") -> "$tag「（信箱）」"
        else -> "$tag「" + v.take(keep) + "」"
    }
}
