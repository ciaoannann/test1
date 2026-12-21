package com.jj.rokidprobe

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.ContentValues
import android.content.Intent
import android.graphics.BitmapFactory
import android.provider.MediaStore
import android.widget.ImageView
import dadb.AdbKeyPair
import dadb.Dadb
import java.io.File
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.net.InetSocketAddress
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * 用 root 去看 Hi Rokid 自己存了哪些跟眼鏡電量、充電有關的資料。
 * 只看、不改。報告裡放的是：檔案名稱和大小、設定檔的欄位名稱、
 * 字眼裡帶 battery / charge 的那幾行、以及 Hi Rokid 寫到系統紀錄裡帶這些字眼的行。
 * 其他欄位的內容（帳號、登入憑證之類）不會抄進報告。
 */
class MainActivity : Activity() {

    private lateinit var out: TextView
    private lateinit var btnRun: Button
    private var report = ""

    private val script = """
P=com.rokid.sprite.global.aiapp
D=/data/data/${'$'}P
K='batter|charg'
echo "== 身分（要看到 uid=0 才是 root）=="
id | cut -c1-24
echo
echo "== Hi Rokid 的資料夾 =="
ls -la ${'$'}D 2>&1 | head -40
for s in shared_prefs files databases mmkv; do
  [ -e ${'$'}D/${'$'}s ] || continue
  echo
  echo "== ${'$'}s 裡的檔案 =="
  ls -laR ${'$'}D/${'$'}s 2>&1 | head -150
done
echo
echo "== 設定檔的欄位名稱（只有名稱，沒有內容）=="
for f in ${'$'}D/shared_prefs/*.xml; do
  [ -f "${'$'}f" ] || continue
  echo "-- ${'$'}{f##*/}"
  grep -o 'name="[^"]*"' "${'$'}f" | cut -c1-80 | head -80
done
echo
echo "== 設定檔裡帶 battery / charge 的整行 =="
grep -iE "${'$'}K" ${'$'}D/shared_prefs/*.xml 2>/dev/null | cut -c1-240 | head -40
echo
echo "== 其他檔案裡出現的 battery / charge 字眼（只有字眼）=="
find ${'$'}D -type f -size -8192k 2>/dev/null | grep -v '/shared_prefs/' | grep -vE '/(cache|code_cache|lib|app_webview|app_textures)/' | head -400 | while read f; do
  r=${'$'}(grep -a -o -iE "[A-Za-z_.]{0,24}(${'$'}K)[A-Za-z_]{0,24}" "${'$'}f" 2>/dev/null | sort -u | head -12 | tr '\n' ' ')
  [ -n "${'$'}r" ] && echo "${'$'}{f#${'$'}D/}: ${'$'}r"
done
echo
echo "== Hi Rokid 正在跑的程序 =="
ps -A 2>/dev/null | grep -i rokid | awk '{print ${'$'}2, ${'$'}NF}'
echo
echo "== Hi Rokid 寫到系統紀錄裡、帶電量/充電字眼的行 =="
for pid in ${'$'}(ps -A 2>/dev/null | grep -i rokid | awk '{print ${'$'}2}'); do
  logcat -d --pid=${'$'}pid -t 6000 2>/dev/null | grep -iE "${'$'}K|电量|充电|電量|充電" | cut -c1-260 | tail -40
done
echo
echo "== 手機藍牙知道的電量 =="
dumpsys bluetooth_manager 2>/dev/null | grep -iE "${'$'}K" | sed -E 's/([0-9A-Fa-f]{2}:){4}/XX:XX:XX:XX:/g' | cut -c1-200 | head -30
echo
echo "== 結束 =="
""".trimIndent()

    // 第二種探測：眼鏡用 WiFi 跟手機連著的時候，看它在網路上是誰、偵錯的門有沒有開
    private val netScript = """
P=com.rokid.sprite.global.aiapp
echo "== 手機現在的網路介面 =="
ip -4 addr 2>/dev/null | grep -E "^[0-9]+:|inet " | cut -c1-120
echo
echo "== 路由 =="
ip route 2>/dev/null | cut -c1-120 | head -20
echo
echo "== 同一個網路上看得到的裝置（NEIGH）=="
ip -4 neigh 2>/dev/null | sed -E 's/([0-9A-Fa-f]{2}:){4}/XX:XX:XX:XX:/g' | head -40
echo
echo "== 連在手機熱點上的裝置（名稱）=="
dumpsys tethering 2>/dev/null | grep -iE "hostname|client|downstream" | sed -E 's/([0-9A-Fa-f]{2}:){4}/XX:XX:XX:XX:/g' | cut -c1-200 | head -20
dumpsys wifi 2>/dev/null | grep -iE "WifiClient|mConnectedClients|SoftApInfo|softap.*client" | sed -E 's/([0-9A-Fa-f]{2}:){4}/XX:XX:XX:XX:/g' | cut -c1-200 | head -12
echo
echo "== 誰有回應（PING，每台等 1 秒）=="
for ip in ${'$'}(ip -4 neigh 2>/dev/null | awk '{print ${'$'}1}' | head -16); do
  if ping -c 1 -W 1 ${'$'}ip >/dev/null 2>&1; then echo "${'$'}ip 有回應"; else echo "${'$'}ip 沒回應"; fi
done
echo
echo "== WiFi 直連（P2P）狀態 =="
dumpsys wifip2p 2>/dev/null | grep -iE "groupFormed|isGroupOwner|mNetworkInfo|interface:|deviceName|GO:|Client:|curState" | sed -E 's/([0-9A-Fa-f]{2}:){4}/XX:XX:XX:XX:/g' | cut -c1-200 | head -30
echo
echo "== Hi Rokid 紀錄裡跟 WiFi 連線有關的行（含密碼字眼的行不收）=="
for pid in ${'$'}(ps -A 2>/dev/null | grep -i rokid | grep -v rokidprobe | awk '{print ${'$'}2}'); do
  logcat -d --pid=${'$'}pid -t 8000 2>/dev/null | grep -iE "wifi|p2p|hotspot|softap|adb|debug" | grep -viE "pass|psk|pwd|secret|token|key" | sed -E 's/([0-9A-Fa-f]{2}:){4}/XX:XX:XX:XX:/g' | cut -c1-220 | tail -40
done
echo
echo "== 結束 =="
""".trimIndent()

    private fun runSu(sc: String, seconds: Long): String = try {
        val p = ProcessBuilder("su").redirectErrorStream(true).start()
        p.outputStream.use { it.write((sc + "\nexit\n").toByteArray()) }
        val sb = StringBuilder()
        val reader = Thread {
            try {
                p.inputStream.bufferedReader().forEachLine { if (sb.length < 200_000) sb.append(it).append('\n') }
            } catch (_: Exception) {
            }
        }
        reader.start()
        if (!p.waitFor(seconds, TimeUnit.SECONDS)) {
            p.destroy()
            sb.append("\n（超過 $seconds 秒，先停下來）\n")
        }
        reader.join(2000)
        if (sb.isBlank()) "沒有拿到任何內容。可能是 root 權限被拒絕了。\n" else sb.toString()
    } catch (e: Exception) {
        "跑不起來：${e.javaClass.simpleName}\n"
    }

    private fun knock(ip: String, port: Int): String = try {
        Socket().use { it.connect(InetSocketAddress(ip, port), 700) }
        "開著"
    } catch (e: java.net.ConnectException) {
        "關著"
    } catch (e: java.net.SocketTimeoutException) {
        "沒回應"
    } catch (e: Exception) {
        e.javaClass.simpleName
    }

    /** 用系統的服務搜尋，找有沒有裝置在廣播「我可以無線偵錯」。 */
    private fun findAdbServices(sb: StringBuilder) {
        val nsd = getSystemService(Context.NSD_SERVICE) as NsdManager
        val found = java.util.Collections.synchronizedList(ArrayList<String>())
        val listeners = ArrayList<NsdManager.DiscoveryListener>()
        for (type in listOf("_adb-tls-connect._tcp", "_adb-tls-pairing._tcp", "_adb._tcp")) {
            val l = object : NsdManager.DiscoveryListener {
                override fun onStartDiscoveryFailed(t: String?, e: Int) { found.add("$type：搜尋開不起來（$e）") }
                override fun onStopDiscoveryFailed(t: String?, e: Int) {}
                override fun onDiscoveryStarted(t: String?) {}
                override fun onDiscoveryStopped(t: String?) {}
                override fun onServiceFound(i: NsdServiceInfo) { found.add("$type：找到 ${i.serviceName}") }
                override fun onServiceLost(i: NsdServiceInfo) {}
            }
            try {
                nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, l)
                listeners.add(l)
            } catch (e: Exception) {
                found.add("$type：${e.javaClass.simpleName}")
            }
        }
        Thread.sleep(6000)
        for (l in listeners) try { nsd.stopServiceDiscovery(l) } catch (_: Exception) {}
        sb.append("== 有沒有裝置在廣播無線偵錯（找 6 秒）==\n")
        if (found.isEmpty()) sb.append("沒有找到\n") else found.distinct().forEach { sb.append(it).append('\n') }
        sb.append('\n')
    }

    /** 對一台有回應的裝置，把常見範圍的埠掃一遍，看它到底開了哪些門。只做連線測試，不送資料。 */
    private fun scanPorts(ip: String): List<Int> {
        val ports = (1..10000) + (30000..49999)
        val open = java.util.Collections.synchronizedList(ArrayList<Int>())
        val pool = java.util.concurrent.Executors.newFixedThreadPool(256)
        for (p in ports) pool.execute {
            try {
                Socket().use { it.connect(InetSocketAddress(ip, p), 600) }
                open.add(p)
            } catch (_: Exception) {
            }
        }
        pool.shutdown()
        pool.awaitTermination(150, TimeUnit.SECONDS)
        pool.shutdownNow()
        return open.sorted()
    }

    /**
     * 眼鏡也可能是連到家裡的 WiFi（跟手機同一台分享器）。那邊手機不會自己知道它的位址，
     * 所以把同一個網段的每個位址都敲一下 5555 這一個門。只敲這一個門，不掃別的。
     */
    private fun sweep5555(): List<String> {
        val my = try {
            java.net.NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.name == "wlan0" }
                .flatMap { it.inetAddresses.toList() }
                .map { it.hostAddress ?: "" }
                .firstOrNull { Regex("^\\d+\\.\\d+\\.\\d+\\.\\d+$").matches(it) }
        } catch (e: Exception) { null } ?: return emptyList()
        val isLocal = my.startsWith("192.168.") || my.startsWith("10.") || Regex("^172\\.(1[6-9]|2\\d|3[01])\\.").containsMatchIn(my)
        if (!isLocal) return emptyList()
        val prefix = my.substringBeforeLast('.')
        val open = java.util.Collections.synchronizedList(ArrayList<String>())
        val pool = java.util.concurrent.Executors.newFixedThreadPool(128)
        for (i in 1..254) {
            val ip = "$prefix.$i"
            if (ip == my) continue
            pool.execute {
                try {
                    Socket().use { it.connect(InetSocketAddress(ip, 5555), 500) }
                    open.add(ip)
                } catch (_: Exception) {
                }
            }
        }
        pool.shutdown()
        pool.awaitTermination(20, TimeUnit.SECONDS)
        pool.shutdownNow()
        return open.toList()
    }

    private var shot: ImageView? = null

    /**
     * 5555 開著的話，真的連進去看一下：眼鏡是什麼系統、螢幕多大、電量，並截一張鏡片畫面。
     * 全部只讀不改。截圖存到手機相簿的 Pictures/RokidProbe，不會自動寄出去。
     */
    private fun adbProbe(ip: String, sb: StringBuilder) {
        sb.append("== 連進 $ip:5555 看看 ==\n")
        val worker = Thread {
            try {
                val priv = File(filesDir, "adbkey")
                val pub = File(filesDir, "adbkey.pub")
                if (!priv.exists() || !pub.exists()) AdbKeyPair.generate(priv, pub)
                val key = AdbKeyPair.read(priv, pub)
                Dadb.create(ip, 5555, key).use { d ->
                    fun sh(label: String, cmd: String, max: Int = 600) {
                        val o = try { d.shell(cmd).allOutput.trim() } catch (e: Exception) { "（失敗：${e.javaClass.simpleName}）" }
                        sb.append("$label：${o.take(max)}\n")
                    }
                    val who = try {
                        d.shell("getprop ro.product.manufacturer; getprop ro.product.brand; getprop ro.product.model; getprop ro.product.name").allOutput
                    } catch (e: Exception) { "" }
                    if (!who.contains("rokid", true) && !who.contains("glass", true) && !who.contains("sprite", true)) {
                        sb.append("這台不是 Rokid 眼鏡（它說自己是：${who.trim().replace('\n', ' ').take(80)}），不繼續，什麼都沒動。\n")
                        return@use
                    }
                    sh("型號", "getprop ro.product.model")
                    sh("系統版本", "getprop ro.build.version.release; getprop ro.build.version.sdk")
                    sh("韌體", "getprop ro.build.display.id")
                    sh("身分", "id | cut -c1-40")
                    sh("螢幕大小", "wm size; wm density")
                    sh("電量", "dumpsys battery | grep -E 'level|status|AC powered|USB powered'")
                    sh("裝了哪些 Rokid 程式", "pm list packages | grep -i -E 'rokid|sprite' | head -40", 1500)
                    sh("程式總數", "pm list packages | wc -l")
                    sh("現在最上面的畫面", "dumpsys activity activities | grep -E 'mResumedActivity|topResumedActivity' | head -3")
                    sh("相機資料夾（只看有哪些資料夾）", "ls /sdcard/DCIM 2>&1 | head -10")
                    sh("能不能截圖", "which screencap; which screenrecord")
                    try {
                        val bytes = d.open("exec:screencap -p").use { it.source.readByteArray() }
                        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        if (bmp == null) {
                            sb.append("截圖：拿到 ${bytes.size} 位元組，但不是看得懂的圖\n")
                        } else {
                            val name = "lens-" + SimpleDateFormat("MMdd-HHmmss", Locale.US).format(Date()) + ".png"
                            val v = ContentValues().apply {
                                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/RokidProbe")
                            }
                            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v)
                            if (uri != null) contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                            sb.append("截圖：成功，${bmp.width}×${bmp.height}，存到相簿 Pictures/RokidProbe/$name\n")
                            runOnUiThread { shot?.setImageBitmap(bmp) }
                        }
                    } catch (e: Exception) {
                        sb.append("截圖：失敗（${e.javaClass.simpleName} ${(e.message ?: "").take(80)}）\n")
                    }
                }
            } catch (e: Exception) {
                sb.append("連不進去：${e.javaClass.simpleName} ${(e.message ?: "").take(120)}\n")
                sb.append("如果鏡片上有跳出「要不要允許偵錯」之類的畫面，請允許之後再按一次。\n")
            }
        }
        worker.start()
        worker.join(40_000)
        if (worker.isAlive) {
            sb.append("等了 40 秒還沒好。眼鏡可能在等你在鏡片上按允許，允許之後再按一次。\n")
            worker.interrupt()
        }
        sb.append('\n')
    }

    /**
     * 守著等：眼鏡連上手機熱點只有二三十秒，用手按來不及，所以這裡每秒看一次，
     * 一看到熱點上出現活的裝置就立刻去敲門。最多守 3 分鐘。
     */
    private fun runWatch() {
        btnRun.isEnabled = false
        out.text = "守著等眼鏡連上（最多 3 分鐘）。現在去 Hi Rokid 讓眼鏡用 WiFi 連線…"
        Thread {
            val sb = StringBuilder()
            val t0 = System.currentTimeMillis()
            fun at() = "+" + (System.currentTimeMillis() - t0) / 1000 + "秒"
            val scanned = HashSet<String>()
            var seenAny = false
            var done = false
            var rounds = 0
            while (!done && System.currentTimeMillis() - t0 < 180_000L) {
                rounds++
                if (rounds % 20 == 1) {
                    val home = sweep5555()
                    if (home.isNotEmpty()) {
                        seenAny = true
                        sb.append("${at()} 家裡 WiFi 上 5555 開著的：${home.joinToString(", ")}\n")
                        for (ip in home.take(3)) adbProbe(ip, sb)
                        done = true
                        break
                    }
                }
                val neigh = runSu("ip -4 neigh show", 5)
                val live = Regex("(?m)^(\\d+\\.\\d+\\.\\d+\\.\\d+) dev (\\S+) lladdr \\S+ (\\S+)").findAll(neigh)
                    .filter { it.groupValues[2] != "wlan0" && it.groupValues[3] != "FAILED" }
                    .map { it.groupValues[1] }.toList()
                for (ip in live) {
                    val k = knock(ip, 5555)
                    if (k == "沒回應") continue
                    if (!seenAny) {
                        seenAny = true
                        runOnUiThread { out.text = "看到 $ip 了，正在敲門…" }
                    }
                    sb.append("${at()} $ip 活著，5555 $k\n")
                    if (k == "開著") {
                        adbProbe(ip, sb)
                        done = true
                        break
                    }
                    if (scanned.add(ip)) {
                        val found = scanPorts(ip)
                        sb.append("${at()} $ip 開著的埠：" + (if (found.isEmpty()) "一個都沒有" else found.joinToString(", ")) + "\n")
                    }
                }
                if (!done) Thread.sleep(700)
            }
            if (!seenAny) sb.append("守了 3 分鐘（看了 $rounds 次），手機熱點上沒有出現活的裝置，家裡 WiFi 上也沒有裝置開著 5555。\n")
            else if (!done) sb.append("有看到裝置，可是 5555 沒開，所以沒連進去。\n")
            val stamp = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date())
            report = "Rokid 探測報告（守著等）$stamp\n\n$sb"
            runOnUiThread {
                out.text = report
                btnRun.isEnabled = true
            }
        }.start()
    }

    private fun runNet() {
        btnRun.isEnabled = false
        out.text = "正在找眼鏡的 WiFi 門，大概半分鐘；找到有回應的裝置會再多一兩分鐘…"
        Thread {
            val sb = StringBuilder()
            val base = runSu(netScript, 60)
            sb.append(base).append('\n')
            // 候選：同網路上看得到的裝置和預設閘道。只碰區域網路的位址。
            val ips = LinkedHashSet<String>()
            Regex("(?m)^(\\d+\\.\\d+\\.\\d+\\.\\d+) dev (\\S+)").findAll(base).forEach { ips.add(it.groupValues[1]) }
            Regex("via (\\d+\\.\\d+\\.\\d+\\.\\d+)").findAll(base).forEach { ips.add(it.groupValues[1]) }
            val local = ips.filter { it.startsWith("192.168.") || it.startsWith("10.") || Regex("^172\\.(1[6-9]|2\\d|3[01])\\.").containsMatchIn(it) }.take(12)
            sb.append("== 敲門（5555 是偵錯常用的埠）==\n")
            if (local.isEmpty()) sb.append("網路上沒有看到別的裝置。眼鏡可能還沒用 WiFi 連上手機。\n")
            val open = ArrayList<String>()
            for (ip in local) {
                val res = listOf(5555, 5037, 8080, 80).map { it to knock(ip, it) }
                if (res.first().second == "開著") open.add(ip)
                sb.append("$ip → " + res.joinToString("  ") { "${it.first} ${it.second}" } + "\n")
            }
            sb.append('\n')
            runOnUiThread { out.text = "正在家裡的 WiFi 上找有沒有裝置開著 5555…" }
            val home = sweep5555()
            sb.append("== 家裡 WiFi 這一段，5555 開著的裝置 ==\n" + (if (home.isEmpty()) "沒有\n" else home.joinToString("\n") + "\n") + "\n")
            open.addAll(home.filter { it !in open })
            if (open.isEmpty()) sb.append("沒有哪個裝置的 5555 是開著的，這次不連進去。\n\n")
            // 有回應、又不是家裡路由器的裝置，才值得把門整排掃一遍
            // 只掃手機熱點那一邊的裝置（眼鏡是連到手機熱點上的），家裡 WiFi 上的其他東西不碰
            val hotspotSide = Regex("(?m)^(\\d+\\.\\d+\\.\\d+\\.\\d+) dev (\\S+)").findAll(base)
                .filter { it.groupValues[2] != "wlan0" }.map { it.groupValues[1] }.toSet()
            val gateways = Regex("via (\\d+\\.\\d+\\.\\d+\\.\\d+)").findAll(base).map { it.groupValues[1] }.toSet()
            val alive = Regex("(?m)^(\\d+\\.\\d+\\.\\d+\\.\\d+) 有回應").findAll(base).map { it.groupValues[1] }
                .filter { it !in gateways && !it.endsWith(".1") && it in local && it in hotspotSide }.toList().take(3)
            sb.append("== 整排掃門（1–10000 和 30000–49999）==\n")
            if (alive.isEmpty()) sb.append("沒有裝置回應 PING，不掃。眼鏡這時候多半不在 WiFi 上。\n")
            for (ip in alive) {
                runOnUiThread { out.text = "$ip 有回應，正在把它的門掃一遍，大概一分鐘…" }
                val found = scanPorts(ip)
                sb.append("$ip 開著的埠：" + (if (found.isEmpty()) "一個都沒有" else found.joinToString(", ")) + "\n")
            }
            sb.append('\n')
            for (ip in open.take(2)) {
                runOnUiThread { out.text = "找到開著的門（$ip），正在連進去…如果鏡片跳出要不要允許，請允許。" }
                adbProbe(ip, sb)
            }
            try { findAdbServices(sb) } catch (e: Exception) { sb.append("服務搜尋出錯：${e.javaClass.simpleName}\n") }
            val stamp = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date())
            report = "Rokid 探測報告（WiFi）$stamp\n\n$sb"
            runOnUiThread {
                out.text = report
                btnRun.isEnabled = true
            }
        }.start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
        }
        root.addView(TextView(this).apply {
            text = "Rokid 探測\n\n用 root 看 Hi Rokid 存了哪些跟眼鏡電量、充電有關的資料。只看不改。\n" +
                "請做兩次：一次眼鏡沒在充電，一次眼鏡插著充電。兩次都寄出，比一比就知道哪一項是充電狀態。\n" +
                "按下去之後，手機會問要不要給 root 權限，請允許。"
            textSize = 15f
        })
        btnRun = Button(this).apply {
            text = "開始找（電量 / 充電資料）"
            setOnClickListener { run() }
        }
        root.addView(btnRun, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(Button(this).apply {
            text = "找眼鏡的 WiFi 門，開著就連進去截圖"
            setOnClickListener { runNet() }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(Button(this).apply {
            text = "守著等眼鏡連上，一連上就敲門（3 分鐘）"
            setOnClickListener { runWatch() }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(Button(this).apply {
            text = "用 Gmail 把報告寄給自己"
            setOnClickListener { send(false) }
            setOnLongClickListener { send(true); true }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        shot = ImageView(this).apply { adjustViewBounds = true }
        out = TextView(this).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(shot, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(out)
        }
        root.addView(ScrollView(this).apply { addView(inner) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    private fun run() {
        btnRun.isEnabled = false
        out.text = "正在找，大概十幾秒…"
        Thread {
            val text = try {
                val p = ProcessBuilder("su").redirectErrorStream(true).start()
                p.outputStream.use { it.write((script + "\nexit\n").toByteArray()) }
                val sb = StringBuilder()
                val reader = Thread {
                    try {
                        p.inputStream.bufferedReader().forEachLine { if (sb.length < 200_000) sb.append(it).append('\n') }
                    } catch (_: Exception) {
                    }
                }
                reader.start()
                if (!p.waitFor(90, TimeUnit.SECONDS)) {
                    p.destroy()
                    sb.append("\n（超過 90 秒，先停下來，以上是找到的部分）\n")
                }
                reader.join(2000)
                if (sb.isBlank()) "沒有拿到任何內容。可能是 root 權限被拒絕了。" else sb.toString()
            } catch (e: Exception) {
                "跑不起來：${e.javaClass.simpleName} ${e.message}\n這台手機可能沒有 su，或是 root 權限沒有給這個 App。"
            }
            val stamp = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date())
            report = "Rokid 探測報告 $stamp\n\n$text"
            runOnUiThread {
                out.text = report
                btnRun.isEnabled = true
            }
        }.start()
    }

    private fun send(askAgain: Boolean) {
        if (report.isEmpty()) {
            Toast.makeText(this, "先按「開始找」", Toast.LENGTH_SHORT).show()
            return
        }
        val prefs = getSharedPreferences("probe", MODE_PRIVATE)
        val saved = prefs.getString("email", "") ?: ""
        if (saved.isEmpty() || askAgain) {
            val input = EditText(this).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
                setText(saved)
                hint = "你自己的 Gmail"
            }
            AlertDialog.Builder(this)
                .setTitle("報告要寄到哪個信箱？")
                .setMessage("填你自己的信箱，只會記在這支手機裡。之後要改，長按寄信那顆按鈕。")
                .setView(input)
                .setPositiveButton("好") { _, _ ->
                    val a = input.text.toString().trim()
                    if (a.contains("@")) {
                        prefs.edit().putString("email", a).apply()
                        mail(a)
                    }
                }
                .setNegativeButton("取消", null)
                .show()
            return
        }
        mail(saved)
    }

    private fun mail(to: String) {
        val i = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_EMAIL, arrayOf(to))
            putExtra(Intent.EXTRA_SUBJECT, report.lineSequence().first())
            putExtra(Intent.EXTRA_TEXT, report.take(180_000))
            setPackage("com.google.android.gm")
        }
        try {
            startActivity(i)
        } catch (e: Exception) {
            i.setPackage(null)
            startActivity(Intent.createChooser(i, "寄出報告"))
        }
    }
}
