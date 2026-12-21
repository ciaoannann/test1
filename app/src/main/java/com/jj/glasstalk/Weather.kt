package com.jj.glasstalk

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * 現在的天氣（溫度和一個小符號），給鏡片上時間旁邊那一格用。
 * 資料來源是 Open-Meteo（免費、不用帳號）。送出去的只有一組經緯度，沒有別的：
 * 開了「跟著位置走」就是手機的大概位置（取到小數兩位，約一公里），沒開就是設定裡填的那組。
 * 位置不寫進診斷紀錄。
 */
object Weather {
    @Volatile private var text = ""
    @Volatile private var fetchedAt = 0L
    @Volatile private var fetching = false
    @Volatile private var lastPlace = ""

    private var app: Context? = null
    private var locatedAt = 0L
    private var lastLocNote = ""

    fun init(context: Context) {
        app = context.applicationContext
    }

    private fun locNote(s: String) {
        if (s != lastLocNote) {
            lastLocNote = s
            DiagLog.add("天氣", s)
        }
    }

    private fun usePosition(l: Location) {
        val p = String.format(java.util.Locale.US, "%.2f,%.2f", l.latitude, l.longitude)
        if (p != Prefs.weatherAutoPlace) {
            Prefs.weatherAutoPlace = p
            locNote("位置：換了一個地方，天氣會跟著重抓")
            lastLocNote = ""
        }
    }

    /** 每 10 分鐘最多看一次手機的大概位置。拿不到就沿用上一次的。 */
    @SuppressLint("MissingPermission")
    fun refreshLocation() {
        val c = app ?: return
        val now = System.currentTimeMillis()
        if (now - locatedAt < 10 * 60_000L) return
        locatedAt = now
        if (c.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            locNote("位置：還沒有定位權限，先用設定裡填的地點")
            return
        }
        try {
            val lm = c.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            var best: Location? = null
            for (prov in lm.getProviders(true)) {
                val l = try { lm.getLastKnownLocation(prov) } catch (e: Exception) { null } ?: continue
                if (best == null || l.time > best!!.time) best = l
            }
            val b = best
            if (b != null) usePosition(b)
            if (b == null || now - b.time > 60 * 60_000L) {
                // 手機手上沒有新的位置，請它定一次（只用基地台 / Wi-Fi 的大概位置，不開 GPS）
                if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                    lm.getCurrentLocation(LocationManager.NETWORK_PROVIDER, null, c.mainExecutor) { l ->
                        if (l != null) usePosition(l) else locNote("位置：手機這次沒給位置（在背景可能要把定位權限改成「一律允許」）")
                    }
                } else if (b == null) {
                    locNote("位置：手機的定位沒開，先用設定裡填的地點")
                }
            } else {
                locNote("位置：有拿到手機的大概位置")
            }
        } catch (e: Exception) {
            locNote("位置：拿不到（${e.javaClass.simpleName}）")
        }
    }

    private fun place(): String {
        if (!Prefs.weatherAuto) return Prefs.weatherPlace
        refreshLocation()
        return Prefs.weatherAutoPlace.ifEmpty { Prefs.weatherPlace }
    }

    /** 回傳像「☁ 14°」的字；還沒抓到就回空字串。需要時會在背景去抓，不會卡住畫面。 */
    fun current(): String {
        val place = place()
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
