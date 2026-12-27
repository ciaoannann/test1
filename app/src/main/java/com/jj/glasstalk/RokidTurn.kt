package com.jj.glasstalk

import android.os.Handler
import android.os.Looper

/**
 * 0.74.0：人在 Claude 這邊，喊「Hi Rokid」把 Rokid 自己的助理叫醒 → 鏡片自動讓給它，它講完再自己拿回來。
 *
 * JJ 12-26 12:05：在 Claude 這邊叫它一樣會醒，聽得到聲音，可是看不到畫面，因為鏡片被我們蓋住。
 * 規則照他 10:54 定的：從 Claude 這邊開始的，用完自動回來；他自己說「去 Rokid 那邊」或連點三下過去的，不自動回來。
 * 所以這裡只管「自己讓出去的那一次」（mine）。中間他自己連點三下、或說「回 Claude」，就照他的，這裡放手。
 *
 * 什麼時候算用完：助理結束了，而且沒有接著開別的東西（講電話、拍照、導航、翻譯…），再等幾秒確定。
 * 叫它打電話的話，會等到電話講完。
 */
object RokidTurn {
    private const val AFTER_EXIT_MS = 3_500L     // 助理結束後，等一下看它有沒有接著開別的
    private const val AFTER_BUSY_MS = 5_000L     // 別的東西（像電話）結束後。12-26 10:36 量到：選號碼的畫面收掉到電話接通，中間空了 1.6 秒
    private const val NO_NEWS_MS = 90_000L       // 一直沒收到「結束」的保險

    private val main = Handler(Looper.getMainLooper())

    /** 把鏡片讓出去／拿回來。回傳有沒有真的做。由 MirrorService 接上。 */
    var leave: () -> Boolean = { false }
    var back: () -> Boolean = { false }
    /** 手機現在是不是在響鈴或講電話。 */
    var onPhone: () -> Boolean = { false }

    var mine = false
        private set
    private var wokeAt = 0L
    private var exitAt = 0L
    private var busyAt = 0L
    private var newsAt = 0L
    private var scenes = ""
    private var seq = 0

    private fun now() = System.currentTimeMillis()

    /** 助理醒了。 */
    fun woke() {
        newsAt = now()
        exitAt = 0L
        if (mine) return
        if (!leave()) return
        mine = true
        wokeAt = now()
        busyAt = 0L
        DiagLog.add("Rokid 助理", "在 Claude 這邊被叫醒：鏡片讓給它，用完自己拿回來")
        tick(++seq)
    }

    /** 助理結束了。 */
    fun exited() {
        newsAt = now()
        if (mine && exitAt == 0L) exitAt = now()
    }

    /** 眼鏡說現在開著哪些功能（空的＝沒有）。 */
    fun scenes(s: String) {
        scenes = s.trim()
        newsAt = now()
    }

    /** 鏡片被別的原因切換了（JJ 自己連點三下、說「回 Claude」）：這一次就不歸這裡管了。 */
    fun handsOff() {
        if (!mine) return
        mine = false
        seq++
        DiagLog.add("Rokid 助理", "鏡片已經用別的方式切換，不用再自動拿回來")
    }

    /** 助理剛被叫醒（十秒內），鏡片是自動讓開的。 */
    fun justWoke() = mine && now() - wokeAt < 10_000L

    /** 0.86.1：他說的是「去 Rokid 那邊」，助理只是順便被叫醒的 → 他自己要過去，就留在那邊，不自動拿回來。 */
    fun stay() {
        if (!mine) return
        mine = false
        seq++
        DiagLog.add("Rokid 助理", "你說的是「去 Rokid 那邊」，就留在這邊，不自動回來（回來：連點三下，或說「Hey Claude」）")
    }

    // 我們自己的畫面、音樂這些不算「還在用」
    private fun sceneBusy() = scenes.isNotEmpty() && Regex("[A-Za-z]+Running").findAll(scenes).any { it.value !in IGNORE }
    private val IGNORE = setOf("customViewRunning", "thirdAppRunning", "aiAssistRunning", "musicWordRunning", "accessibilityRunning", "autoSyncMediaFileRunning", "customInstructRunning")

    private fun tick(my: Int) {
        if (my != seq || !mine) return
        val t = now()
        if (sceneBusy() || onPhone()) { busyAt = t; newsAt = t }
        val done = when {
            busyAt != 0L && busyAt >= exitAt -> t - busyAt > AFTER_BUSY_MS && (exitAt != 0L || t - busyAt > 15_000L)
            exitAt != 0L -> t - exitAt > AFTER_EXIT_MS
            else -> false
        }
        val lost = !done && exitAt == 0L && t - newsAt > NO_NEWS_MS
        if (done || lost) {
            mine = false
            seq++
            val ok = back()
            DiagLog.add("Rokid 助理", (if (lost) "一直沒收到它結束的通知，" else "用完了，") + (if (ok) "鏡片拿回來" else "鏡片已經回來了") + "（這次 ${(t - wokeAt) / 1000} 秒" + (if (busyAt != 0L) "，中間有開別的功能" else "") + "）")
            return
        }
        main.postDelayed({ tick(my) }, 500L)
    }
}
