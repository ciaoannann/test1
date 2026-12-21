package com.jj.glasstalk

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * 現在的天氣（溫度和一個小符號），給鏡片上時間旁邊那一格用。
 * 資料來源是 Open-Meteo（免費、不用帳號）。送出去的只有設定裡填的那組經緯度，沒有別的。
 */
object Weather {
    @Volatile private var text = ""
    @Volatile private var fetchedAt = 0L
    @Volatile private var fetching = false
    @Volatile private var lastPlace = ""

    /** 回傳像「☁ 14°」的字；還沒抓到就回空字串。需要時會在背景去抓，不會卡住畫面。 */
    fun current(): String {
        val place = Prefs.weatherPlace
        val now = System.currentTimeMillis()
        val stale = now - fetchedAt > 20 * 60_000L || place != lastPlace
        if (stale && !fetching) fetch(place)
        return if (place == lastPlace) text else ""
    }

    private fun fetch(place: String) {
        val parts = place.split(",").map { it.trim() }
        val lat = parts.getOrNull(0)?.toDoubleOrNull()
        val lon = parts.getOrNull(1)?.toDoubleOrNull()
        if (lat == null || lon == null || lat !in -90.0..90.0 || lon !in -180.0..180.0) {
            DiagLog.add("天氣", "設定裡的經緯度看不懂，不抓天氣")
            fetchedAt = System.currentTimeMillis()
            lastPlace = place
            text = ""
            return
        }
        fetching = true
        thread(name = "weather") {
            try {
                val url = URL(
                    "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
                        "&current=temperature_2m,weather_code"
                )
                val conn = url.openConnection() as HttpURLConnection
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                val cur = JSONObject(body).getJSONObject("current")
                val temp = Math.round(cur.getDouble("temperature_2m")).toInt()
                val code = cur.getInt("weather_code")
                text = "${symbol(code)} $temp°"
                lastPlace = place
                DiagLog.add("天氣", "抓到天氣：代碼 $code，$temp 度")
            } catch (t: Throwable) {
                DiagLog.add("天氣", "抓天氣失敗：${t.javaClass.simpleName}")
                if (place != lastPlace) {
                    text = ""
                    lastPlace = place
                }
            } finally {
                // 失敗也記時間，20 分鐘後才再試，不要一直重試耗電
                fetchedAt = System.currentTimeMillis()
                fetching = false
            }
        }
    }

    /** WMO 天氣代碼換成鏡片上確定畫得出來的那幾個符號。 */
    private fun symbol(code: Int): String = when (code) {
        0, 1 -> "☀"
        2, 3, 45, 48 -> "☁"
        in 71..77, 85, 86 -> "❄"
        else -> "☂"
    }
}
