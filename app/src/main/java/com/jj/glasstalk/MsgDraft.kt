package com.jj.glasstalk

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast

/**
 * 0.89.0（12-27 14:50，JJ：「手機打開 messenger，找到某某，傳訊息 claude test 給他」）。
 *
 * Claude 在文字回覆裡單獨寫一行「Messenger 草稿 編號：名字｜內容」，GlassTalk 就打開 Messenger（主要的那個）、
 * 搜尋名字、點進去、把字打進打字框，然後**停住**。傳送那顆鈕這裡只找、不按：要不要送由 JJ 自己按。
 * 所以就算畫面上出現別人寫的同樣一行，最多也只是打開一份草稿，送不出去。
 *
 * 一個編號只做一次。只用到搜尋框、搜尋結果的名字、打字框；對話內容不留、不寫進紀錄，紀錄裡也沒有名字跟訊息的字。
 * 同名的有兩個以上就不猜，停下來請他自己點。打字框裡本來就有字也不蓋掉。
 */
object MsgDraft {
    class Job(val id: String, val who: String, val text: String)

    private val RE = Regex("^Messenger ?草稿 ?([a-z0-9]{1,10}) ?[：:] ?([^｜|\\n]{1,30}?) ?[｜|] ?([^\\n]{1,500})$")
    fun parse(line: String): Job? = RE.find(line.trim())?.let { Job(it.groupValues[1], it.groupValues[2].trim(), it.groupValues[3].trim()) }

    private const val PKG = "com.facebook.orca"
    private const val TICK = 200L
    private val SEARCH = Regex("^(搜尋|搜索|搜寻|Search|詢問 ?Meta ?AI.*|询问 ?Meta ?AI.*|Ask Meta AI.*|.{0,8}(搜尋|搜索|Search))$", RegexOption.IGNORE_CASE)
    private val SEND = Regex("^(傳送|发送|發送|送出|Send)$", RegexOption.IGNORE_CASE)
    // 搜尋結果裡，這些小標題以下的是陌生人、群組、訊息內容，不算
    private val OTHERS = Regex("^(更多用戶|更多用户|更多人.*|其他(用戶|用户|人).*|More people.*|群組|群组|Groups?|群組聊天|頁面|粉絲專頁|Pages?|訊息|消息|Messages?|Instagram.*|Facebook.*|頻道|Channels?)$", RegexOption.IGNORE_CASE)

    private val main = Handler(Looper.getMainLooper())
    private var svc: AccessibilityService? = null
    private var job: Job? = null
    private var step = 0
    private var stepAt = 0L
    private var t0 = 0L
    private var backs = 0
    private var typedAt = 0L
    private var byHand = false
    val running get() = step != 0

    fun start(s: AccessibilityService, j: Job) {
        if (running) return
        svc = s; job = j; backs = 0; byHand = false; typedAt = 0L
        t0 = System.currentTimeMillis()
        log("開始：打一份草稿（編號 ${j.id}，名字 ${j.who.length} 字、內容 ${j.text.length} 字）")
        go(1)
        OpenApp.messenger()
        main.postDelayed(tick, 700L)
    }

    private fun log(s: String) = DiagLog.add("Messenger", s)
    private fun go(n: Int) { step = n; stepAt = System.currentTimeMillis() }
    private fun here() = System.currentTimeMillis() - stepAt
    private fun took() = "（這步 ${here()} 毫秒，共 ${System.currentTimeMillis() - t0} 毫秒）"

    private val tick = object : Runnable {
        override fun run() {
            if (step == 0) return
            try { look() } catch (t: Throwable) { DiagLog.error("Messenger", "第 $step 步出錯", t); stop("出錯了，紀錄裡有寫") }
            if (step != 0) main.postDelayed(this, TICK)
        }
    }

    private fun look() {
        val s = svc ?: return stop("鏡像沒有開")
        val j = job ?: return stop("沒有草稿")
        if (here() > (if (byHand) 60_000L else if (step == 1) 12_000L else 9_000L)) return stuck(s)
        if (Build.VERSION.SDK_INT >= 33) try { s.clearCache() } catch (_: Throwable) {}
        val root = root(s)
        if (root == null) {
            if (step > 1 && here() > 3_000L) stop("Messenger 不在畫面上了，停在第 $step 步")
            return
        }
        when (step) {
            // 1. 聊天首頁的搜尋。停在某個對話裡的話看不到，按「返回」退出來，最多三次
            1 -> {
                if (here() < 900L + backs * 900L) return
                // 已經在搜尋畫面（上次停在那裡）
                val e = edit(root, top = true)
                if (e != null && composer(root) == null) { log("1 已經在搜尋畫面${took()}"); go(2); return }
                val b = first(root) { n -> !n.isEditable && label(n).let { it.isNotEmpty() && it.length <= 30 && SEARCH.matches(it) } && top(n) < height(root) * 0.35 }
                if (b != null && composer(root) == null) {
                    if (press(b)) { log("1 按了搜尋${took()}"); go(2) }
                    return
                }
                if (backs < 3) { backs++; log("1 這一頁沒有搜尋，按返回（第 $backs 次）"); s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) }
            }
            // 2. 把名字打進搜尋框
            2 -> {
                if (here() < 500L) return
                val e = edit(root, top = true) ?: return
                if (type(e, j.who)) { typedAt = System.currentTimeMillis(); log("2 名字打進搜尋框${took()}"); go(3) }
            }
            // 3. 結果裡名字完全一樣的那一個
            3 -> {
                if (composer(root) != null && here() > 600L) { log("3 已經進到對話${took()}"); go(4); return }
                if (byHand || here() < 1_800L) return
                val rows = rows(root, j.who)
                if (rows.size == 1) {
                    if (press(rows[0])) { log("3 找到一個，點進去${took()}"); go(4) }
                    return
                }
                if (here() < 5_000L && rows.isEmpty()) return
                log("3 名字對得上的有 ${rows.size} 個，請他自己點")
                note(root)
                byHand = true
                stepAt = System.currentTimeMillis()
                toast(s, if (rows.isEmpty()) "找不到完全一樣的名字，你點對的那個人" else "同名的有 ${rows.size} 個，你點對的那個人")
            }
            // 4. 打字框
            4 -> {
                if (here() < 700L) return
                val c = composer(root) ?: return
                val had = if (Build.VERSION.SDK_INT >= 26 && c.isShowingHintText) "" else c.text?.toString().orEmpty()
                if (had.isNotEmpty() && had != j.text && had.length > 3 && !had.equals("Aa", true) && !HINT.matches(had)) {
                    log("4 打字框裡本來就有 ${had.length} 個字，不蓋掉")
                    return stop("打字框裡已經有字，我沒有動它")
                }
                if (type(c, j.text)) { log("4 內容打進去了${took()}"); go(5) }
            }
            // 5. 對一次：字在不在、名字在不在上面、有沒有傳送鈕。只看不按
            5 -> {
                if (here() < 700L) return
                val c = composer(root)
                val ok = c?.text?.toString() == j.text
                val name = first(root) { n -> top(n) < height(root) * 0.2 && label(n).contains(j.who) } != null
                val send = first(root) { n -> SEND.matches(label(n)) }
                log("5 對一次：字一樣=$ok 上面有這個名字=$name 傳送鈕=" + (send?.let { "有「${label(it)}」可按=${it.isClickable} " + place(it) } ?: "沒看到"))
                if (send == null) note(root)
                step = 0
                toast(s, if (ok && name) "打好了，看清楚再按傳送" else "停在這裡，請你看一下對不對")
            }
        }
    }

    private val HINT = Regex("^(訊息|消息|Message|輸入訊息.*|Type a message.*)[….]*$", RegexOption.IGNORE_CASE)

    private fun stuck(s: AccessibilityService) { log("卡在第 $step 步"); root(s)?.let { note(it) }; stop("停在第 $step 步，沒做完") }
    private fun stop(why: String) { step = 0; log("停止：$why"); svc?.let { toast(it, why) } }
    private fun toast(s: AccessibilityService, t: String) { try { Toast.makeText(s, t, Toast.LENGTH_LONG).show() } catch (_: Throwable) {} }

    // ───────── 看畫面 ─────────

    private fun root(s: AccessibilityService): AccessibilityNodeInfo? {
        try { s.rootInActiveWindow?.let { if (it.packageName?.toString() == PKG) return it } } catch (_: Throwable) {}
        try { for (w in s.windows) w.root?.let { if (it.packageName?.toString() == PKG) return it } } catch (_: Throwable) {}
        return null
    }

    private fun all(n: AccessibilityNodeInfo?, depth: Int, out: ArrayList<AccessibilityNodeInfo>, want: (AccessibilityNodeInfo) -> Boolean) {
        if (n == null || depth > 60 || out.size > 200) return
        if (n.isVisibleToUser && want(n)) out.add(n)
        for (i in 0 until n.childCount) all(try { n.getChild(i) } catch (_: Throwable) { null }, depth + 1, out, want)
    }
    private fun first(r: AccessibilityNodeInfo, want: (AccessibilityNodeInfo) -> Boolean) = ArrayList<AccessibilityNodeInfo>().also { all(r, 0, it, want) }.firstOrNull()

    private fun label(n: AccessibilityNodeInfo) = (n.text ?: n.contentDescription)?.toString()?.trim().orEmpty()
    private val box = Rect()
    private fun top(n: AccessibilityNodeInfo): Int { n.getBoundsInScreen(box); return box.top }
    private fun mid(n: AccessibilityNodeInfo): Int { n.getBoundsInScreen(box); return box.centerY() }
    private fun height(r: AccessibilityNodeInfo): Int { r.getBoundsInScreen(box); return box.bottom }
    private fun place(n: AccessibilityNodeInfo): String { n.getBoundsInScreen(box); return "@${box.top},${box.left}-${box.right}" }

    private fun edit(r: AccessibilityNodeInfo, top: Boolean) = first(r) { it.isEditable && (if (top) top(it) < height(r) * 0.3 else true) }
    /** 對話下面的打字框（鍵盤開著的時候會被頂上去，所以從 0.3 開始算）。 */
    private fun composer(r: AccessibilityNodeInfo) = first(r) { it.isEditable && top(it) >= height(r) * 0.3 }

    /** 名字完全一樣的人，一列算一個。陌生人、群組那幾段不算。 */
    private fun rows(r: AccessibilityNodeInfo, who: String): List<AccessibilityNodeInfo> {
        val stopAt = ArrayList<AccessibilityNodeInfo>().also { all(r, 0, it) { n -> OTHERS.matches(label(n)) && top(n) > height(r) * 0.2 } }.minOfOrNull { top(it) } ?: Int.MAX_VALUE
        val hits = ArrayList<AccessibilityNodeInfo>()
        all(r, 0, hits) { n -> !n.isEditable && mid(n) < stopAt && same(label(n), who) }
        val out = ArrayList<AccessibilityNodeInfo>()
        for (h in hits) { val y = mid(h); if (out.none { kotlin.math.abs(mid(it) - y) < 90 }) out.add(h) }
        return out
    }
    fun same(label: String, who: String): Boolean {
        val l = label.trim()
        if (l.equals(who, true)) return true
        return l.length > who.length && l.startsWith(who, true) && l[who.length] in ",，、\n·"
    }

    private fun type(n: AccessibilityNodeInfo, text: String): Boolean = try {
        n.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) })
    } catch (_: Throwable) { false }

    private fun press(node: AccessibilityNodeInfo): Boolean {
        var n: AccessibilityNodeInfo? = node
        var hops = 0
        while (n != null && hops < 7) {
            if (n.isClickable) return try { n.performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (_: Throwable) { false }
            n = n.parent; hops++
        }
        log("這個東西自己沒說可以按 " + place(node))
        return false
    }

    /** 只記結構：種類、位置、能不能按，加上認得的按鈕字。其他的字只記幾個字長，不記內容。 */
    private fun note(r: AccessibilityNodeInfo) {
        val l = ArrayList<AccessibilityNodeInfo>()
        all(r, 0, l) { it.isEditable || it.isClickable || it.isScrollable || label(it).isNotEmpty() }
        val sb = StringBuilder()
        for (n in l.take(60)) {
            val t = label(n)
            val known = SEARCH.matches(t) || SEND.matches(t) || OTHERS.matches(t)
            sb.append(n.className?.toString()?.substringAfterLast('.')).append(place(n))
            if (n.isClickable) sb.append("可按"); if (n.isEditable) sb.append("可打字"); if (n.isScrollable) sb.append("可捲")
            if (t.isNotEmpty()) sb.append(if (known) "「$t」" else ":${t.length}字")
            sb.append(' ')
        }
        log("畫面結構（不記內容）：" + sb.take(2_400))
    }
}
