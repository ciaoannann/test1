package com.jj.glasstalk

import org.json.JSONArray
import org.json.JSONObject

/**
 * 「鏡片卡」：Claude 在文字回覆裡寫的一行給眼鏡看的資料。GlassTalk 在通話畫面上讀到這一行，
 * 就不把它當字幕，改交給眼鏡上的小幫手畫成卡片（12-24 驗過：文字回覆的每一段會完整出現在通話畫面上，符號也在）。
 *
 * 格式故意不用 JSON（怕引號、星號被 Claude App 的排版改掉），用斜線分欄：
 *   鏡片卡/天氣/地點/圖示/溫度/天氣狀況/高低溫/降雨/D:週五,rain,16,14;週六,cloud,17,14
 *   鏡片卡/天氣/地點/圖示/溫度/天氣狀況/高低溫/降雨/H:9時,17,20;12時,19,40
 * 圖示只有 sun、cloud、rain、partly 四種。D＝未來幾天（週幾,圖示,高溫,低溫），H＝今天每幾小時（幾時,溫度,降雨機率）。
 * 看不懂就回 null，那一行照樣不當字幕（免得一串怪字跑上鏡片）。
 */
object LensCard {
    const val PREFIX = "鏡片卡/"

    fun isMarker(text: String) = text.startsWith(PREFIX)

    /** 回傳小幫手看得懂的 {"wx":…} 裡面那個 wx；格式不對回 null。 */
    fun parse(text: String): JSONObject? {
        try {
            // 從最後面的「/D:」或「/H:」往回切，前面的欄位裡就算多了斜線（例如高低溫寫成 24° / 20°）也看得懂
            val t = text.trim()
            val cut = maxOf(t.lastIndexOf("/D:"), t.lastIndexOf("/H:"))
            if (cut < 0) return null
            val f = t.substring(0, cut).split('/').map { it.trim() }
            if (f.size < 8 || f[0] != "鏡片卡" || f[1] != "天氣") return null
            val wx = JSONObject()
                .put("place", f[2]).put("icon", f[3]).put("temp", f[4]).put("cond", f[5])
                .put("range", f.subList(6, f.size - 1).joinToString(" / ")).put("rain", f[f.size - 1])
            val rest = t.substring(cut + 1)
            val items = rest.substring(2).split(';').map { it.trim() }.filter { it.isNotEmpty() }
            if (rest.startsWith("D:")) {
                val arr = JSONArray()
                for (it in items) {
                    val p = it.split(',').map { s -> s.trim() }
                    if (p.size < 4) return null
                    arr.put(JSONObject().put("d", p[0]).put("icon", p[1]).put("hi", deg(p[2])).put("lo", deg(p[3])))
                }
                if (arr.length() == 0) return null
                wx.put("days", arr)
            } else if (rest.startsWith("H:")) {
                val arr = JSONArray()
                for (it in items) {
                    val p = it.split(',').map { s -> s.trim() }
                    if (p.size < 3) return null
                    val t = p[1].filter { c -> c.isDigit() || c == '-' || c == '.' }.toDoubleOrNull() ?: return null
                    val r = p[2].filter { c -> c.isDigit() || c == '.' }.toDoubleOrNull() ?: 0.0
                    arr.put(JSONObject().put("h", p[0]).put("t", t).put("rain", r))
                }
                if (arr.length() < 2) return null
                wx.put("hours", arr)
            } else return null
            return wx
        } catch (_: Throwable) {
            return null
        }
    }

    private fun deg(s: String) = if (s.endsWith("°")) s else "$s°"
}
