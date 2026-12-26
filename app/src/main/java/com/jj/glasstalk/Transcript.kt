package com.jj.glasstalk

/**
 * 字幕模式用的「自己的一份對話紀錄」。
 *
 * 鏡像只負責把 Claude App 畫面上的字收進來；收進來之後存在這裡，
 * 鏡片上怎麼排由這裡決定，不再跟著手機畫面捲動。
 *
 * 這個檔案不碰 Android，所以可以在電腦上單獨測試。
 */
class Transcript(private val maxEntries: Int = 400) {

    class Entry(var user: Boolean, var text: String, var card: Boolean, var shown: Int)

    /** 畫面上的一段字（已經濾掉工作步驟和零碎的字，由上往下排好）。 */
    class Block(val user: Boolean, val text: String, val card: Boolean)

    val entries = ArrayList<Entry>()

    /** 最近一次 sync 是不是把舊紀錄整個換掉了（換了一個對話或畫面）。 */
    var lastSyncReset = false
        private set

    /** 最近一次 sync 有沒有在最後面接上使用者新講的話。 */
    var lastSyncNewUser = false
        private set

    /** 最近一次 sync 在最後面接上了使用者新講的哪幾句（0.76.0，給口令用，字幕不看這個）。 */
    val lastSyncNewUsers = ArrayList<String>()

    private fun commonPrefix(a: String, b: String): Int {
        val n = minOf(a.length, b.length)
        var i = 0
        while (i < n && a[i] == b[i]) i++
        return i
    }

    /**
     * 是不是同一段話：一模一樣，或是同一段話還在變長（短的是長的開頭）。
     * 不用「開頭很像」來認：兩段不同的話常常開頭一樣（「新版在聊天裡…」），會認錯。
     * 被改寫的字交給「清掉過期的尾巴」那一步處理。
     */
    private fun related(a: String, b: String): Boolean {
        if (a == b) return true
        val short = if (a.length <= b.length) a else b
        val long = if (a.length <= b.length) b else a
        return short.length >= 4 && long.startsWith(short)
    }

    /**
     * 把目前畫面上看到的段落併進紀錄。
     * 回傳：有沒有任何改變。
     */
    /** 上一次併進來時，畫面整個換成沒看過的字，而且判斷是「剛講出來的新話」不是換了對話。 */
    var lastSyncFresh = false
    /** 上一次併進來時，有幾段字是長在卡片上面、被當成新講的話。 */
    var lastSyncAboveFresh = 0
    private var lastSyncAt = 0L

    fun sync(screen: List<Block>, following: Boolean = false): Boolean {
        val r = syncInner(screen, following)
        val c = catchUp()
        return r || c
    }

    /**
     * 追進度。12-23 16:09 的紀錄：Claude 在聊天裡貼出一大篇文字報告（不是用講的），這裡照「講話的速度」一句一句慢慢放，
     * 一下子積了十幾段沒放；這段期間你又講了新的話、Claude 也回了，可是鏡片還在放前面那篇，
     * 「你說的那句」也停在好幾輪以前——看起來就是卡住。
     * 兩條規矩：
     * 1. 你講了新的一句，它前面還沒放完的就一次放完（那些已經是上一輪的事了）。
     * 2. 還沒放的字超過 MAX_BACKLOG，就只留最後面那一截慢慢放，更早的直接放完。
     */
    private fun catchUp(): Boolean {
        var changed = false
        val lastUser = entries.indexOfLast { it.user }
        for (i in 0 until lastUser) {
            val e = entries[i]
            if (e.shown < e.text.length) { e.shown = e.text.length; changed = true }
        }
        var pending = 0
        for (i in entries.indices.reversed()) {
            val e = entries[i]
            val left = e.text.length - e.shown
            if (left <= 0) continue
            if (pending >= MAX_BACKLOG) { e.shown = e.text.length; changed = true } else pending += left
        }
        return changed
    }

    private fun syncInner(screen: List<Block>, following: Boolean): Boolean {
        lastSyncReset = false
        lastSyncNewUser = false
        lastSyncNewUsers.clear()
        lastSyncFresh = false
        lastSyncAboveFresh = 0
        val nowMs = System.currentTimeMillis()
        val sinceLast = nowMs - lastSyncAt
        lastSyncAt = nowMs
        // Claude 在背後做事的時候，畫面最下面會釘著一顆「正在處理的那句話」，內容跟使用者前面講的那句一樣。
        // 它不是新講的話。留著的話，之後所有新的話都會被排到它前面，鏡片最下面就一直是它。
        // 同一個畫面上出現兩顆一樣的，後面那顆不要。
        val blocks = ArrayList<Block>()
        for (b in screen) {
            if (b.user && b.text.length >= PINNED_MIN && blocks.any { it.user && it.text == b.text }) continue
            blocks.add(b)
        }
        if (blocks.isEmpty()) return false
        if (entries.isEmpty()) {
            // 第一次看到畫面：上面都是已經講過的話，直接當成看過了，不重播
            for (b in blocks) entries.add(Entry(b.user, b.text, b.card, b.text.length))
            lastSyncReset = true
            return true
        }
        // 找一個定位點：畫面上最長、而且紀錄裡找得到的那一段（長的不容易重複）
        var anchorBlock = -1
        var anchorEntry = -1
        // 最後一段如果是使用者的話，可能就是那顆釘著的，不拿來定位（除非沒有別的可用）
        val lastIsUser = blocks.last().user
        val byLength = blocks.indices.sortedWith(
            compareBy<Int> { if (lastIsUser && it == blocks.size - 1) 1 else 0 }.thenByDescending { blocks[it].text.length }
        )
        for (bi in byLength) {
            val t = blocks[bi].text
            for (ei in entries.indices.reversed()) {
                if (entries[ei].user == blocks[bi].user && related(entries[ei].text, t)) {
                    anchorBlock = bi
                    anchorEntry = ei
                    break
                }
            }
            if (anchorBlock >= 0) break
        }
        if (anchorBlock < 0) {
            // 紀錄顯示：Claude 一口氣貼出一大段新的字，把原本認得的全擠出畫面，這裡就整份重來、
            // 把新的字都當成看過了，鏡片上那段話就直接跳到最後、前面沒放出來。
            // 所以：一直跟在最底下（口袋模式）、而且幾秒前才對過一次，就當成是新講的話，接在後面慢慢放。
            if (following && sinceLast < 6000L) {
                // 還沒放完的 Claude 段落多半就是這批新字的前身，拿掉免得重複
                while (entries.isNotEmpty() && !entries.last().user && entries.last().shown < entries.last().text.length) {
                    entries.removeAt(entries.size - 1)
                }
                for (b in blocks) entries.add(Entry(b.user, b.text, b.card, if (b.user) b.text.length else 0))
                lastSyncFresh = true
                return true
            }
            // 畫面上沒有一段是認得的：換了對話，或一口氣捲過頭。整份重來，不重播
            entries.clear()
            for (b in blocks) entries.add(Entry(b.user, b.text, b.card, b.text.length))
            lastSyncReset = true
            return true
        }
        var changed = false
        fun adopt(e: Entry, b: Block) {
            if (b.text != e.text) {
                // 以畫面上現在的字為準；已經放出來的部分只保留到還相同的地方
                val same = commonPrefix(e.text, b.text)
                if (e.shown > same && b.text.length < e.text.length) e.shown = same
                if (e.shown >= e.text.length && b.text.length > e.text.length) e.shown = e.text.length
                e.text = b.text
                if (e.shown > e.text.length) e.shown = e.text.length
                changed = true
            }
        }
        adopt(entries[anchorEntry], blocks[anchorBlock])
        // 定位點以上：往回對，對不到的是捲回去才看到的舊話，插進去並當成看過了
        var upper = anchorEntry
        var insertedAbove = 0
        for (bi in anchorBlock - 1 downTo 0) {
            val b = blocks[bi]
            var found = -1
            var j = upper - 1
            while (j >= 0 && j >= upper - 8) {
                if (entries[j].user == b.user && related(entries[j].text, b.text)) {
                    found = j
                    break
                }
                j--
            }
            if (found >= 0) {
                adopt(entries[found], b)
                upper = found
            } else if (entries.none { it.user == b.user && it.text == b.text }) {
                // 紀錄顯示：Claude 的回答下面常掛著一張卡片（文件、工具），卡片先出現，回答的字後來才長在它「上面」。
                // 以前一律把定位點上面認不得的字當成「捲回去才看到的舊話」，直接算看過，鏡片上就整段跳掉。
                // 現在：一直跟在最底下，而且這段字是插在「你最後一句話」之後（也就是這一輪的回答裡），就是新講的，慢慢放。
                val fresh = following && !b.user && upper > entries.indexOfLast { it.user }
                entries.add(upper, Entry(b.user, b.text, b.card, if (fresh) 0 else b.text.length))
                if (fresh) lastSyncAboveFresh++
                insertedAbove++
                changed = true
                // upper 維持指向剛插入的這一筆
            }
        }
        // 上面插入過幾筆，定位點的位置就往後移幾格
        var lower = anchorEntry + insertedAbove
        // 清掉過期尾巴時，那些尾巴裡「已經放出來給你看過」的字數。接著補進來的新字先扣掉這麼多，不重播。
        var credit = 0
        // 定位點以下：往後對，對不到的就是新的話
        for (bi in anchorBlock + 1 until blocks.size) {
            val b = blocks[bi]
            var found = -1
            var j = lower + 1
            while (j < entries.size && j <= lower + 8) {
                if (entries[j].user == b.user && related(entries[j].text, b.text)) {
                    found = j
                    break
                }
                j++
            }
            if (found >= 0) {
                adopt(entries[found], b)
                lower = found
            } else if (b.user && b.text.length >= PINNED_MIN &&
                entries.subList(maxOf(0, entries.size - 20), entries.size).any { it.user && it.text == b.text }
            ) {
                // 釘在最下面的那顆（前面已經記過同一句），跳過
                continue
            } else {
                // 紀錄尾巴上如果留著幾筆「現在畫面上已經沒有」的東西（講到一半被改寫的字、暫時出現的字），
                // 新的話就會被當成插在中間的舊話，鏡片上變成「字從中間冒出來」。
                // 所以：後面只剩少少幾筆、而且畫面上剩下的段落都對不到它們，就把那幾筆當成過期的清掉。
                // 12-23 的紀錄：Claude 邊講邊出現的那幾段字，講完之後會被 App 整批換成另一種寫法（字不一樣、段數也不一樣）。
                // 原本的那一整輪（你那句 + 六段回答，共 7 筆）就全部過期了。以前這裡最多只清 6 筆，7 筆就不清，
                // 結果之後所有新的話都被插在這 7 筆「前面」當成舊話，鏡片永遠停在那 7 筆上——這就是「字幕卡住」。
                // 現在：口袋模式（一直跟在對話最底下）時，畫面最下面就是最新的，紀錄裡排在它後面、畫面上又找不到的，
                // 不管幾筆都是過期的；不在口袋模式時保守一點，最多清 12 筆。
                val trailing = entries.size - (lower + 1)
                if (trailing in 1..(if (following) 60 else 12)) {
                    var anyVisible = false
                    for (rest in bi until blocks.size) {
                        for (k in lower + 1 until entries.size) {
                            if (entries[k].user == blocks[rest].user && related(entries[k].text, blocks[rest].text)) anyVisible = true
                        }
                    }
                    if (!anyVisible) {
                        while (entries.size > lower + 1) {
                            val gone = entries.removeAt(entries.size - 1)
                            if (!gone.user && !gone.card) credit += gone.shown.coerceAtMost(gone.text.length)
                        }
                        changed = true
                    }
                }
                val atEnd = lower + 1 == entries.size
                // 插在中間的是舊話；紀錄裡已經有一模一樣的就不要再插一次（免得越記越亂）
                if (!atEnd && entries.any { it.user == b.user && it.text == b.text }) continue
                // 接在最後面的才是新講的話，要一句一句放出來
                // 接在最後面的新字：如果是剛清掉的尾巴「換個寫法」又出現，前面已經看過的份量就不再重播
                var shown0 = if (atEnd) 0 else b.text.length
                if (atEnd && !b.user && !b.card && credit > 0) {
                    shown0 = minOf(b.text.length, credit)
                    credit -= shown0
                }
                entries.add(lower + 1, Entry(b.user, b.text, b.card, shown0))
                if (atEnd && b.user) { lastSyncNewUser = true; lastSyncNewUsers.add(b.text) }
                lower++
                changed = true
            }
        }
        while (entries.size > maxEntries) entries.removeAt(0)
        return changed
    }

    /** 還有沒有沒放出來的字。 */
    fun pending(): Boolean = entries.any { it.shown < it.text.length }

    /**
     * 再放出一句。回傳這一句大約要讀多久（毫秒）；0 代表沒有東西要放或不用等。
     * 使用者講的話和卡片一次放完，Claude 的話一句一句放。
     */
    fun revealNext(charsPerSecond: Int): Long {
        while (true) {
            val e = entries.firstOrNull { it.shown < it.text.length } ?: return 0L
            if (e.user || e.card || charsPerSecond <= 0) {
                e.shown = e.text.length
                continue
            }
            var to = e.shown
            while (to < e.text.length && ENDS.indexOf(e.text[to]) < 0) to++
            while (to < e.text.length && ENDS.indexOf(e.text[to]) >= 0) to++
            val length = to - e.shown
            e.shown = to
            return (length * 1000L / charsPerSecond).coerceIn(600L, 12_000L)
        }
    }

    /** 全部放出來（使用者開口講話時，Claude 剩下沒放的就不用再慢慢放了）。 */
    fun revealAll() {
        for (e in entries) e.shown = e.text.length
    }

    /**
     * 排出鏡片上要顯示的字：從最新的往回取整句，取到放不下為止。
     * back = 往回翻了幾句（0 是最新）。
     */
    fun render(capacity: Int, back: Int, cardMark: String, userMark: String, breakCost: Int = 0): String {
        // 每一句：屬於哪一筆、是不是那一筆的開頭
        class Piece(val entry: Int, val first: Boolean, val text: String)
        val pieces = ArrayList<Piece>()
        for ((ei, e) in entries.withIndex()) {
            if (e.shown <= 0) break
            val visible = e.text.substring(0, e.shown.coerceAtMost(e.text.length))
            var from = 0
            var first = true
            while (from < visible.length) {
                var to = from
                while (to < visible.length && ENDS.indexOf(visible[to]) < 0) to++
                while (to < visible.length && ENDS.indexOf(visible[to]) >= 0) to++
                val s = visible.substring(from, to).trim()
                if (s.isNotEmpty()) {
                    pieces.add(Piece(ei, first, s))
                    first = false
                }
                from = to
            }
            if (e.shown < e.text.length) break
        }
        if (pieces.isEmpty()) return ""
        val end = (pieces.size - back).coerceIn(1, pieces.size)
        var start = end
        var used = 0
        while (start > 0) {
            val p = pieces[start - 1]
            // 換一段話就要換行，最後一行沒填滿的空位也算進去，才不會塞超過鏡片放得下的量
            val cost = p.text.length + 1 + (if (p.first) breakCost else 0)
            if (used > 0 && used + cost > capacity) break
            used += cost
            start--
        }
        val sb = StringBuilder()
        var lastEntry = -1
        for (i in start until end) {
            val p = pieces[i]
            if (p.entry != lastEntry) {
                if (sb.isNotEmpty()) sb.append('\n')
                val e = entries[p.entry]
                if (e.user) sb.append(userMark) else if (e.card) sb.append(cardMark)
                lastEntry = p.entry
            }
            sb.append(p.text)
        }
        return if (sb.length > capacity + 20) "…" + sb.substring(sb.length - capacity) else sb.toString()
    }

    /**
     * 「一問一答」的排法用：回傳（使用者最近講的那一句，Claude 在那之後回的話）。
     * Claude 的話太長放不下時，留最後面（最新）的那幾句。還沒放出來的字不算。
     */
    fun renderTurn(capacity: Int, cardMark: String): Pair<String, String> {
        var u = -1
        for ((i, e) in entries.withIndex()) {
            if (e.shown <= 0) break
            if (e.user) u = i
        }
        val user = if (u >= 0) entries[u].text.trim() else ""
        var answer = answerAfter(u, entries.size, capacity, cardMark)
        if (answer.isEmpty() && u > 0) {
            // 你剛講完、Claude 還沒開始回：先把上一輪的回答留在畫面上，等新的回答出來再換掉。
            // （不然你一開口，或是回音被當成你在講話，Claude 的字就整片不見。）
            var end = u
            while (end > 0 && entries[end - 1].user) end--          // 連續幾句都是你講的，往前跳過
            var p = end - 1
            while (p >= 0 && !entries[p].user) p--                  // 上一輪回答的前一句（你上一次講的）
            if (end - 1 > p) answer = answerAfter(p, end, capacity, cardMark)
        }
        return Pair(user, answer)
    }

    /**
     * 診斷用：只講「結構」，不含任何對話內容。
     * 共幾筆、最後一句使用者的話在第幾筆、它後面有幾筆 Claude 的話、
     * 有沒有哪一筆「一個字都還沒放出來」把後面全部擋住（有的話是第幾筆、多長、是誰講的）。
     */
    fun debugTurn(): String {
        var u = -1
        var jam = -1
        for ((i, e) in entries.withIndex()) {
            if (e.shown <= 0) { jam = i; break }
            if (e.user) u = i
        }
        var lastUser = -1
        for (i in entries.indices.reversed()) if (entries[i].user) { lastUser = i; break }
        val after = if (u >= 0) entries.size - 1 - u else entries.size
        val sb = StringBuilder("共 ${entries.size} 筆，拿來當「你最近那句」的是第 ${u + 1} 筆，真正最後一句你講的是第 ${lastUser + 1} 筆，它後面還有 $after 筆")
        if (jam >= 0) {
            val e = entries[jam]
            sb.append("；第 ${jam + 1} 筆擋住了（${if (e.user) "你" else "Claude"}，長 ${e.text.length}，放出 ${e.shown}）")
        }
        val tail = entries.takeLast(6).joinToString(" ") { (if (it.user) "你" else "C") + it.text.length + "/" + it.shown }
        sb.append("；最後幾筆（誰 長度/放出）：").append(tail)
        return sb.toString()
    }

    /** 把第 from 筆之後、第 until 筆之前的 Claude 的話排成文字；放不下時留最後面的幾句。 */
    private fun answerAfter(from: Int, until: Int, capacity: Int, cardMark: String): String {
        val pieces = ArrayList<String>()   // 每一句；一段話的開頭前面帶一個換行記號
        for (i in (from + 1) until until) {
            val e = entries[i]
            if (e.shown <= 0) break
            if (e.user) continue
            val visible = e.text.substring(0, e.shown.coerceAtMost(e.text.length))
            var pos = 0
            var first = true
            while (pos < visible.length) {
                var to = pos
                while (to < visible.length && ENDS.indexOf(visible[to]) < 0) to++
                while (to < visible.length && ENDS.indexOf(visible[to]) >= 0) to++
                val t = visible.substring(pos, to).trim()
                if (t.isNotEmpty()) {
                    pieces.add((if (first) "\n" + (if (e.card) cardMark else "") else "") + t)
                    first = false
                }
                pos = to
            }
            if (e.shown < e.text.length) break
        }
        var start = pieces.size
        var used = 0
        while (start > 0) {
            val cost = pieces[start - 1].length + 1
            if (used > 0 && used + cost > capacity) break
            used += cost
            start--
        }
        val sb = StringBuilder()
        for (i in start until pieces.size) sb.append(pieces[i])
        return sb.toString().trim('\n', ' ')
    }

    /** 目前放出來的總句數（往回翻的時候用來算上限）。 */
    fun shownSentences(): Int {
        var n = 0
        for (e in entries) {
            if (e.shown <= 0) break
            val visible = e.text.substring(0, e.shown.coerceAtMost(e.text.length))
            var from = 0
            while (from < visible.length) {
                var to = from
                while (to < visible.length && ENDS.indexOf(visible[to]) < 0) to++
                while (to < visible.length && ENDS.indexOf(visible[to]) >= 0) to++
                if (visible.substring(from, to).isNotBlank()) n++
                from = to
            }
            if (e.shown < e.text.length) break
        }
        return n
    }

    companion object {
        private const val ENDS = "。！？!?\n"
        private const val PINNED_MIN = 10
        private const val MAX_BACKLOG = 200
    }
}
