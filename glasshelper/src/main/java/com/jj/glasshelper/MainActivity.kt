package com.jj.glasshelper

import android.app.Activity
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
    }

    // 0.37.2：12-27 10:59 小幫手整個不見，重開機也沒回來。Rokid 的規矩（ThirdAppScene.directCloseScene）：
    // 換別的畫面時，凡是在眼鏡上打開過、還留在工作清單裡的外來 App，一律強制停止；被強制停止的 App 開機也不會被叫起來。
    // 所以這個畫面一離開就把自己從工作清單拿掉，Rokid 就找不到它、不會把整個小幫手一起關掉。
    override fun onStop() {
        super.onStop()
        try { finishAndRemoveTask() } catch (_: Throwable) {}
    }

    // 打開這個畫面＝把小幫手叫回來：開機服務會把無障礙開回來，不用再重開機。
    override fun onStart() {
        super.onStart()
        try { startForegroundService(Intent(this, BootService::class.java)) } catch (_: Throwable) {}
    }

    // 每次回到小幫手都重畫，最上面的狀態和「上次」才會是新的
    override fun onResume() {
        super.onResume()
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
        val svc = HelperService.running != null
        val last = getSharedPreferences("helper", MODE_PRIVATE).getString("last", "") ?: ""
        col.addView(TextView(this).apply {
            text = "自動幫手：" + (if (svc) "已開" else "還沒開（先做 1）") + (if (last.isNotEmpty()) "\n上次：$last" else "")
            setTextColor(green)
            textSize = 13f
        })
        val items = ArrayList<Pair<String, Intent>>()
        val AUTO = "com.jj.glasshelper.AUTO"
        if (!svc) {
            items.add("1 打開無障礙設定（找「設定小幫手」，把它打開，按允許）" to Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        items.addAll(listOf(
            "2 自動：去關於手機，幫我捲到版本號點 8 次" to Intent(Settings.ACTION_DEVICE_INFO_SETTINGS).putExtra(AUTO, "build"),
            "3 自動：去開發者選項，幫我打開無線調試" to Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).putExtra(AUTO, "wdbg"),
            "★ 自動：打開配對碼畫面（無線偵錯已經開了才用）" to Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).putExtra(AUTO, "pair"),
            "4 開發者選項（自己操作）" to Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
            "5 關於手機（自己操作）" to Intent(Settings.ACTION_DEVICE_INFO_SETTINGS),
            "6 無障礙設定" to Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
            "7 全部設定" to Intent(Settings.ACTION_SETTINGS),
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
                        intent.getStringExtra("com.jj.glasshelper.AUTO")?.let { HelperService.arm(it) }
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
