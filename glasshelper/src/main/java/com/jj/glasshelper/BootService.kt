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

    /** 敲敲看自己的這個埠有沒有人聽。只連得上就好，不送任何東西。 */
    private fun knock(port: Int): Boolean = try {
        java.net.Socket().use { it.connect(java.net.InetSocketAddress("127.0.0.1", port), 1500); true }
    } catch (_: Exception) { false }

    /** 跟手機上的 GlassTalk 說一聲（寫進它的紀錄），還沒連上就回 false，下次再說。 */
    private fun tell(s: String): Boolean {
        val l = HelperService.running?.lens ?: return false
        if (!l.connected()) return false
        l.send("NOTE $s")
        return true
    }

    /** 小幫手自己前幾次是怎麼結束的（系統記的：當掉、被強制停止、更新…），開起來的時候跟手機說一次。 */
    private fun lastEnds(): String = try {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val f = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
        am.getHistoricalProcessExitReasons(packageName, 0, 4).joinToString("; ") { "${f.format(Date(it.timestamp))} reason=${it.reason} ${(it.description ?: "").take(40)}" }
    } catch (_: Throwable) { "" }

    private fun getprop(k: String): String = try {
        val p = Runtime.getRuntime().exec(arrayOf("getprop", k))
        p.inputStream.bufferedReader().use { it.readText().trim() }
    } catch (_: Exception) { "" }

    /** 用區域網路的服務探索找自己的無線偵錯連線埠（讀系統屬性讀不到的時候的備案）。 */
    private var nsdL: NsdManager.DiscoveryListener? = null

    private fun startNsd() {
        try {
            val nsd = getSystemService(Context.NSD_SERVICE) as NsdManager
            nsdL?.let { try { nsd.stopServiceDiscovery(it) } catch (_: Exception) {} }
            val l = object : NsdManager.DiscoveryListener {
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
            }
            nsdL = l
            nsd.discoverServices("_adb-tls-connect._tcp", NsdManager.PROTOCOL_DNS_SD, l)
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
        var deadAt = 0L      // 從什麼時候開始沒人應（0 = 有人應）
        var fixes = 0
        var okPort = 0       // 上次敲得開的埠
        var skip = 0
        var told = ""
        var goneAt = 0L      // 小幫手的無障礙服務從什麼時候開始不見
        var revived = 0
        var ends = lastEnds()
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
                    } else if (HelperService.running == null) {
                        // 名單裡有、服務卻不在（當掉過的無障礙服務，系統不會自己叫回來）：滿 30 秒就關掉再開一次，最多三次
                        val t = android.os.SystemClock.elapsedRealtime()
                        if (goneAt == 0L) goneAt = t
                        else if (t - goneAt > 30_000L && revived < 3) {
                            revived++; goneAt = 0L
                            log("無障礙開著、服務卻不在，關掉再開（第 $revived 次）")
                            Settings.Secure.putString(contentResolver, "enabled_accessibility_services", cur.split(':').filter { ComponentName.unflattenFromString(it)?.flattenToString() != me }.joinToString(":"))
                            Thread.sleep(1500)
                            Settings.Secure.putString(contentResolver, "enabled_accessibility_services", cur)
                        }
                    } else { goneAt = 0L; revived = 0 }
                }
                val port = getprop("service.adb.tls.port").toIntOrNull()?.takeIf { it > 0 } ?: nsdPort
                // 0.36.1：設定寫著「開」，不代表門真的開著。在 Hi Rokid 把眼鏡的 ADB 調試關掉再打開，偵錯程式會重新起來，
                // 舊的埠就沒人聽了，這裡卻還一直報舊的。所以自己敲敲看；一直沒人應，就關掉再打開一次，換新的埠。
                val on2 = Settings.Global.getInt(contentResolver, "adb_wifi_enabled", 0)
                // 敲得開之後，一分鐘左右敲一次就好；埠換了就馬上敲
                val open = if (port > 0 && port == okPort && skip > 0) { skip--; true } else {
                    val k = port > 0 && knock(port)
                    okPort = if (k) port else 0
                    skip = if (k) 3 else 0
                    k
                }
                val now = android.os.SystemClock.elapsedRealtime()
                if (open) { deadAt = 0L; fixes = 0 } else if (!wifi) { deadAt = 0L; fixes = 0 } else if (on2 == 1 && deadAt == 0L) deadAt = now
                // 剛打開的時候要等一下才找得到埠，所以沒人應滿 40 秒才動手；最多三次，還是不行就不再試（等 Wi-Fi 斷了再連上才重算）
                if (write && wifi && on2 == 1 && deadAt > 0L && now - deadAt >= 40_000L && fixes < 3) {
                    fixes++
                    deadAt = 0L
                    log("無線偵錯寫著開，可是埠 $port 沒人應，關掉再打開（第 $fixes 次）")
                    tell("adb port $port dead, reopening ($fixes)")
                    Settings.Global.putInt(contentResolver, "adb_wifi_enabled", 0)
                    Thread.sleep(2000)
                    nsdPort = 0
                    Settings.Global.putInt(contentResolver, "adb_wifi_enabled", 1)
                    Thread.sleep(3000)
                    startNsd()
                    n++
                    continue
                }
                val state = "wifi=$wifi 無線偵錯=$on2 埠=$port 有人應=$open 權限=$write"
                if (state != told && tell("adb on=$on2 port=$port open=$open wifi=$wifi write=$write")) told = state
                if (ends.isNotEmpty() && tell("last ends: $ends")) ends = ""
                if (n % 30 == 0) lastLine = ""
                log(state)
                if (open && wifi) {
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
