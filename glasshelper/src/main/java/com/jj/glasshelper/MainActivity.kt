package com.jj.glasshelper

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.net.NetworkInterface

/**
 * 裝在 Rokid 眼鏡上的小幫手。眼鏡本身沒有入口可以進安卓的設定，
 * 這個 App 只做一件事：列幾個項目，選了就打開眼鏡系統裡對應的設定頁。
 * 它自己不改任何設定，也不連網路。
 * 操作：鏡腳觸控板前後滑＝上下移動，點一下＝進去。
 */
class MainActivity : Activity() {

    private val green = Color.rgb(0, 255, 0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(24, 16, 24, 16)
        }
        // 先看眼鏡現在的狀態：開發者選項如果本來就開著，就不用去點版本號
        fun g(key: String): String = try {
            when (Settings.Global.getInt(contentResolver, key, -1)) { 1 -> "開"; 0 -> "關"; else -> "不明" }
        } catch (e: Exception) { "讀不到" }
        val dev = g("development_settings_enabled")
        col.addView(TextView(this).apply {
            text = "設定小幫手　位址 " + ip() + "\n開發者選項：$dev　USB 偵錯：${g("adb_enabled")}　無線調試：${g("adb_wifi_enabled")}"
            setTextColor(green)
            textSize = 13f
        })
        val settingsPkg = "com.android.settings"
        val items = ArrayList<Pair<String, Intent>>()
        if (dev == "開") {
            items.add("★ 開發者選項已經開著，直接選這個（進去開「無線調試」）" to Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
        }
        items.addAll(listOf(
            // 直接跳到無線調試那一頁的幾種走法，各家系統不一樣，打不開會寫出來
            "A 無線調試（直達 1）" to Intent("android.settings.ADB_WIFI_SETTINGS"),
            "B 無線調試（直達 2）" to Intent().setComponent(ComponentName(settingsPkg, "$settingsPkg.Settings\$WirelessDebuggingActivity")),
            "C 開發者選項" to Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
            "D 關於裝置（找「版本號」連點 7 次；滑不到就用 Hi Rokid 的遙控）" to Intent(Settings.ACTION_DEVICE_INFO_SETTINGS),
            "E 全部設定" to Intent(Settings.ACTION_SETTINGS),
            "F WiFi 設定" to Intent(Settings.ACTION_WIFI_SETTINGS),
        ))
        var first: TextView? = null
        for ((label, intent) in items) {
            val t = TextView(this).apply {
                text = label
                textSize = 16f
                setTextColor(green)
                gravity = Gravity.START
                setPadding(16, 8, 16, 8)
                isFocusable = true
                isFocusableInTouchMode = true
                isClickable = true
                setOnFocusChangeListener { v, has ->
                    // 選到的那一行反白，才看得出現在在哪
                    v.setBackgroundColor(if (has) green else Color.BLACK)
                    (v as TextView).setTextColor(if (has) Color.BLACK else green)
                }
                setOnClickListener {
                    try {
                        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (e: Exception) {
                        text = "$label\n　打不開：${e.javaClass.simpleName}"
                    }
                }
            }
            if (first == null) first = t
            col.addView(t, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        setContentView(ScrollView(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(col)
        })
        first?.requestFocus()
    }

    private fun ip(): String = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { it.inetAddresses.toList() }
            .mapNotNull { it.hostAddress }
            .firstOrNull { Regex("^\\d+\\.\\d+\\.\\d+\\.\\d+$").matches(it) && !it.startsWith("127.") } ?: "沒有連 WiFi"
    } catch (e: Exception) {
        "看不到"
    }
}
