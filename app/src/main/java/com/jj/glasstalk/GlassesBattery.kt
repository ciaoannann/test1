package com.jj.glasstalk

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager

/**
 * 眼鏡電量。Hi Rokid 不提供，所以改跟手機要：
 * 眼鏡在手機上也是一個藍牙耳機（Glasses_xxxx），手機的藍牙設定裡看得到它的電量。
 * 兩個來源：
 *  1. 手機廣播「藍牙裝置電量變了」
 *  2. 直接問手機那個裝置現在幾趴（這個是非公開的做法，有些手機不讓問，問不到就只靠 1）
 * 只讀名字像眼鏡的那個裝置的電量，別的藍牙裝置不碰。
 */
object GlassesBattery {
    private const val ACTION_LEVEL = "android.bluetooth.device.action.BATTERY_LEVEL_CHANGED"
    private const val EXTRA_LEVEL = "android.bluetooth.device.extra.BATTERY_LEVEL"

    private var app: Context? = null
    @Volatile private var level: Int? = null
    private var lastAsk = 0L
    private var registered = false
    private var lastNote = ""

    private fun note(s: String) {
        if (s != lastNote) {
            lastNote = s
            DiagLog.add("電量", s)
        }
    }

    fun init(context: Context) {
        app = context.applicationContext
    }

    fun hasPermission(): Boolean =
        app?.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun looksLikeGlasses(name: String?): Boolean {
        val n = (name ?: "").lowercase()
        return n.contains("glasses") || n.contains("rokid")
    }

    private val receiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(c: Context?, i: Intent?) {
            try {
                val dev: BluetoothDevice? = i?.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                val v = i?.getIntExtra(EXTRA_LEVEL, -1) ?: -1
                if (dev != null && looksLikeGlasses(dev.name) && v in 0..100) {
                    level = v
                    note("手機通知眼鏡電量 $v%")
                }
            } catch (e: Exception) {
                note("收電量通知出錯：${e.javaClass.simpleName}")
            }
        }
    }

    // ───────── 準的來源：用 root 讀 Hi Rokid 寫在系統紀錄裡的那行 ─────────
    // Hi Rokid 每一分半左右會寫一行 {"level":64,"isCharging":false}（探測 App 在這支手機上看到的）。
    // 只取這兩個數值，那幾行其他的內容不讀、不存、不寫進診斷紀錄。

    private val reLevel = Regex("\"(?:level|batteryLevel)\":(\\d{1,3})")
    private val reCharging = Regex("\"isCharging\":(true|false)")
    private val reStamp = Regex("^\\s*(\\d{9,11})\\.\\d+\\s")

    @Volatile private var rootLevel: Int? = null
    @Volatile private var rootCharging = false
    @Volatile private var rootAt = 0L          // 那一行是什麼時候寫的
    @Volatile private var rootRunning = false
    private var rootTriedAt = 0L
    private const val ROOT_FRESH_MS = 15 * 60_000L
    private const val ROOT_RETRY_MS = 2 * 60_000L

    private fun ensureRootReader() {
        if (rootRunning) return
        val now = System.currentTimeMillis()
        if (rootTriedAt != 0L && now - rootTriedAt < ROOT_RETRY_MS) return
        rootTriedAt = now
        rootRunning = true
        Thread {
            var lines = 0
            try {
                // 只收 CxrController 這個標籤的行；先倒出手機裡還留著的舊紀錄，再一直等新的
                val p = ProcessBuilder("su", "-c", "logcat -v epoch -s CxrController:I").redirectErrorStream(true).start()
                note("root：開始讀 Hi Rokid 的電量紀錄")
                var stamp = 0L
                p.inputStream.bufferedReader().forEachLine { line ->
                    lines++
                    reStamp.find(line)?.let { stamp = it.groupValues[1].toLong() * 1000L }
                    if (line.contains("isCharging")) {
                        val lv = reLevel.find(line)?.groupValues?.get(1)?.toIntOrNull()
                        val ch = reCharging.find(line)?.groupValues?.get(1)
                        if (lv != null && lv in 0..100 && ch != null) {
                            rootLevel = lv
                            rootCharging = ch == "true"
                            rootAt = if (stamp > 0) stamp else System.currentTimeMillis()
                        }
                    }
                }
                p.waitFor()
            } catch (e: Exception) {
                note("root：讀不起來（${e.javaClass.simpleName}），這台可能沒有 su 或權限被拒絕")
            }
            rootRunning = false
            note("root：電量紀錄的讀取結束了（讀到 $lines 行），兩分鐘後再試")
        }.apply { isDaemon = true; name = "glasses-battery-root" }.start()
    }

    /** 給鏡片用：電量數字（退回藍牙時前面多一個問號）和有沒有在充電。完全不知道就是 null。 */
    class State(val num: String, val charging: Boolean) {
        val text: String get() = "$num%"
    }

    fun state(): State? {
        if (Prefs.rootBattery) {
            ensureRootReader()
            val lv = rootLevel
            if (lv != null && System.currentTimeMillis() - rootAt < ROOT_FRESH_MS) {
                note2("來源：Hi Rokid 的紀錄")
                return State("$lv", rootCharging)
            }
        }
        val bt = current() ?: return null
        note2(if (Prefs.rootBattery) "來源：藍牙（Hi Rokid 的紀錄超過 15 分鐘沒有新的）" else "來源：藍牙")
        return State(if (Prefs.rootBattery) "?$bt" else "$bt", false)
    }

    private var lastSource = ""
    private fun note2(s: String) {
        if (s != lastSource) {
            lastSource = s
            DiagLog.add("電量", s)
        }
    }

    /** 現在的眼鏡電量；不知道就是 null。每分鐘最多問手機一次。 */
    @SuppressLint("MissingPermission")
    fun current(): Int? {
        val c = app ?: return level
        if (!hasPermission()) {
            note("還沒有「附近裝置」權限，讀不到眼鏡電量（開一次 GlassTalk 主畫面會問）")
            return null
        }
        if (!registered) {
            try {
                c.registerReceiver(receiver, IntentFilter(ACTION_LEVEL), Context.RECEIVER_EXPORTED)
                registered = true
            } catch (e: Exception) {
                note("登記電量通知失敗：${e.javaClass.simpleName}")
            }
        }
        val now = System.currentTimeMillis()
        if (now - lastAsk < 60_000L) return level
        lastAsk = now
        try {
            val adapter = (c.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
            val devs = adapter?.bondedDevices?.filter { looksLikeGlasses(it.name) } ?: emptyList()
            if (devs.isEmpty()) {
                note("配對過的藍牙裝置裡找不到名字像眼鏡的")
                return level
            }
            var got: Int? = null
            var err = ""
            for (d in devs) {
                try {
                    val v = BluetoothDevice::class.java.getMethod("getBatteryLevel").invoke(d) as Int
                    if (v in 0..100) got = v
                } catch (e: Exception) {
                    err = (e.cause ?: e).javaClass.simpleName
                }
            }
            if (got != null) {
                level = got
                note("問手機：眼鏡電量 $got%")
            } else {
                // 眼鏡沒連上的時候手機會回 -1，這時舊的數字不準，先不顯示
                if (err.isEmpty()) level = null
                note(if (err.isEmpty()) "問手機：目前沒有眼鏡電量（眼鏡可能沒連上）" else "手機不讓直接問電量（$err），改等手機通知")
            }
        } catch (e: Exception) {
            note("問電量出錯：${e.javaClass.simpleName}")
        }
        return level
    }
}
