package com.jj.glasshelper

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.IBinder
import android.provider.Settings
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 眼鏡一開機就把下面那個服務叫起來。 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        try {
            context.startForegroundService(Intent(context, BootService::class.java))
        } catch (_: Exception) {
        }
    }
}

/**
 * 眼鏡開機後自己把該開的開回來，你就不用每次重開機都手動弄：
 * 1. 無線偵錯：眼鏡每次重開機都會把它關掉。這裡看到它關著、而且已經連上 Wi-Fi，就把它打開。
 * 2. 小幫手自己的無障礙（鏡腿按鍵靠它）：重開機後也會被關掉，一樣開回來。
 * 3. 無線偵錯每次開的連線埠都不一樣：查到新的埠，就報給手機上的 GlassTalk（跟鏡腿按鍵走同一條區域網路的路）。
 *
 * 第 1、2 項要「改系統設定」的權限，一般 App 拿不到，要由手機上的 Rokid 探測用無線偵錯給一次（之後一直有效）。
 * 沒拿到權限的話，這裡只報連線埠，不改任何設定。
 * 過程寫在 /sdcard/Android/data/com.jj.glasshelper/files/boot.log。
 */
class BootService : Service() {

    @Volatile private var running = false
    @Volatile private var nsdPort = 0
    private var lastLine = ""

    private fun log(s: String) {
        if (s == lastLine) return
        lastLine = s
        try {
            val f = File(getExternalFilesDir(null), "boot.log")
            if (f.length() > 60_000) f.delete()
            f.appendText(SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date()) + " " + s + "\n")
        } catch (_: Exception) {
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(NotificationChannel("boot", "開機自動設定", NotificationManager.IMPORTANCE_MIN))
            startForeground(8, Notification.Builder(this, "boot")
                .setContentTitle("設定小幫手：顧著無線偵錯")
                .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
                .build())
        } catch (e: Exception) {
            log("startForeground failed: ${e.javaClass.simpleName} ${e.message}")
        }
        if (!running) {
            running = true
            Thread { loop() }.apply { isDaemon = true; name = "helper-boot"; start() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        super.onDestroy()
    }

    private fun canWrite() = checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") == PackageManager.PERMISSION_GRANTED

    private fun wifiUp(): Boolean = try {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
    } catch (_: Exception) { false }

    private fun getprop(k: String): String = try {
        val p = Runtime.getRuntime().exec(arrayOf("getprop", k))
        p.inputStream.bufferedReader().use { it.readText().trim() }
    } catch (_: Exception) { "" }

    /** 用區域網路的服務探索找自己的無線偵錯連線埠（讀系統屬性讀不到的時候的備案）。 */
    private fun startNsd() {
        try {
            val nsd = getSystemService(Context.NSD_SERVICE) as NsdManager
            nsd.discoverServices("_adb-tls-connect._tcp", NsdManager.PROTOCOL_DNS_SD, object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(t: String?) {}
                override fun onDiscoveryStopped(t: String?) {}
                override fun onStartDiscoveryFailed(t: String?, e: Int) { log("nsd start failed $e") }
                override fun onStopDiscoveryFailed(t: String?, e: Int) {}
                override fun onServiceLost(s: NsdServiceInfo?) {}
                override fun onServiceFound(s: NsdServiceInfo?) {
                    try {
                        nsd.resolveService(s, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(si: NsdServiceInfo?, e: Int) {}
                            override fun onServiceResolved(si: NsdServiceInfo?) {
                                val host = si?.host?.hostAddress ?: return
                                if (myAddrs().contains(host)) { nsdPort = si.port; log("nsd: 自己的無線偵錯埠 ${si.port}") }
                            }
                        })
                    } catch (_: Exception) {
                    }
                }
            })
        } catch (e: Exception) {
            log("nsd failed: ${e.javaClass.simpleName}")
        }
    }

    private fun myAddrs(): Set<String> {
        val out = HashSet<String>()
        try {
            for (ni in java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces()))
                for (a in java.util.Collections.list(ni.inetAddresses)) if (a is Inet4Address) a.hostAddress?.let { out.add(it) }
        } catch (_: Exception) {
        }
        return out
    }

    private fun targets(): Set<InetAddress> {
        val t = LinkedHashSet<InetAddress>()
        try {
            for (ni in java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) ia.broadcast?.let { t.add(it) }
            }
        } catch (_: Exception) {
        }
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            for (n in cm.allNetworks) {
                val lp = cm.getLinkProperties(n) ?: continue
                for (r in lp.routes) {
                    val g = r.gateway
                    if (r.isDefaultRoute && g is Inet4Address && !g.isAnyLocalAddress) t.add(g)
                }
            }
        } catch (_: Exception) {
        }
        return t
    }

    private fun loop() {
        log("開始（有改設定的權限=${canWrite()}）")
        startNsd()
        var sock: DatagramSocket? = null
        var n = 0
        while (running) {
            try {
                val write = canWrite()
                val wifi = wifiUp()
                if (write) {
                    // 無線偵錯：關著、而且 Wi-Fi 連上了，就打開。（沒連 Wi-Fi 時開了系統也會自己關回去，所以等連上再開）
                    val on = Settings.Global.getInt(contentResolver, "adb_wifi_enabled", 0)
                    if (on == 0 && wifi) {
                        Settings.Global.putInt(contentResolver, "adb_wifi_enabled", 1)
                        log("無線偵錯關著，已打開")
                    }
                    // 小幫手自己的無障礙：不在名單裡就加回去
                    val me = ComponentName(this, HelperService::class.java).flattenToString()
                    val cur = Settings.Secure.getString(contentResolver, "enabled_accessibility_services") ?: ""
                    if (!cur.split(':').any { ComponentName.unflattenFromString(it)?.flattenToString() == me }) {
                        Settings.Secure.putString(contentResolver, "enabled_accessibility_services", if (cur.isBlank()) me else "$cur:$me")
                        Settings.Secure.putInt(contentResolver, "accessibility_enabled", 1)
                        log("無障礙被關掉了，已開回來")
                    }
                }
                val port = getprop("service.adb.tls.port").toIntOrNull()?.takeIf { it > 0 } ?: nsdPort
                val state = "wifi=$wifi 無線偵錯=${Settings.Global.getInt(contentResolver, "adb_wifi_enabled", 0)} 埠=$port 權限=$write"
                if (n % 30 == 0) lastLine = ""
                log(state)
                if (port > 0 && wifi) {
                    if (sock == null || sock.isClosed) sock = DatagramSocket().apply { broadcast = true }
                    val b = "GT1 P $port".toByteArray()
                    // 47812 是手機上的 GlassTalk 在聽，47813 是 Rokid 探測在聽（探測開著的時候）
                    for (t in targets()) for (pt in intArrayOf(47812, 47813)) try { sock.send(DatagramPacket(b, b.size, t, pt)) } catch (_: Exception) {}
                }
            } catch (e: Exception) {
                log("loop: ${e.javaClass.simpleName} ${e.message}")
            }
            n++
            // 剛開機那兩分鐘查勤一點，之後慢慢來
            try { Thread.sleep(if (n < 24) 5000L else 15000L) } catch (_: InterruptedException) { break }
        }
    }
}
