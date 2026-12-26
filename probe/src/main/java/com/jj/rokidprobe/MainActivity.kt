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
    @Volatile private var testRunning = false
    // 這次測試截到的鏡片圖：寄報告時一起附上去，Claude 才能自己看，不用再請使用者另外傳
    private val shotUris = java.util.concurrent.CopyOnWriteArrayList<android.net.Uri>()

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

    /** 對一台裝置把一段範圍的埠敲一遍，看它開了哪些門。只做連線測試，不送資料。 */
    private fun scanPorts(ip: String, ports: List<Int> = (1..10000) + (30000..49999), timeoutMs: Int = 600): List<Int> {
        val open = java.util.Collections.synchronizedList(ArrayList<Int>())
        val pool = java.util.concurrent.Executors.newFixedThreadPool(256)
        for (p in ports) pool.execute {
            try {
                Socket().use { it.connect(InetSocketAddress(ip, p), timeoutMs) }
                open.add(p)
            } catch (_: Exception) {
            }
        }
        pool.shutdown()
        pool.awaitTermination(150, TimeUnit.SECONDS)
        pool.shutdownNow()
        return open.sorted()
    }

    /** 畫面上那一行「現在在做什麼」。 */
    private fun status(msg: String) = runOnUiThread { out.text = msg }

    // 只開一次 root，之後的指令都丟給同一個，手機才不會每秒跳一次「已授予」
    private var rootProc: Process? = null
    private var rootIn: java.io.BufferedReader? = null
    private fun rootCmd(cmd: String): String = synchronized(this) {
        try {
            var p = rootProc
            if (p == null || !p.isAlive) {
                p = ProcessBuilder("su").redirectErrorStream(true).start()
                rootProc = p
                rootIn = p.inputStream.bufferedReader()
            }
            val mark = "__END_" + System.nanoTime() + "__"
            p!!.outputStream.write((cmd + "\necho " + mark + "\n").toByteArray())
            p.outputStream.flush()
            val sb = StringBuilder()
            while (true) {
                val line = rootIn!!.readLine() ?: break
                if (line.contains(mark)) break
                if (sb.length < 100_000) sb.append(line).append('\n')
            }
            sb.toString()
        } catch (e: Exception) {
            rootProc = null
            ""
        }
    }

    /** 家裡 WiFi 上現在有回應的裝置（用 root 一次 PING 整個網段，大概 3 秒）。 */
    private fun homeAlive(): List<String> {
        val my = Regex("inet (\\d+\\.\\d+\\.\\d+)\\.(\\d+)/24").find(rootCmd("ip -4 addr show wlan0")) ?: return emptyList()
        val prefix = my.groupValues[1]
        val self = my.groupValues[2]
        if (!(prefix.startsWith("192.168.") || prefix.startsWith("10.") || Regex("^172\\.(1[6-9]|2\\d|3[01])\\.").containsMatchIn(prefix))) return emptyList()
        val o = rootCmd("for i in \$(seq 1 254); do (ping -c 1 -W 2 $prefix.\$i >/dev/null 2>&1 && echo ALIVE $prefix.\$i) & done; wait")
        return Regex("ALIVE (\\S+)").findAll(o).map { it.groupValues[1] }
            .filter { it != "$prefix.$self" && !it.endsWith(".1") }.toList()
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
    private fun adbProbe(ip: String, sb: StringBuilder, port: Int = 5555) {
        sb.append("== 連進 $ip:$port 看看 ==\n")
        val worker = Thread {
            try {
                val priv = File(filesDir, "adbkey")
                val pub = File(filesDir, "adbkey.pub")
                if (!priv.exists() || !pub.exists()) AdbKeyPair.generate(priv, pub)
                val key = AdbKeyPair.read(priv, pub)
                Dadb.create(ip, port, key).use { d ->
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
     * 守著等，最多 3 分鐘，兩邊都看：
     * 手機熱點那邊每秒看一次有沒有裝置出現；家裡 WiFi 那邊先找出有回應的裝置，
     * 再敲它們的偵錯門（5555，以及 30000–49999 這段，無線偵錯常用很大的號碼）。
     * 門開著就用偵錯協定連，確認是 Rokid 眼鏡才繼續。
     */
    private fun runWatch() {
        btnRun.isEnabled = false
        status("開始了。第一步：要 root 權限…")
        Thread {
            val sb = StringBuilder()
            val t0 = System.currentTimeMillis()
            fun at() = "+" + (System.currentTimeMillis() - t0) / 1000 + "秒"
            val adbPorts = listOf(5555) + (30000..49999)
            val scanned = HashSet<String>()
            var seen = 0
            var done = false
            var rounds = 0

            fun tryDevice(ip: String, where: String) {
                if (!scanned.add(ip)) return
                seen++
                status("${at()}　$where 的 $ip 有回應，正在敲它的偵錯門（約 20 秒）…")
                val found = scanPorts(ip, adbPorts, 400)
                sb.append("${at()} $where $ip 開著的門：" + (if (found.isEmpty()) "沒有" else found.joinToString(", ")) + "\n")
                for (port in found.take(4)) {
                    status("${at()}　$ip 的 $port 開著，試著連進去…鏡片如果問要不要允許，請允許")
                    val before = sb.length
                    adbProbe(ip, sb, port)
                    if (sb.indexOf("截圖：成功", before) >= 0) { done = true; return }
                }
            }

            status("第二步：找家裡 WiFi 上有回應的裝置（約 5 秒）…")
            val home = homeAlive()
            sb.append("${at()} 家裡 WiFi 上有回應的裝置：${home.size} 台\n")
            for ((i, ip) in home.take(10).withIndex()) {
                if (done) break
                status("${at()}　家裡 WiFi 第 ${i + 1}/${minOf(home.size, 10)} 台…")
                tryDevice(ip, "家裡 WiFi")
            }

            while (!done && System.currentTimeMillis() - t0 < 180_000L) {
                rounds++
                val left = (180_000L - (System.currentTimeMillis() - t0)) / 1000
                status("第三步：守著手機熱點，看眼鏡有沒有連上來。\n已經看了 $rounds 次，還會再守 $left 秒。\n現在可以去 Hi Rokid 把眼鏡的 WiFi 重連一次。")
                val neigh = rootCmd("ip -4 neigh show")
                Regex("(?m)^(\\d+\\.\\d+\\.\\d+\\.\\d+) dev (\\S+) lladdr \\S+ (\\S+)").findAll(neigh)
                    .filter { it.groupValues[2] != "wlan0" && it.groupValues[3] != "FAILED" }
                    .map { it.groupValues[1] }.toList()
                    .forEach { ip ->
                        if (!done && ip !in scanned && knock(ip, 5555) != "沒回應") tryDevice(ip, "手機熱點")
                    }
                if (!done) Thread.sleep(800)
            }
            sb.append("\n")
            if (done) sb.append("結果：連進眼鏡了，有截到圖。\n")
            else if (seen == 0) sb.append("結果：家裡 WiFi 和手機熱點上，都沒有找到有回應的裝置（守了 $rounds 次）。\n")
            else sb.append("結果：看到 $seen 台裝置，可是沒有一台是開著偵錯門的 Rokid 眼鏡。\n")
            val stamp = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date())
            report = "Rokid 探測報告（守著等）$stamp\n\n$sb"
            runOnUiThread {
                out.text = report
                btnRun.isEnabled = true
            }
        }.start()
    }

    // ───────── 無線偵錯：配對、連線、截圖 ─────────
    private lateinit var etIp: EditText
    private lateinit var etConn: EditText
    private lateinit var etPairPort: EditText
    private lateinit var etCode: EditText

    /**
     * 在眼鏡上跑一段指令，讀到結尾記號就收工。
     * 不等「對方關線」才算讀完（上一版就是卡在等這個），而且有時間上限，超過就自己斷開。
     */
    private fun wadbRun(d: WirelessAdb, cmd: String, timeoutMs: Long = 20_000L): String {
        val mark = "__DONE_${System.nanoTime()}__"
        val sb = StringBuilder()
        var err = ""
        val t = Thread {
            try {
                d.openStream("shell:$cmd; echo $mark").use { st ->
                    val ins = st.openInputStream()
                    val buf = ByteArray(16384)
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        sb.append(String(buf, 0, n, Charsets.ISO_8859_1))
                        // 記號前面要是換行才算（指令本身被回顯出來的那一次不算）
                        val i = sb.lastIndexOf(mark)
                        if (i > 0 && (sb[i - 1] == '\n' || sb[i - 1] == '\r')) break
                    }
                }
            } catch (e: Exception) {
                err = e.javaClass.simpleName + " " + (e.message ?: "").take(80)
            }
        }
        t.start()
        t.join(timeoutMs)
        if (t.isAlive) {
            err = "等了 ${timeoutMs / 1000} 秒沒做完"
            t.interrupt()
        }
        // 讀的時候先當成單位元組存著（找記號用），這裡再還原成正常的文字，中文才不會變亂碼
        val raw = String(sb.toString().toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8).replace("\r", "")
        val i = raw.lastIndexOf(mark)
        val body = (if (i >= 0) raw.substring(0, i) else raw).trim()
        return if (err.isNotEmpty()) "$body\n（失敗：$err）".trim() else body
    }

    private fun runPair() {
        val ip = etIp.text.toString().trim()
        val port = etPairPort.text.toString().trim().toIntOrNull()
        val code = etCode.text.toString().trim()
        if (ip.isEmpty() || port == null || code.length < 6) {
            Toast.makeText(this, "位址、配對埠、六位數配對碼都要填", Toast.LENGTH_LONG).show()
            return
        }
        status("正在跟 $ip:$port 配對…（眼鏡上的配對碼畫面要開著）")
        Thread {
            val msg = try {
                val ok = WirelessAdb.get(this).pair(ip, port, code)
                if (ok) "配對成功。眼鏡的配對碼畫面可以關了。接著按「連線並截圖」。" else "配對沒成功（眼鏡沒接受）。配對碼和配對埠再對一次，那個畫面每開一次都會換。"
            } catch (e: Exception) {
                "配對失敗：${e.javaClass.simpleName} ${(e.message ?: "").take(160)}"
            }
            report = "Rokid 探測報告（配對）\n\n$msg"
            status(report)
        }.start()
    }

    /**
     * 自動配對：眼鏡上的小幫手讀到配對碼之後，會在眼鏡的 47811 埠等手機來拿。
     * 這裡每 0.3 秒去問一次，一拿到就立刻配對，不用人唸、不用人打字。最多等 2 分鐘。
     */
    private fun runAutoPair() {
        val ip = etIp.text.toString().trim()
        if (ip.isEmpty()) {
            Toast.makeText(this, "眼鏡位址要填", Toast.LENGTH_LONG).show()
            return
        }
        status("等眼鏡送配對碼過來…\n現在到眼鏡上，打開小幫手，選打星號的「自動：打開配對碼畫面」。")
        Thread {
            val t0 = System.currentTimeMillis()
            var msg = "等了 2 分鐘，眼鏡沒有送配對碼過來。"
            var asked = 0
            var reached = false
            while (System.currentTimeMillis() - t0 < 120_000L) {
                asked++
                val line = try {
                    Socket().use { s ->
                        s.connect(InetSocketAddress(ip, 47811), 500)
                        s.soTimeout = 800
                        reached = true
                        s.getInputStream().bufferedReader().readLine() ?: ""
                    }
                } catch (e: Exception) { "" }
                val m = Regex("^(\\d{6}) (\\d{4,5})$").find(line.trim())
                if (m != null) {
                    val code = m.groupValues[1]
                    val port = m.groupValues[2].toInt()
                    status("拿到配對碼了，正在配對…")
                    msg = try {
                        if (WirelessAdb.get(this).pair(ip, port, code)) "配對成功！接著按「連線並截圖」。"
                        else "拿到配對碼，可是眼鏡沒接受這次配對。再試一次。"
                    } catch (e: Exception) {
                        "拿到配對碼，配對時出錯：${e.javaClass.simpleName} ${(e.message ?: "").take(160)}"
                    }
                    break
                }
                if (asked % 10 == 0) {
                    val left = (120_000L - (System.currentTimeMillis() - t0)) / 1000
                    status("等眼鏡送配對碼過來…還會等 $left 秒。\n" +
                        (if (reached) "已經連得到眼鏡上的小幫手，等它讀到配對碼。" else "還連不到眼鏡上的小幫手（它的無障礙要開著，手機和眼鏡要同一個 WiFi）。") +
                        "\n到眼鏡上選打星號的「自動：打開配對碼畫面」。")
                }
                Thread.sleep(300)
            }
            report = "Rokid 探測報告（自動配對）\n\n$msg\n（問了 $asked 次，${if (reached) "有" else "沒有"}連到眼鏡上的小幫手）"
            status(report)
        }.start()
    }

    private fun runWireless() {
        val ip = etIp.text.toString().trim()
        val port = etConn.text.toString().trim().toIntOrNull()
        if (ip.isEmpty() || port == null) {
            Toast.makeText(this, "位址和連線埠要填", Toast.LENGTH_LONG).show()
            return
        }
        getSharedPreferences("probe", MODE_PRIVATE).edit().putString("ip", ip).putString("conn", port.toString()).apply()
        status("正在連 $ip:$port …")
        Thread {
            val sb = StringBuilder("== 無線偵錯連進 $ip:$port ==\n")
            try {
                val d = WirelessAdb.get(this)
                try { d.disconnect() } catch (_: Exception) {}
                val ok = d.connect(ip, port)
                if (!ok) {
                    sb.append("連不上（眼鏡沒接受）。如果還沒配對過，先配對。\n")
                } else {
                    status("連上了，正在問眼鏡的基本資料…")
                    // 送給眼鏡的指令只能用英文和數字：這個函式庫遇到中文字會算錯長度而失敗
                    //（錄影那次的 BufferOverflowException 就是指令裡有中文）。中文標籤在手機這邊再補上。
                    val raw = wadbRun(d, listOf(
                        "echo \"dev=\$(getprop ro.product.manufacturer) \$(getprop ro.product.brand) \$(getprop ro.product.model) \$(getprop ro.product.name)\"",
                        "echo \"os=Android \$(getprop ro.build.version.release) API \$(getprop ro.build.version.sdk)\"",
                        "echo \"fw=\$(getprop ro.build.display.id)\"",
                        "echo \"who=\$(id -un 2>/dev/null)\"",
                        "echo \"scr=\$(wm size 2>&1 | tr '\\n' ' ') \$(wm density 2>&1 | tr '\\n' ' ')\"",
                        "echo \"bat=\$(dumpsys battery 2>/dev/null | grep -E 'level|status' | tr '\\n' ' ')\"",
                        "echo \"top=\$(dumpsys activity activities 2>/dev/null | grep -E 'topResumedActivity|mResumedActivity' | head -1)\"",
                        "echo \"pkg=\$(pm list packages 2>/dev/null | grep -i -E 'rokid|sprite' | tr '\\n' ' ')\"",
                    ).joinToString("; "))
                    val names = mapOf("dev" to "裝置", "os" to "系統", "fw" to "韌體", "who" to "身分", "scr" to "螢幕", "bat" to "電量", "top" to "最上面的畫面", "pkg" to "Rokid 程式")
                    val info = raw.lineSequence().joinToString("\n") { line ->
                        val k = line.substringBefore('=', "")
                        if (k in names) names[k] + "：" + line.substringAfter('=') else line
                    }
                    sb.append(info.take(3000)).append("\n\n")
                    status("正在截鏡片畫面…")
                    try {
                        // 圖用文字編碼（base64）傳回來，比直接傳原始資料穩
                        val b64 = wadbRun(d, "screencap -p 2>/dev/null | base64", 40_000L)
                        val clean = b64.substringBefore("（失敗").filter { it.isLetterOrDigit() || it == '+' || it == '/' || it == '=' }
                        val bytes = android.util.Base64.decode(clean, android.util.Base64.DEFAULT)
                        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        if (bmp == null) {
                            sb.append("截圖：拿到 ${bytes.size} 位元組，但不是看得懂的圖。" + (if (b64.contains("（失敗")) b64.substringAfter("（失敗") else "") + "\n")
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
                    try { d.disconnect() } catch (_: Exception) {}
                }
            } catch (e: Exception) {
                sb.append("連線失敗：${e.javaClass.simpleName} ${(e.message ?: "").take(160)}\n")
                sb.append("如果寫的是需要配對，就先在眼鏡上開配對碼畫面，填配對埠和配對碼，按「配對」。\n")
            }
            val stamp = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date())
            report = "Rokid 探測報告（無線偵錯）$stamp\n\n$sb"
            status(report)
        }.start()
    }

    // ───────────── 照清單查眼鏡：Claude 把想查的指令寫在 GitHub 上，這裡抓下來、給使用者看過、同意了才在眼鏡上跑 ─────────────

    private val QUERY_URL = "https://raw.githubusercontent.com/ciaoannann/test1/rokidprobe/queries.txt"

    // 只准「看」的指令。每一段（用 | 接起來的每一截）開頭都要是這裡面的字，而且整行不能有會改東西或串別的指令的符號。
    private val QUERY_OK = setOf(
        "dumpsys", "getprop", "pm", "cmd", "cat", "ls", "logcat", "settings", "ip", "ps", "grep", "head", "tail", "wc",
        "getevent", "find", "stat", "df", "id", "uname", "service", "sort", "uniq", "cut", "tr", "sed", "strings", "du", "date", "wm", "top", "base64", "md5sum", "unzip"
    )

    private fun queryAllowed(cmd: String): String? {
        for (bad in listOf(">", ";", "&", "`", "$(", "\n", "\r")) if (cmd.contains(bad)) return "有不准用的符號 $bad"
        for (seg in cmd.split('|')) {
            val w = seg.trim().split(Regex("\\s+"))
            val first = w.firstOrNull().orEmpty()
            if (first !in QUERY_OK) return "不在允許清單裡：$first"
            val second = w.getOrNull(1).orEmpty()
            if (first == "pm" && second !in setOf("list", "path", "dump")) return "pm 只准 list／path／dump"
            // base64：把一個小檔案變成文字帶回來（給 Claude 拆開來讀）。只准系統分區裡的檔案，而且只能單獨一行、後面只接一個路徑。
            if (first == "base64" && (w.size != 2 || cmd.contains('|') || !Regex("/(system|product|vendor)/[A-Za-z0-9._/-]+").matches(second))) return "base64 只准接一個 /system、/product、/vendor 底下的檔案"
            if (first == "unzip" && second != "-l") return "unzip 只准 -l（列出裡面有什麼）"
            if (first == "settings" && second !in setOf("get", "list")) return "settings 只准 get／list"
            if (first == "cmd" && second !in setOf("package", "notification", "overlay", "activity", "window") ) return "cmd 只准幾種查詢"
            if (first == "cmd" && w.drop(2).any { it in setOf("install", "uninstall", "clear", "set", "enable", "disable", "grant", "revoke", "start", "broadcast", "force-stop", "kill", "post", "snooze") }) return "cmd 後面有會改東西的字"
            if (first == "logcat" && !w.contains("-d")) return "logcat 要加 -d（只倒出來，不一直等）"
            if (first == "getevent" && !w.any { it.startsWith("-") && it.contains('p') }) return "getevent 只准 -p（列裝置）"
            if (first == "sed" && w.any { it == "-i" || it.startsWith("-i") }) return "sed 不准 -i"
            if (first == "top" && !w.contains("-n")) return "top 要加 -n"
            if (first == "find" && w.any { it in setOf("-delete", "-exec", "-execdir", "-ok") }) return "find 不准刪或執行"
        }
        return null
    }

    private fun runQuery() {
        val ip = etIp.text.toString().trim()
        val port = etConn.text.toString().trim().toIntOrNull()
        if (ip.isEmpty() || port == null) { status("先填眼鏡的位址和連線埠。"); return }
        status("正在抓 Claude 開的清單…")
        Thread {
            val lines = try {
                val c = java.net.URL(QUERY_URL + "?t=" + System.currentTimeMillis()).openConnection() as java.net.HttpURLConnection
                c.connectTimeout = 10_000; c.readTimeout = 10_000
                c.setRequestProperty("Cache-Control", "no-cache")
                val t = c.inputStream.bufferedReader().readText()
                c.disconnect()
                t.lines().map { it.trim() }.filter { it.isNotEmpty() }
            } catch (e: Exception) {
                status("抓不到清單：${e.javaClass.simpleName} ${(e.message ?: "").take(80)}\n手機要有網路。"); return@Thread
            }
            val title = lines.firstOrNull { it.startsWith("#!") }?.removePrefix("#!")?.trim() ?: "查詢"
            val all = lines.filter { !it.startsWith("#") }
            // 「PULL 檔案路徑 [壓縮檔裡的檔名]」：把眼鏡裡的程式檔原封不動抓到手機，存成一個 zip 放在下載資料夾（太大，寄信帶不動）
            val pulls = all.filter { it.startsWith("PULL ") }
            val cmds = all.filter { !it.startsWith("PULL ") }
            val pathOk = Regex("/(system|product|vendor)/[A-Za-z0-9._/-]+")
            val memberOk = Regex("[A-Za-z0-9._/-]+")
            for (pl in pulls) {
                val w = pl.split(Regex("\\s+"))
                if (w.size !in 2..3 || !pathOk.matches(w[1]) || (w.size == 3 && !memberOk.matches(w[2]))) {
                    status("清單裡有一行 PULL 寫得不合規矩，整份都不跑：\n$pl"); return@Thread
                }
            }
            if (pulls.size > 40) { status("要抓的檔案太多（${pulls.size} 個），不跑。"); return@Thread }
            if (cmds.isEmpty() && pulls.isEmpty()) { status("清單是空的，Claude 目前沒有要查的東西。"); return@Thread }
            if (cmds.size > 60) { status("清單太長（${cmds.size} 行），不跑。"); return@Thread }
            val bad = cmds.mapNotNull { c -> queryAllowed(c)?.let { "$c\n  → $it" } }
            if (bad.isNotEmpty()) { status("清單裡有不准跑的指令，整份都不跑：\n\n" + bad.joinToString("\n")); return@Thread }
            runOnUiThread {
                android.app.AlertDialog.Builder(this)
                    .setTitle("Claude 想在眼鏡上查這些（$title）")
                    .setMessage(
                        "這些指令只看、不改眼鏡上的任何東西。查詢 ${cmds.size} 行" +
                            (if (pulls.isEmpty()) "" else "，另外要把 ${pulls.size} 個檔案抓到手機的下載資料夾（可能要好幾分鐘，手機要有空間）") +
                            "：\n\n" + (cmds + pulls).joinToString("\n\n")
                    )
                    .setPositiveButton("好，去查") { _, _ -> doQuery(ip, port, title, cmds, pulls) }
                    .setNegativeButton("不要", null)
                    .show()
            }
        }.start()
    }


    // ───────────── 回音診斷：回音的時候按，把眼鏡當下「通話模式」的狀態抓回來（只看不改） ─────────────
    // 來源：JJ 眼鏡自己的程式（TelephoneManager）在藍牙通話聲音連上時會往 hfp_on 寫 1，那顆語音小晶片（NXP RT600）才進通話模式做消回音。
    private fun runEchoDiag() {
        val ip = etIp.text.toString().trim()
        val port = etConn.text.toString().trim().toIntOrNull()
        if (ip.isEmpty() || port == null) { status("先填眼鏡的位址和連線埠。"); return }
        val spi = "/sys/bus/spi/devices/spi0.0"
        val cmds = listOf(
            "date",
            "ls -l $spi/ 2>&1",
            "cat $spi/hfp_on 2>&1",
            "cat $spi/rt600_aec/value 2>&1",
            "cat $spi/rt600_codec/value 2>&1",
            "cat $spi/model 2>&1",
            "cat $spi/language 2>&1",
            "cat $spi/suspend 2>&1",
            "logcat -d -t 30000 | grep -e 'AUDIO_STATE_CHANGED' -e 'TelephoneManager' -e 'PhoneCallManager' -e 'hfp_on' -e 'rt600' -e 'RT600' | tail -80",
            "logcat -d -t 30000 | grep -e 'pal_aec_enable' -e 'ROKID_AUDIO' -e 'PsensorObserver' -e 'TAKE_STATUS' -e 'LEG_STATUS' -e 'glassTakeOn' -e 'take_on' -e 'psensor' | tail -60",
            "logcat -d -t 30000 | grep -i -e 'HeadsetClientStateMachine' -e 'audioStateChanged' -e 'ScoSocket' -e 'mAudioState' -e 'audio_route' | tail -40",
            "dumpsys bluetooth_manager | grep -i -e 'HeadsetClient' -e 'mAudioState' -e 'mAudioWbs' -e 'nrec' -e 'codec' -e 'msbc' -e 'cvsd' | head -40",
            "dumpsys audio | grep -i -e 'mode' -e 'sco' -e 'STREAM_BLUETOOTH_SCO' -e 'STREAM_VOICE_CALL' -e 'STREAM_MUSIC' | head -40",
            "dumpsys media.audio_flinger | grep -i -e 'Input thread' -e 'Output thread' -e 'Input device' -e 'Output device' -e 'Standby: no' -e 'aec' -e 'echo' | head -40",
            "getprop | grep -i -e 'rt600' -e 'hfp' -e 'aec' -e 'vendor.rkd' | head -40"
        )
        android.app.AlertDialog.Builder(this)
            .setTitle("回音診斷")
            .setMessage("現在聽得到回音嗎？\n\n兩種都抓一次才能比：有回音的時候按一次，正常的時候也按一次。只看眼鏡的狀態，不改任何東西。")
            .setPositiveButton("有回音") { _, _ -> doQuery(ip, port, "回音診斷：現在【有】回音", cmds) }
            .setNegativeButton("現在正常") { _, _ -> doQuery(ip, port, "回音診斷：現在【正常】", cmds) }
            .show()
    }

    /**
     * 把眼鏡裡的一個檔案（或壓縮檔裡的一個檔）讀出來，寫進 zip。眼鏡那邊用 base64 變成文字送過來，這裡一行一行還原。
     * 回傳這個檔案的位元組數；失敗丟例外。
     */
    private fun pullInto(d: WirelessAdb, zip: java.util.zip.ZipOutputStream, path: String, member: String?, name: String, onProgress: (Long) -> Unit): Long {
        val begin = "====B64BEGIN===="
        val end = "====B64END===="
        val src = if (member == null) "base64 $path" else "unzip -p $path $member | base64"
        var total = 0L
        zip.putNextEntry(java.util.zip.ZipEntry(name))
        d.openStream("shell:echo $begin; $src; echo $end").use { st ->
            val r = java.io.BufferedReader(java.io.InputStreamReader(st.openInputStream(), Charsets.ISO_8859_1), 1 shl 16)
            var on = false
            var done = false
            var lastShown = 0L
            while (true) {
                val line = r.readLine() ?: break
                val t = line.trim()
                if (!on) { if (t == begin) on = true; continue }
                if (t == end) { done = true; break }
                if (t.isEmpty()) continue
                val bytes = android.util.Base64.decode(t, android.util.Base64.DEFAULT)
                zip.write(bytes)
                total += bytes.size
                if (total - lastShown > 2_000_000L) { lastShown = total; onProgress(total) }
            }
            if (!done) throw java.io.IOException("中途斷線，只拿到 $total 位元組")
        }
        zip.closeEntry()
        return total
    }

    private fun doQuery(ip: String, port: Int, title: String, cmds: List<String>, pulls: List<String> = emptyList()) {
        status("正在連眼鏡…")
        Thread {
            val sb = StringBuilder("== 照清單查眼鏡 $ip:$port ==\n")
            try {
                val d = WirelessAdb.get(this)
                try { d.disconnect() } catch (_: Exception) {}
                var ok = false
                for (i in 1..3) {
                    try { if (d.connect(ip, port)) { ok = true; break } } catch (_: Exception) { try { d.disconnect() } catch (_: Exception) {} }
                    Thread.sleep(1500)
                }
                if (!ok) sb.append("連不上。先確認眼鏡的無線偵錯開著、位址和連線埠對。\n")
                else {
                    val model = wadbRun(d, "getprop ro.product.brand; getprop ro.product.model", 8000L)
                    if (!model.contains("rokid", true)) {
                        sb.append("對方不像 Rokid 眼鏡，不查。\n")
                    } else {
                        val plain = cmds.count { !it.startsWith("base64 ") }.coerceAtLeast(1)
                        val each = (60_000 / plain).coerceIn(2_000, 30_000)
                        for ((i, c) in cmds.withIndex()) {
                            status("查第 ${i + 1}／${cmds.size} 項…")
                            val isFile = c.startsWith("base64 ")
                            val out = try { wadbRun(d, c, if (isFile) 120_000L else 40_000L) } catch (e: Exception) { "失敗：${e.javaClass.simpleName}" }
                            sb.append("\n### ").append(c).append("\n")
                            // 檔案內容不能截斷（截了就拆不開），最多帶 260,000 個字，大約 190 KB 的檔案
                            val cap = if (isFile) 260_000 else each
                            if (isFile && out.length > cap) sb.append("（檔案太大，${out.length} 個字，這條路帶不回來）\n")
                            // 系統記錄（logcat）最新的在最後面，太長時要留「後面」；其他的留前面
                            else if (c.startsWith("logcat ")) { val cap2 = cap * 3; sb.append(if (out.length > cap2) "…（太長，前面 ${out.length - cap2} 個字省略）\n" + out.takeLast(cap2) else out).append("\n") }
                            else sb.append(if (out.length > cap) out.take(cap) + "\n…（太長，後面 ${out.length - cap} 個字省略）" else out).append("\n")
                            if (isFile) sb.append("### 檔案結束\n")
                        }
                        if (pulls.isNotEmpty()) {
                            val stampZ = SimpleDateFormat("MMdd-HHmmss", Locale.US).format(Date())
                            sb.append("\n### 抓檔案到手機\n")
                            // 先把要抓的檔案全部包成一個 zip，寫在 App 自己的暫存區
                            val tmp = java.io.File(cacheDir, "pull-$stampZ.zip")
                            var grand = 0L
                            try {
                                java.util.zip.ZipOutputStream(java.io.BufferedOutputStream(java.io.FileOutputStream(tmp), 1 shl 16)).use { zip ->
                                    for ((i, pl) in pulls.withIndex()) {
                                        val w = pl.split(Regex("\\s+"))
                                        val path = w[1]
                                        val member = w.getOrNull(2)
                                        val base = path.substringAfterLast('/')
                                        val name = if (member == null) base else base.removeSuffix(".apk") + "/" + member
                                        try {
                                            val n = pullInto(d, zip, path, member, name) { got ->
                                                status("抓第 ${i + 1}／${pulls.size} 個：$name\n已經 ${got / 1_000_000} MB…（全部共 ${(grand + got) / 1_000_000} MB）")
                                            }
                                            grand += n
                                            sb.append("  好了 $name：$n 位元組\n")
                                        } catch (e: Exception) {
                                            sb.append("  失敗 $name：${e.javaClass.simpleName} ${(e.message ?: "").take(100)}\n")
                                            try { zip.closeEntry() } catch (_: Exception) {}
                                            try { d.disconnect() } catch (_: Exception) {}
                                            try { d.connect(ip, port) } catch (_: Exception) {}
                                        }
                                    }
                                }
                                // 再把 zip 切成每塊 9 MB 以下，存到下載資料夾（連接器一次只能拿 10 MB，所以切小）
                                val part = 9_000_000
                                val size = tmp.length()
                                val parts = ((size + part - 1) / part).toInt().coerceAtLeast(1)
                                status("在手機上把檔案切成 $parts 塊…")
                                java.io.FileInputStream(tmp).use { fis ->
                                    val buf = ByteArray(1 shl 16)
                                    for (idx in 1..parts) {
                                        val pname = "rokid-pull-$stampZ.%03d".format(idx)
                                        val v = android.content.ContentValues().apply {
                                            put(MediaStore.Downloads.DISPLAY_NAME, pname)
                                            put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
                                            put(MediaStore.Downloads.RELATIVE_PATH, "Download/RokidProbe")
                                        }
                                        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v)!!
                                        var written = 0
                                        contentResolver.openOutputStream(uri)!!.use { os ->
                                            while (written < part) {
                                                val want = minOf(buf.size, part - written)
                                                val r = fis.read(buf, 0, want)
                                                if (r < 0) break
                                                os.write(buf, 0, r); written += r
                                            }
                                        }
                                        sb.append("  第 $idx／$parts 塊：$pname（$written 位元組）\n")
                                    }
                                }
                                sb.append("  全部共 $grand 位元組，切成 $parts 塊存在 下載/RokidProbe/，檔名 rokid-pull-$stampZ.001 到 .%03d\n".format(parts))
                                sb.append("  把這 $parts 塊都上傳雲端硬碟，Claude 會自己接回去。\n")
                            } catch (e: Exception) {
                                sb.append("  存檔失敗：${e.javaClass.simpleName} ${(e.message ?: "").take(120)}\n")
                            } finally {
                                try { tmp.delete() } catch (_: Exception) {}
                            }
                        }
                    }
                    try { d.disconnect() } catch (_: Exception) {}
                }
            } catch (e: Exception) {
                sb.append("失敗：${e.javaClass.simpleName} ${(e.message ?: "").take(120)}\n")
            }
            val stamp = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date())
            report = "Rokid 探測報告（查詢：$title）$stamp\n\n$sb"
            status("查完了，共 ${report.length} 個字。按下面「用 Gmail 把報告寄給自己」。\n\n" + report.take(3000))
        }.start()
    }

    /** 檢查眼鏡上的設定小幫手：裝的是哪一版、無障礙有沒有開、有沒有在跑、眼鏡現在的網路位址和閘道。只看，不改。 */
    private fun runHelperCheck() {
        val ip = etIp.text.toString().trim()
        val port = etConn.text.toString().trim().toIntOrNull()
        if (ip.isEmpty() || port == null) { status("先填眼鏡的位址和連線埠。"); return }
        status("正在連眼鏡…")
        Thread {
            val sb = StringBuilder("== 檢查小幫手 $ip:$port ==\n")
            try {
                val d = WirelessAdb.get(this)
                try { d.disconnect() } catch (_: Exception) {}
                var ok = false
                for (i in 1..3) {
                    try { if (d.connect(ip, port)) { ok = true; break } } catch (_: Exception) { try { d.disconnect() } catch (_: Exception) {} }
                    Thread.sleep(1500)
                }
                if (!ok) sb.append("連不上。先確認眼鏡的無線偵錯開著、位址和連線埠對。\n")
                else {
                    val raw = wadbRun(d, listOf(
                        "echo \"ver=\$(dumpsys package com.jj.glasshelper | grep -E 'versionName|lastUpdateTime' | tr '\\n' ' ')\"",
                        "echo \"pid=\$(pidof com.jj.glasshelper)\"",
                        "echo \"acc=\$(settings get secure enabled_accessibility_services)\"",
                        "echo \"addr=\$(ip -4 addr | grep inet | grep -v 127.0.0.1 | tr '\\n' ' ')\"",
                        "echo \"route=\$(ip route | tr '\\n' ';')\"",
                        "echo \"route2=\$(ip route show table all 2>/dev/null | grep default | tr '\\n' ';')\"",
                        "echo \"note=\$(run-as com.jj.glasshelper cat shared_prefs/helper.xml 2>&1 | tr '\\n' ' ')\"",
                        "echo \"a11y=\$(dumpsys accessibility 2>/dev/null | grep -i -E 'glasshelper|Bound services|Enabled services|Crashed' | head -12 | tr '\\n' ';')\"",
                        "echo \"proc=\$(dumpsys activity processes 2>/dev/null | grep -A4 'ProcessRecord.*glasshelper' | head -8 | tr '\\n' ';')\"",
                        "echo \"power=\$(dumpsys power 2>/dev/null | grep -E 'mWakefulness=|mIsPowered' | tr '\\n' ' ')\"",
                        "echo \"idle=\$(dumpsys deviceidle 2>/dev/null | grep -E 'mState=|mLightState=' | tr '\\n' ' ')\"",
                        "echo \"crash=\$(logcat -d -b crash -t 300 2>/dev/null | grep -i -A6 glasshelper | tail -24 | tr '\\n' ';')\"",
                        "echo \"log=\$(logcat -d -t 3000 2>/dev/null | grep -i -E 'glasshelper' | tail -25 | tr '\\n' ';')\""
                    ).joinToString("; "), 30_000L)
                    val names = mapOf("ver" to "小幫手版本", "pid" to "有沒有在跑（有數字就是有）", "acc" to "開著的無障礙服務", "addr" to "眼鏡的網路位址", "route" to "路由", "route2" to "預設閘道", "note" to "小幫手自己記的最後一句", "a11y" to "系統的無障礙狀態", "proc" to "小幫手的程序狀態", "power" to "眼鏡醒著還是睡著", "idle" to "省電狀態", "crash" to "當掉的紀錄", "log" to "系統紀錄裡提到小幫手的")
                    sb.append(raw.lineSequence().joinToString("\n") { line ->
                        val k = line.substringBefore('=', "")
                        if (k in names) names[k] + "：" + line.substringAfter('=') else line
                    }.take(9000)).append("\n")
                    try { d.disconnect() } catch (_: Exception) {}
                }
            } catch (e: Exception) {
                sb.append("失敗：${e.javaClass.simpleName} ${(e.message ?: "").take(120)}\n")
            }
            val stamp = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date())
            report = "Rokid 探測報告（小幫手）$stamp\n\n$sb"
            status(report)
        }.start()
    }

    /**
     * 聽鏡腿觸控板：連進眼鏡，聽 15 秒它的按鍵和觸控訊號，看「點一下、滑、長按」各會送出什麼。
     * 只聽訊號的種類和代號，不讀畫面、不改任何東西。之後 GlassTalk 要做「點鏡腿叫出字幕、滑鏡腿翻頁」得先知道這些。
     */
    private fun runTouch() {
        val ip = etIp.text.toString().trim()
        val port = etConn.text.toString().trim().toIntOrNull()
        if (ip.isEmpty() || port == null) {
            status("先填眼鏡的位址和連線埠。")
            return
        }
        status("正在連眼鏡…")
        Thread {
            val sb = StringBuilder("== 聽鏡腿觸控板 $ip:$port ==\n")
            var stage = "連線"
            try {
                val d = WirelessAdb.get(this)
                try { d.disconnect() } catch (_: Exception) {}
                var connected = false
                for (i in 1..3) {
                    try { if (d.connect(ip, port)) { connected = true; break } } catch (_: Exception) { try { d.disconnect() } catch (_: Exception) {} }
                    Thread.sleep(1500)
                }
                if (!connected) {
                    sb.append("連不上。先確認眼鏡的無線偵錯開著、位址和連線埠對。\n")
                } else {
                    stage = "列出輸入裝置"
                    val devs = wadbRun(d, "getevent -pl 2>&1 | grep -E 'add device|name:|KEY_|BTN_|ABS_MT|REL_' | head -80", 10_000L)
                    sb.append("-- 眼鏡有哪些輸入裝置 --\n").append(devs.take(3500)).append("\n")
                    stage = "聽訊號"
                    val t0 = System.currentTimeMillis()
                    val guide = Thread {
                        val steps = listOf(0 to "現在：什麼都先不要碰", 2 to "現在：點一下鏡腿", 5 to "現在：往前滑一下", 8 to "現在：往後滑一下", 11 to "現在：長按兩秒", 14 to "好了，手放開，等結果…")
                        for ((sec, msg) in steps) {
                            val wait = t0 + sec * 1000L - System.currentTimeMillis()
                            if (wait > 0) try { Thread.sleep(wait) } catch (_: Exception) { return@Thread }
                            status("正在聽鏡腿（共 15 秒）\n\n$msg")
                        }
                    }
                    guide.start()
                    val raw = wadbRun(d, "(getevent -lt 2>&1 & p=\$!; sleep 15; kill \$p) | head -600", 25_000L)
                    try { guide.interrupt() } catch (_: Exception) {}
                    val lines = raw.lineSequence().filter { it.contains("EV_") }.toList()
                    sb.append("-- 15 秒內收到 ${lines.size} 筆訊號 --\n")
                    if (lines.isEmpty()) {
                        sb.append("一筆都沒有。可能是這條路聽不到觸控板，或是那 15 秒沒摸到。原始回應：${raw.take(300)}\n")
                    } else {
                        // 先給統計（哪個裝置、哪種訊號各幾筆），再給按鍵類的每一筆（含時間），最後是前 40 筆原樣
                        val re = Regex("\\[\\s*([0-9.]+)\\]\\s+(\\S+):\\s+(\\S+)\\s+(\\S+)\\s+(\\S+)")
                        val counts = LinkedHashMap<String, Int>()
                        val keys = ArrayList<String>()
                        var first = -1.0
                        for (l in lines) {
                            val m = re.find(l) ?: continue
                            val (ts, dev, type, code, value) = m.destructured
                            val t = ts.toDoubleOrNull() ?: 0.0
                            if (first < 0) first = t
                            val k = "$dev $type $code"
                            counts[k] = (counts[k] ?: 0) + 1
                            if (type == "EV_KEY") keys.add(String.format(Locale.US, "%.2fs %s %s %s", t - first, dev.substringAfterLast('/'), code, value))
                        }
                        sb.append("統計：\n")
                        for ((k, v) in counts) sb.append("  $k ×$v\n")
                        sb.append("按鍵類（時間從第一筆算起）：\n")
                        for (k in keys.take(60)) sb.append("  $k\n")
                        sb.append("前 40 筆原樣：\n")
                        for (l in lines.take(40)) sb.append("  ${l.trim().take(110)}\n")
                    }
                    try { d.disconnect() } catch (_: Exception) {}
                }
            } catch (e: Exception) {
                sb.append("失敗在「$stage」：${e.javaClass.simpleName} ${(e.message ?: "").take(160)}\n")
            }
            val stamp = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date())
            report = "Rokid 探測報告（鏡腿）$stamp\n\n$sb"
            status(report)
        }.start()
    }

    /**
     * 錄鏡片畫面：等 5 秒（讓你切去 Claude 那邊講話），錄 15 秒，再把影片從眼鏡拿回手機。
     * 影片存到相簿 Movies/RokidProbe；另外每半秒抽一格排成一張大圖，存到 Pictures/RokidProbe，
     * 那張圖可以直接傳到聊天（影片不一定傳得上去）。眼鏡上的暫存檔錄完就刪掉。
     */
    private fun runRecord() {
        val ip = etIp.text.toString().trim()
        val port = etConn.text.toString().trim().toIntOrNull()
        if (ip.isEmpty() || port == null) {
            Toast.makeText(this, "位址和連線埠要填", Toast.LENGTH_LONG).show()
            return
        }
        status("正在連 $ip:$port …")
        Thread {
            val sb = StringBuilder("== 錄鏡片畫面 $ip:$port ==\n")
            var stage = "開始"
            try {
                stage = "準備連線"
                val d = WirelessAdb.get(this)
                try { d.disconnect() } catch (_: Exception) {}
                // 連線偶爾第一次會被拒絕（上一條連線還沒收乾淨），所以最多試三次
                var connected = false
                var lastErr = ""
                for (i in 1..3) {
                    stage = "連線第 $i 次"
                    status("正在連眼鏡（第 $i 次）…")
                    try {
                        if (d.connect(ip, port)) { connected = true; break }
                        lastErr = "眼鏡沒有回應"
                    } catch (e: Exception) {
                        lastErr = e.javaClass.simpleName + " " + (e.message ?: "") + (e.cause?.let { "／" + it.javaClass.simpleName + " " + (it.message ?: "") } ?: "")
                        try { d.disconnect() } catch (_: Exception) {}
                    }
                    Thread.sleep(1500)
                }
                stage = "交代錄影"
                if (!connected) {
                    sb.append("三次都連不上：${lastErr.take(200)}\n")
                    sb.append("連不上。先確認眼鏡的無線偵錯開著、連線埠對。\n")
                } else {
                    // 倒數和錄影都交給眼鏡自己做：手機一切到別的 App，這個 App 就會被手機凍住，
                    // 上一版的倒數就是這樣停掉的。現在是先把「等 5 秒、錄 15 秒」整個丟給眼鏡，
                    // 眼鏡自己照做，手機這邊被凍住也沒關係，回來再去拿影片。
                    val tmp = "/sdcard/Download/gt-rec.mp4"
                    // 兩個要點（上一版都沒做到，所以眼鏡根本沒錄）：
                    // 1. 整段要包在括號裡。不包的話「&」後面直接接下一個指令，眼鏡的殼會當成語法錯誤，整行不執行。
                    // 2. 要用 setsid 讓它自成一組。錄影程式自己會聽「連線斷了」的訊號，一聽到就停；
                    //    只用 nohup 擋不住，手機這邊一斷線它就跟著停了。
                    // 3. 上一版指令送到了（回報「用 setsid」），但眼鏡還是沒錄出檔案。
                    //    最可能是：指令一交代完這條連線就收掉，那時候背景那一份還沒來得及自成一組，就跟著被收掉了。
                    //    所以現在：背景那份一開始就先設定「不理會斷線訊號」，交代完多等 1 秒再走，
                    //    並且把它的編號和它說的話留在眼鏡的暫存區，拿影片的時候一起看，才知道它到底有沒有活著。
                    val log = "/data/local/tmp/gt-rec.log"
                    val pidf = "/data/local/tmp/gt-rec.pid"
                    // 4. 影片拿到了，但 14 秒全黑，而那時候鏡片上明明有字。
                    //    所以錄影的同時，另外用「截圖」連拍 30 張（截圖這條路之前證實看得到 GlassTalk 的字），
                    //    回來排成另一張大圖。兩張一比就知道是錄影程式錄不到，還是別的問題；截圖那張本身也能當錄影用。
                    val dir = "/data/local/tmp/gtf"
                    val job = "trap \"\" HUP; echo \$\$ > $pidf; rm -rf $dir; mkdir -p $dir; sleep 5; " +
                        "(screenrecord --time-limit 15 --bit-rate 1500000 $tmp; echo exit=\$?) & " +
                        "e=\$((\$(date +%s)+15)); i=0; while [ \$(date +%s) -lt \$e ] && [ \$i -lt 90 ]; do screencap -p $dir/\$i.png; date +%s%N > $dir/\$i.t; i=\$((i+1)); done; wait"
                    val alive = "sleep 1; if kill -0 \$(cat $pidf 2>/dev/null) 2>/dev/null; then echo alive; else echo dead; fi"
                    val started = wadbRun(d, "rm -f $tmp $log $pidf; if command -v setsid >/dev/null 2>&1; then (setsid sh -c '$job' >$log 2>&1 </dev/null &); echo setsid; else (nohup sh -c '$job' >$log 2>&1 </dev/null &); echo nohup; fi; $alive", 10_000L)
                    sb.append("交代眼鏡：${started.replace("\n", " ").take(80)}\n")
                    val startAt = System.currentTimeMillis()
                    try { d.disconnect() } catch (_: Exception) {}
                    status("已經交代眼鏡了：5 秒後開始錄，錄 15 秒。\n現在就切到 Claude 那邊講話。\n大約 25 秒後回到這裡，它會自己去拿影片。")
                    while (System.currentTimeMillis() - startAt < 23_000L) Thread.sleep(500)
                    stage = "回眼鏡拿影片"
                    status("時間到了，回眼鏡拿影片…（可能要半分鐘）")
                    var rec = ""
                    for (attempt in 1..6) {
                        try {
                            try { d.disconnect() } catch (_: Exception) {}
                            if (d.connect(ip, port)) {
                                rec = wadbRun(d, "pidof screenrecord; ls -l $tmp 2>&1", 8_000L)
                                // 還在錄（查得到那個程序）就再等一下
                                if (!rec.lineSequence().first().trim().all { it.isDigit() } || rec.lineSequence().first().isBlank()) break
                            }
                        } catch (_: Exception) {
                        }
                        Thread.sleep(2000)
                    }
                    sb.append("眼鏡上的影片檔：${rec.take(200)}\n")
                    status("等眼鏡把連拍做完…")
                    wadbRun(d, "i=0; while kill -0 \$(cat $pidf 2>/dev/null) 2>/dev/null && [ \$i -lt 15 ]; do sleep 1; i=\$((i+1)); done; echo ok", 25_000L)
                    val jobLog = wadbRun(d, "if kill -0 \$(cat $pidf 2>/dev/null) 2>/dev/null; then echo alive; else echo dead; fi; cat $log 2>&1 | head -5; rm -f $log $pidf", 8_000L)
                    sb.append("背景那份：${jobLog.take(300)}\n")
                    val b64 = wadbRun(d, "base64 $tmp 2>/dev/null", 120_000L)
                    wadbRun(d, "rm -f $tmp", 8_000L)
                    val clean = b64.substringBefore("（失敗").filter { it.isLetterOrDigit() || it == '+' || it == '/' || it == '=' }
                    val bytes = try { android.util.Base64.decode(clean, android.util.Base64.DEFAULT) } catch (e: Exception) { ByteArray(0) }
                    if (bytes.size < 2000) {
                        sb.append("影片沒拿到（只有 ${bytes.size} 位元組）。" + (if (b64.contains("（失敗")) b64.substringAfter("（失敗").take(120) else "") + "\n")
                    } else {
                        val stamp = SimpleDateFormat("MMdd-HHmmss", Locale.US).format(Date())
                        val vv = ContentValues().apply {
                            put(MediaStore.Video.Media.DISPLAY_NAME, "lens-$stamp.mp4")
                            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/RokidProbe")
                        }
                        val vuri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, vv)
                        if (vuri != null) contentResolver.openOutputStream(vuri)?.use { it.write(bytes) }
                        sb.append("影片：${bytes.size / 1024} KB，存到相簿 Movies/RokidProbe/lens-$stamp.mp4\n")
                        // 每半秒抽一格，排成一張 6 欄的大圖
                        status("正在把影片抽成一張圖…")
                        try {
                            val f = File(cacheDir, "rec.mp4").apply { writeBytes(bytes) }
                            val mmr = android.media.MediaMetadataRetriever()
                            mmr.setDataSource(f.absolutePath)
                            val durMs = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 15000L
                            val frames = ArrayList<android.graphics.Bitmap>()
                            var t = 0L
                            while (t < durMs && frames.size < 30) {
                                mmr.getFrameAtTime(t * 1000, android.media.MediaMetadataRetriever.OPTION_CLOSEST)?.let { frames.add(it) }
                                t += 500
                            }
                            mmr.release()
                            f.delete()
                            if (frames.isNotEmpty()) {
                                val fw = frames[0].width / 2
                                val fh = frames[0].height / 2
                                val cols = 6
                                val rows = (frames.size + cols - 1) / cols
                                val sheet = android.graphics.Bitmap.createBitmap(fw * cols, fh * rows, android.graphics.Bitmap.Config.ARGB_8888)
                                val cv = android.graphics.Canvas(sheet)
                                val paint = android.graphics.Paint().apply { color = android.graphics.Color.YELLOW; textSize = 22f; isAntiAlias = true }
                                for ((i, fr) in frames.withIndex()) {
                                    val x = (i % cols) * fw
                                    val y = (i / cols) * fh
                                    cv.drawBitmap(fr, null, android.graphics.Rect(x, y, x + fw, y + fh), null)
                                    cv.drawText(String.format(Locale.US, "%.1fs", i * 0.5), x + 4f, y + 22f, paint)
                                }
                                val pv = ContentValues().apply {
                                    put(MediaStore.Images.Media.DISPLAY_NAME, "lens-rec-$stamp.png")
                                    put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/RokidProbe")
                                }
                                val puri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, pv)
                                if (puri != null) contentResolver.openOutputStream(puri)?.use { sheet.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                                sb.append("抽格大圖：${frames.size} 格（每半秒一格），存到相簿 Pictures/RokidProbe/lens-rec-$stamp.png\n")
                                runOnUiThread { shot?.setImageBitmap(sheet) }
                            } else {
                                sb.append("抽格：影片裡抽不出畫面。\n")
                            }
                        } catch (e: Exception) {
                            sb.append("抽格失敗：${e.javaClass.simpleName} ${(e.message ?: "").take(80)}\n")
                        }
                    }
                    // 連拍的截圖：一次全部拿回來，排成一張 6 欄的大圖
                    stage = "拿連拍截圖"
                    status("正在拿連拍的截圖…")
                    try {
                        val all = wadbRun(d, "cd $dir && for i in \$(seq 0 89); do [ -f \$i.png ] && echo \"@@\$i \$(cat \$i.t)\" && base64 \$i.png; done; cd /; rm -rf $dir", 300_000L)
                        val shots = ArrayList<Pair<Long, android.graphics.Bitmap>>()
                        for (part in all.split("@@").drop(1)) {
                            val head = part.substringBefore('\n').trim()
                            val ns = head.substringAfter(' ', "").trim().toLongOrNull() ?: 0L
                            val body = part.substringAfter('\n', "").filter { it.isLetterOrDigit() || it == '+' || it == '/' || it == '=' }
                            val png = try { android.util.Base64.decode(body, android.util.Base64.DEFAULT) } catch (e: Exception) { ByteArray(0) }
                            val bmp = if (png.size > 100) android.graphics.BitmapFactory.decodeByteArray(png, 0, png.size) else null
                            if (bmp != null) shots.add(ns to bmp)
                        }
                        if (shots.isEmpty()) {
                            sb.append("連拍：一張都沒拿到。${all.take(120)}\n")
                        } else {
                            val fw = shots[0].second.width / 2
                            val fh = shots[0].second.height / 2
                            val cols = 6
                            val rows = (shots.size + cols - 1) / cols
                            val sheet = android.graphics.Bitmap.createBitmap(fw * cols, fh * rows, android.graphics.Bitmap.Config.ARGB_8888)
                            val cv = android.graphics.Canvas(sheet)
                            val paint = android.graphics.Paint().apply { color = android.graphics.Color.YELLOW; textSize = 22f; isAntiAlias = true }
                            val line = android.graphics.Paint().apply { color = android.graphics.Color.DKGRAY }
                            val t0 = shots[0].first
                            for ((i, sh) in shots.withIndex()) {
                                val x = (i % cols) * fw
                                val y = (i / cols) * fh
                                cv.drawBitmap(sh.second, null, android.graphics.Rect(x, y, x + fw, y + fh), null)
                                cv.drawRect(x.toFloat(), y.toFloat(), x + fw.toFloat(), y + 1f, line)
                                cv.drawRect(x.toFloat(), y.toFloat(), x + 1f, y + fh.toFloat(), line)
                                cv.drawText(String.format(Locale.US, "%.1fs", (sh.first - t0) / 1e9), x + 4f, y + 22f, paint)
                            }
                            val stamp2 = SimpleDateFormat("MMdd-HHmmss", Locale.US).format(Date())
                            val pv = ContentValues().apply {
                                put(MediaStore.Images.Media.DISPLAY_NAME, "lens-shots-$stamp2.png")
                                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/RokidProbe")
                            }
                            val puri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, pv)
                            if (puri != null) contentResolver.openOutputStream(puri)?.use { sheet.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                            sb.append("連拍大圖：${shots.size} 張，前後 ${String.format(Locale.US, "%.1f", (shots.last().first - t0) / 1e9)} 秒，存到相簿 Pictures/RokidProbe/lens-shots-$stamp2.png（請傳這張）\n")
                            runOnUiThread { shot?.setImageBitmap(sheet) }
                            // 錄影程式錄到的是黑的，截圖卻看得到字。所以真正的影片改用這些截圖接起來：
                            // 每一張照它實際拍下的時間播，放出來的快慢就跟當時鏡片上一樣。
                            status("正在把連拍接成影片…（大約 ${((shots.last().first - t0) / 1e9).toInt() + 2} 秒）")
                            try {
                                val mp4 = shotsToMp4(shots)
                                val mv = ContentValues().apply {
                                    put(MediaStore.Video.Media.DISPLAY_NAME, "lens-video-$stamp2.mp4")
                                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                                    put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/RokidProbe")
                                }
                                val muri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, mv)
                                if (muri != null) contentResolver.openOutputStream(muri)?.use { it.write(mp4.readBytes()) }
                                sb.append("連拍接成的影片：${mp4.length() / 1024} KB，${shots.size} 格，存到相簿 Movies/RokidProbe/lens-video-$stamp2.mp4\n")
                                mp4.delete()
                            } catch (e: Exception) {
                                sb.append("接成影片失敗：${e.javaClass.simpleName} ${(e.message ?: "").take(120)}\n")
                            }
                        }
                    } catch (e: Exception) {
                        sb.append("連拍失敗：${e.javaClass.simpleName} ${(e.message ?: "").take(80)}\n")
                    }
                    try { d.disconnect() } catch (_: Exception) {}
                }
            } catch (e: Exception) {
                sb.append("失敗在「$stage」：${e.javaClass.simpleName} ${(e.message ?: "").take(160)}${e.cause?.let { "／" + it.javaClass.simpleName + " " + (it.message ?: "").take(100) } ?: ""}\n")
            }
            val stamp = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date())
            report = "Rokid 探測報告（錄影）$stamp\n\n$sb"
            status(report)
        }.start()
    }

    /**
     * 把連拍的截圖接成一段 mp4。每一格照它實際拍下的時間送進去（中間真的等那麼久），
     * 所以影片的快慢跟當時鏡片上一樣；15 秒的連拍就要花 15 秒左右來接。
     */
    private fun shotsToMp4(shots: List<Pair<Long, android.graphics.Bitmap>>): File {
        val w = shots[0].second.width / 2 * 2
        val h = shots[0].second.height / 2 * 2
        val out = File(cacheDir, "lens-video.mp4").apply { delete() }
        val fmt = android.media.MediaFormat.createVideoFormat("video/avc", w, h).apply {
            setInteger(android.media.MediaFormat.KEY_COLOR_FORMAT, android.media.MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(android.media.MediaFormat.KEY_BIT_RATE, 2_000_000)
            setInteger(android.media.MediaFormat.KEY_FRAME_RATE, 15)
            setInteger(android.media.MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val codec = android.media.MediaCodec.createEncoderByType("video/avc")
        codec.configure(fmt, null, null, android.media.MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = codec.createInputSurface()
        codec.start()
        val muxer = android.media.MediaMuxer(out.absolutePath, android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val info = android.media.MediaCodec.BufferInfo()
        var track = -1
        var started = false
        var firstPts = -1L
        fun drain(end: Boolean) {
            if (end) codec.signalEndOfInputStream()
            var idle = 0
            while (true) {
                val i = codec.dequeueOutputBuffer(info, if (end) 100_000L else 5_000L)
                if (i == android.media.MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (!end) return
                    if (++idle > 30) return
                } else if (i == android.media.MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                    started = true
                } else if (i >= 0) {
                    val buf = codec.getOutputBuffer(i)
                    val config = info.flags and android.media.MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (buf != null && started && !config && info.size > 0) {
                        if (firstPts < 0) firstPts = info.presentationTimeUs
                        info.presentationTimeUs = (info.presentationTimeUs - firstPts).coerceAtLeast(0)
                        muxer.writeSampleData(track, buf, info)
                    }
                    codec.releaseOutputBuffer(i, false)
                    if (info.flags and android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }
        try {
            val t0 = shots[0].first
            val begin = System.nanoTime()
            val dst = android.graphics.Rect(0, 0, w, h)
            // 最後一格多放半秒，不然影片一到最後一格就結束，看不到它
            val plan = shots.map { it.first - t0 to it.second } + listOf((shots.last().first - t0 + 500_000_000L) to shots.last().second)
            for ((at, bmp) in plan) {
                val wait = (at - (System.nanoTime() - begin)) / 1_000_000L
                if (wait > 0) Thread.sleep(wait)
                val c = surface.lockHardwareCanvas()
                try {
                    c.drawColor(android.graphics.Color.BLACK)
                    c.drawBitmap(bmp, null, dst, null)
                } finally {
                    surface.unlockCanvasAndPost(c)
                }
                drain(false)
            }
            drain(true)
        } finally {
            try { codec.stop() } catch (_: Exception) {}
            codec.release()
            surface.release()
            try { if (started) muxer.stop() } catch (_: Exception) {}
            muxer.release()
        }
        return out
    }

    /**
     * 用眼鏡自己的錄影功能錄鏡片畫面。
     * 眼鏡系統裡本來就有一個錄影服務，這裡做三件事：
     * 1. 把新版「設定小幫手」裝到眼鏡上（它裡面多了一小段，專門去請那個錄影服務開錄）
     * 2. 叫小幫手去請它錄 15 秒（等 5 秒才開始，讓你有時間切去別的地方）
     * 3. 把錄好的影片和過程紀錄拿回手機
     */
    private fun runRokidRecord(stopOnly: Boolean) {
        val ip = etIp.text.toString().trim()
        val port = etConn.text.toString().trim().toIntOrNull()
        if (ip.isEmpty() || port == null) {
            Toast.makeText(this, "位址和連線埠要填", Toast.LENGTH_LONG).show()
            return
        }
        status("正在連 $ip:$port …")
        Thread {
            val sb = StringBuilder("== 用眼鏡自己的錄影功能錄 $ip:$port ==\n")
            var stage = "開始"
            try {
                val d = WirelessAdb.get(this)
                fun reconnect(): Boolean {
                    for (i in 1..4) {
                        try { d.disconnect() } catch (_: Exception) {}
                        try { if (d.connect(ip, port)) return true } catch (_: Exception) {}
                        Thread.sleep(1500)
                    }
                    return false
                }
                stage = "連線"
                if (!reconnect()) {
                    sb.append("連不上眼鏡。先確認無線偵錯開著、連線埠對。\n")
                } else {
                  val out = "/sdcard/Movies/ScreenRecord/gt-lens.mp4"
                  val rlog = "/sdcard/Android/data/com.jj.glasshelper/files/rec.log"
                  if (!stopOnly) {
                    stage = "看眼鏡上的小幫手是哪一版"
                    val want = HELPER_WANT
                    val have = wadbRun(d, "dumpsys package com.jj.glasshelper | grep versionName", 10_000L)
                    sb.append("眼鏡上的小幫手：${have.trim().ifEmpty { "沒裝" }.take(60)}\n")
                    val svc = wadbRun(d, "dumpsys package com.rokid.os.sprite.record | grep -e versionName -e RecordingService | head -4", 10_000L)
                    sb.append("眼鏡的錄影服務：${svc.trim().replace("\n", "／").take(200)}\n")
                    if (helperOlder(have)) {
                        stage = "把新版小幫手送到眼鏡"
                        status("正在把新版小幫手送到眼鏡…")
                        val apk = assets.open("GlassHelper.apk").use { it.readBytes() }
                        d.openStream("exec:cat > /data/local/tmp/gh.apk").use { st ->
                            val os = st.openOutputStream()
                            var off = 0
                            while (off < apk.size) {
                                val n = minOf(32768, apk.size - off)
                                os.write(apk, off, n)
                                off += n
                            }
                            os.flush()
                        }
                        Thread.sleep(800)
                        if (!reconnect()) throw RuntimeException("送完檔案後連不回眼鏡")
                        val size = wadbRun(d, "wc -c < /data/local/tmp/gh.apk", 10_000L).trim().lineSequence().firstOrNull().orEmpty()
                        sb.append("送到眼鏡：$size／${apk.size} 位元組\n")
                        if (size.trim() != apk.size.toString()) throw RuntimeException("檔案沒送完整（$size／${apk.size}）")
                        stage = "安裝小幫手"
                        status("正在眼鏡上安裝小幫手…")
                        var inst = wadbRun(d, "pm install -r /data/local/tmp/gh.apk 2>&1", 90_000L)
                        if (inst.contains("UPDATE_INCOMPATIBLE") || inst.contains("signatures do not match")) {
                            // 舊的那份是另一次打包的，簽名不同，蓋不上去：先移除舊的小幫手再裝（它只是我們自己的小工具）
                            sb.append("舊的小幫手簽名不同，先移除再裝。\n")
                            wadbRun(d, "pm uninstall com.jj.glasshelper 2>&1", 30_000L)
                            inst = wadbRun(d, "pm install -r /data/local/tmp/gh.apk 2>&1", 90_000L)
                        }
                        wadbRun(d, "rm -f /data/local/tmp/gh.apk", 8_000L)
                        sb.append("安裝結果：${inst.trim().replace("\n", "／").take(200)}\n")
                        if (!inst.contains("Success")) throw RuntimeException("小幫手裝不上去")
                    }
                    // 給小幫手「改系統設定」的權限（給一次就一直有），並把它的開機服務叫起來：
                    // 之後眼鏡重開機，它會自己把無線偵錯打開、把新的連線埠報給手機上的 GlassTalk
                    val grant = wadbRun(d, "pm grant com.jj.glasshelper android.permission.WRITE_SECURE_SETTINGS 2>&1; dumpsys package com.jj.glasshelper | grep -c 'WRITE_SECURE_SETTINGS: granted=true'; am start-foreground-service -n com.jj.glasshelper/.BootService 2>&1 | tail -1", 20_000L)
                    sb.append("給小幫手權限、啟動開機服務：${grant.trim().replace("\n", "／").take(200)}\n")
                    stage = "交代錄影"
                    val job = "trap \"\" HUP; sleep 5; am start-foreground-service -n com.jj.glasshelper/.RecService --ei ms 300000 --es out $out"
                    val started = wadbRun(d, "rm -f $out $rlog; logcat -c; if command -v setsid >/dev/null 2>&1; then (setsid sh -c '$job' >/data/local/tmp/gt-rr.log 2>&1 </dev/null &); echo setsid; else (nohup sh -c '$job' >/data/local/tmp/gt-rr.log 2>&1 </dev/null &); echo nohup; fi; sleep 1", 12_000L)
                    sb.append("交代眼鏡：${started.trim().replace("\n", " ").take(60)}\n")
                    try { d.disconnect() } catch (_: Exception) {}
                    recMark(System.currentTimeMillis() + 4000L)
                    sb.append("5 秒後開始錄（上面那顆按鈕會倒數、計時）。錄夠了回來按「停止，把影片拿回來」。最長 5 分鐘，時間到它會自己停。\n注意：至少錄 20 秒，而且鏡片上要有畫面。太短或整段都是黑的，檔案不到 300 KB，眼鏡自己的錄影功能會把它丟掉。\n")
                  } else {
                    recMark(0L)
                    stage = "叫眼鏡停止錄影"
                    status("正在叫眼鏡停止錄影…")
                    val stop = wadbRun(d, "am start-foreground-service -n com.jj.glasshelper/.RecService --ez stop true 2>&1", 12_000L)
                    sb.append("叫它停：${stop.trim().replace("\n", "／").take(160)}\n")
                    // 等它把檔案收尾、搬到定位
                    Thread.sleep(6000)
                    stage = "回眼鏡拿影片"
                    status("回眼鏡拿影片…（影片越長等越久）")
                    if (!reconnect()) throw RuntimeException("回頭連不上眼鏡")
                    sb.append("啟動小幫手：${wadbRun(d, "cat /data/local/tmp/gt-rr.log 2>&1; rm -f /data/local/tmp/gt-rr.log", 8_000L).trim().replace("\n", "／").take(300)}\n")
                    sb.append("小幫手的紀錄：\n${wadbRun(d, "cat $rlog 2>&1", 10_000L).trim().take(2500)}\n")
                    sb.append("小幫手開機服務的紀錄：\n${wadbRun(d, "tail -12 /sdcard/Android/data/com.jj.glasshelper/files/boot.log 2>&1; echo port=\$(getprop service.adb.tls.port)", 10_000L).trim().take(1500)}\n")
                    reconnect()
                    sb.append("錄影服務自己的紀錄：\n${wadbRun(d, "logcat -d 2>/dev/null | grep -e RecordService -e ScreenRecordService -e glasshelper | tail -40", 20_000L).trim().take(4000)}\n")
                    reconnect()
                    sb.append("影片檔：${wadbRun(d, "ls -l /sdcard/Movies/ScreenRecord/ 2>&1", 8_000L).trim().replace("\n", "／").take(300)}\n")
                    val b64 = wadbRun(d, "base64 $out 2>/dev/null", 600_000L)
                    val clean = b64.substringBefore("（失敗").filter { it.isLetterOrDigit() || it == '+' || it == '/' || it == '=' }
                    val bytes = try { android.util.Base64.decode(clean, android.util.Base64.DEFAULT) } catch (e: Exception) { ByteArray(0) }
                    if (bytes.size < 2000) {
                        if (sb.contains("less than 300 KB"))
                            sb.insert(0, "這次沒有影片：錄得太短，或鏡片上幾乎沒有畫面，檔案不到 300 KB，被眼鏡自己的錄影功能丟掉了（這是它的規矩，不是壞掉）。\n再錄一次：至少 20 秒，而且讓鏡片上有東西在動（叫 Hi Rokid、或讓字幕跑）。\n\n")
                        sb.append("影片沒拿到（只有 ${bytes.size} 位元組）。\n")
                    } else {
                        val stamp = SimpleDateFormat("MMdd-HHmmss", Locale.US).format(Date())
                        val vv = ContentValues().apply {
                            put(MediaStore.Video.Media.DISPLAY_NAME, "lens-rokid-$stamp.mp4")
                            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/RokidProbe")
                        }
                        val vuri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, vv)
                        if (vuri != null) contentResolver.openOutputStream(vuri)?.use { it.write(bytes) }
                        sb.append("影片：${bytes.size / 1024} KB，存到相簿 Movies/RokidProbe/lens-rokid-$stamp.mp4（請打開看是不是黑的）\n")
                        // 抽幾格排成一張圖，一眼就看得出有沒有畫面
                        try {
                            val f = File(cacheDir, "rr.mp4").apply { writeBytes(bytes) }
                            val mmr = android.media.MediaMetadataRetriever()
                            mmr.setDataSource(f.absolutePath)
                            val durMs = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 15000L
                            val frames = ArrayList<android.graphics.Bitmap>()
                            var t = 0L
                            val step = maxOf(1000L, durMs / 30)
                            while (t < durMs && frames.size < 30) {
                                mmr.getFrameAtTime(t * 1000, android.media.MediaMetadataRetriever.OPTION_CLOSEST)?.let { frames.add(it) }
                                t += step
                            }
                            mmr.release(); f.delete()
                            if (frames.isNotEmpty()) {
                                val fw = frames[0].width / 2; val fh = frames[0].height / 2; val cols = 6
                                val rows = (frames.size + cols - 1) / cols
                                val sheet = android.graphics.Bitmap.createBitmap(fw * cols, fh * rows, android.graphics.Bitmap.Config.ARGB_8888)
                                val cv = android.graphics.Canvas(sheet)
                                for ((i, fr) in frames.withIndex()) {
                                    val x = (i % cols) * fw; val y = (i / cols) * fh
                                    cv.drawBitmap(fr, null, android.graphics.Rect(x, y, x + fw, y + fh), null)
                                }
                                val pv = ContentValues().apply {
                                    put(MediaStore.Images.Media.DISPLAY_NAME, "lens-rokid-$stamp.png")
                                    put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/RokidProbe")
                                }
                                val puri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, pv)
                                if (puri != null) {
                                    contentResolver.openOutputStream(puri)?.use { sheet.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                                    // 12-24：抽格圖原本只存相簿、沒附在信裡，Claude 看不到。現在跟報告一起寄。
                                    shotUris.clear(); shotUris.add(puri)
                                }
                                sb.append("抽格圖：${frames.size} 格（每 ${step / 1000} 秒一格），已附在信裡，也存到相簿 Pictures/RokidProbe/lens-rokid-$stamp.png\n")
                                runOnUiThread { shot?.setImageBitmap(sheet) }
                            }
                        } catch (e: Exception) {
                            sb.append("抽格失敗：${e.javaClass.simpleName} ${(e.message ?: "").take(80)}\n")
                        }
                    }
                    try { d.disconnect() } catch (_: Exception) {}
                  }
                }
            } catch (e: Exception) {
                sb.append("失敗在「$stage」：${e.javaClass.simpleName} ${(e.message ?: "").take(160)}\n")
            }
            val stamp = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date())
            report = "Rokid 探測報告（眼鏡自己的錄影${if (stopOnly) "：停止並拿回" else "：開始"}）$stamp\n\n$sb"
            status(report)
        }.start()
    }

    /**
     * 小實驗：請眼鏡上的小幫手直接在鏡片畫一張圖（線條、圓、漸層、點陣圖），看住在眼鏡裡的 App 畫不畫得出真的圖。
     * 只是顯示 15 秒，不改眼鏡任何設定。順便從眼鏡截一張圖回來，存到相簿，Claude 也看得到結果。
     */
    private fun runPicTest() {
        val ip = etIp.text.toString().trim()
        val port = etConn.text.toString().trim().toIntOrNull()
        if (ip.isEmpty() || port == null) {
            Toast.makeText(this, "位址和連線埠要填", Toast.LENGTH_LONG).show()
            return
        }
        status("正在連 $ip:$port …")
        Thread {
            val sb = StringBuilder("== 鏡片圖片測試 $ip:$port ==\n")
            var stage = "開始"
            try {
                val d = WirelessAdb.get(this)
                fun reconnect(): Boolean {
                    for (i in 1..4) {
                        try { d.disconnect() } catch (_: Exception) {}
                        try { if (d.connect(ip, port)) return true } catch (_: Exception) {}
                        Thread.sleep(1500)
                    }
                    return false
                }
                stage = "連線"
                if (!reconnect()) {
                    sb.append("連不上眼鏡。先確認無線偵錯開著、連線埠對。\n")
                } else {
                    stage = "看眼鏡上的小幫手是哪一版"
                    val want = HELPER_WANT
                    val have = wadbRun(d, "dumpsys package com.jj.glasshelper | grep versionName", 10_000L)
                    sb.append("眼鏡上的小幫手：${have.trim().ifEmpty { "沒裝" }.take(60)}\n")
                    if (helperOlder(have)) {
                        stage = "把新版小幫手送到眼鏡"
                        status("正在把新版小幫手送到眼鏡…")
                        val apk = assets.open("GlassHelper.apk").use { it.readBytes() }
                        d.openStream("exec:cat > /data/local/tmp/gh.apk").use { st ->
                            val os = st.openOutputStream()
                            var off = 0
                            while (off < apk.size) {
                                val n = minOf(32768, apk.size - off)
                                os.write(apk, off, n)
                                off += n
                            }
                            os.flush()
                        }
                        Thread.sleep(800)
                        if (!reconnect()) throw RuntimeException("送完檔案後連不回眼鏡")
                        val size = wadbRun(d, "wc -c < /data/local/tmp/gh.apk", 10_000L).trim().lineSequence().firstOrNull().orEmpty()
                        sb.append("送到眼鏡：$size／${apk.size} 位元組\n")
                        if (size.trim() != apk.size.toString()) throw RuntimeException("檔案沒送完整（$size／${apk.size}）")
                        stage = "安裝小幫手"
                        status("正在眼鏡上安裝小幫手…")
                        val inst = wadbRun(d, "pm install -r /data/local/tmp/gh.apk 2>&1", 90_000L)
                        wadbRun(d, "rm -f /data/local/tmp/gh.apk", 8_000L)
                        sb.append("安裝結果：${inst.trim().replace("\n", "／").take(200)}\n")
                        if (!inst.contains("Success")) throw RuntimeException("小幫手裝不上去")
                        // 重裝之後開機服務跟無障礙會停掉，照錄影那顆的做法叫回來
                        val grant = wadbRun(d, "pm grant com.jj.glasshelper android.permission.WRITE_SECURE_SETTINGS 2>&1; am start-foreground-service -n com.jj.glasshelper/.BootService 2>&1 | tail -1", 20_000L)
                        sb.append("給權限、啟動開機服務：${grant.trim().replace("\n", "／").take(200)}\n")
                    }
                    stage = "叫小幫手畫圖"
                    status("請看鏡片：圖應該出現了（15 秒）…")
                    val plog = "/sdcard/Android/data/com.jj.glasshelper/files/pic.log"
                    val st = wadbRun(d, "rm -f $plog; input keyevent KEYCODE_WAKEUP; am start -n com.jj.glasshelper/.PicActivity --ei ms 15000 2>&1", 15_000L)
                    sb.append("啟動：${st.trim().replace("\n", "／").take(300)}\n")
                    Thread.sleep(3500)
                    stage = "看現在鏡片最前面是誰"
                    sb.append("最前面的畫面：${wadbRun(d, "dumpsys activity activities | grep -e topResumedActivity -e mResumedActivity | head -3", 10_000L).trim().replace("\n", "／").take(300)}\n")
                    sb.append("螢幕狀態：${wadbRun(d, "dumpsys power | grep -e mWakefulness= -e 'Display Power' | head -3", 10_000L).trim().replace("\n", "／").take(200)}\n")
                    stage = "從眼鏡截圖"
                    val b64 = wadbRun(d, "screencap -p 2>/dev/null | base64", 60_000L)
                    val clean = b64.substringBefore("（失敗").filter { it.isLetterOrDigit() || it == '+' || it == '/' || it == '=' }
                    val bytes = try { android.util.Base64.decode(clean, android.util.Base64.DEFAULT) } catch (e: Exception) { ByteArray(0) }
                    if (bytes.size < 500) {
                        sb.append("截圖沒拿到（只有 ${bytes.size} 位元組）。\n")
                    } else {
                        val stamp = SimpleDateFormat("MMdd-HHmmss", Locale.US).format(Date())
                        val pv = ContentValues().apply {
                            put(MediaStore.Images.Media.DISPLAY_NAME, "lens-pic-test-$stamp.png")
                            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/RokidProbe")
                        }
                        val puri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, pv)
                        if (puri != null) contentResolver.openOutputStream(puri)?.use { it.write(bytes) }
                        sb.append("截圖：${bytes.size / 1024} KB，存到相簿 Pictures/RokidProbe/lens-pic-test-$stamp.png（請把這張傳給 Claude）\n")
                        try {
                            val bm = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                            if (bm != null) runOnUiThread { shot?.setImageBitmap(bm) }
                        } catch (_: Exception) {
                        }
                    }
                    Thread.sleep(13_000)
                    if (reconnect()) {
                        sb.append("小幫手畫圖的紀錄：\n${wadbRun(d, "cat $plog 2>&1", 10_000L).trim().take(1200)}\n")
                        sb.append("結束後最前面的畫面：${wadbRun(d, "dumpsys activity activities | grep -e topResumedActivity | head -2", 10_000L).trim().replace("\n", "／").take(200)}\n")
                    }
                    try { d.disconnect() } catch (_: Exception) {}
                }
            } catch (e: Exception) {
                sb.append("失敗在「$stage」：${e.javaClass.simpleName} ${(e.message ?: "").take(160)}\n")
            }
            val stamp = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date())
            report = "Rokid 探測報告（鏡片圖片測試）$stamp\n\n$sb"
            status(report)
        }.start()
    }


    // 探測裡帶的小幫手是哪一版（跟 glasshelper/build.gradle.kts 的 versionName 一樣）
    private val HELPER_WANT = "0.35.1"

    // 眼鏡上的小幫手比這裡帶的舊（或沒裝）才要裝。一樣新或更新就不動——
    // 12-25 踩到：探測是舊的、眼鏡上的小幫手比較新，硬裝會被眼鏡拒絕（VERSION_DOWNGRADE），整個流程卡在第一步。
    private fun helperOlder(have: String): Boolean {
        val m = Regex("versionName=([0-9]+)\\.([0-9]+)\\.([0-9]+)").find(have) ?: return true
        val a = m.groupValues.drop(1).map { it.toInt() }
        val b = HELPER_WANT.split(".").map { it.toIntOrNull() ?: 0 }
        for (i in 0..2) { if (a[i] != b.getOrElse(i) { 0 }) return a[i] < b.getOrElse(i) { 0 } }
        return false
    }

    /**
     * 小實驗（眼鏡 App 第一步）：眼鏡上的小幫手主動連到手機，手機送一行字、一張圖過去，小幫手直接畫在鏡片最上層。
     * 要回答的五個問題：疊層蓋不蓋得住桌面、睡著叫不叫得醒、熱點上連不連得到、鏡腿的鍵收不收得到、連著穩不穩。
     * 不改眼鏡的設定；中間會讓鏡片睡一下再叫醒（看叫不叫得醒）。完全不碰 GlassTalk。
     */
    private fun runLinkTest(keysOnly: Boolean = false, withRec: Boolean = false, capOnly: Boolean = false, cardOnly: Boolean = false) {
        val ip = etIp.text.toString().trim()
        val port = etConn.text.toString().trim().toIntOrNull()
        if (ip.isEmpty() || port == null) {
            Toast.makeText(this, "位址和連線埠要填", Toast.LENGTH_LONG).show()
            return
        }
        status("正在連 $ip:$port …")
        report = ""; testRunning = true; shotUris.clear()
        Thread {
            val title = if (cardOnly) "天氣卡小實驗" else if (capOnly) "字幕小實驗" else if (keysOnly) (if (withRec) "攔鍵小實驗＋錄影" else "攔鍵小實驗") else "鏡片連線小實驗"
            val sb = StringBuilder("== $title $ip:$port ==\n")
            var stage = "開始"
            var server: java.net.ServerSocket? = null
            var sock: java.net.Socket? = null
            try {
                val d = WirelessAdb.get(this)
                fun reconnect(): Boolean {
                    for (i in 1..4) {
                        try { d.disconnect() } catch (_: Exception) {}
                        try { if (d.connect(ip, port)) return true } catch (_: Exception) {}
                        Thread.sleep(1500)
                    }
                    return false
                }
                fun one(cmd: String, ms: Long = 10_000L) = wadbRun(d, cmd, ms).trim().replace("\n", "／")
                fun saveShot(tag: String) {
                    val b64 = wadbRun(d, "screencap -p 2>/dev/null | base64", 60_000L)
                    val clean = b64.substringBefore("（失敗").filter { it.isLetterOrDigit() || it == '+' || it == '/' || it == '=' }
                    val bytes = try { android.util.Base64.decode(clean, android.util.Base64.DEFAULT) } catch (e: Exception) { ByteArray(0) }
                    if (bytes.size < 500) { sb.append("  截圖沒拿到（只有 ${bytes.size} 位元組）\n"); return }
                    val stamp = SimpleDateFormat("MMdd-HHmmss", Locale.US).format(Date())
                    val name = "lens-link-$tag-$stamp.png"
                    val pv = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, name)
                        put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                        put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/RokidProbe")
                    }
                    val puri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, pv)
                    if (puri != null) { contentResolver.openOutputStream(puri)?.use { it.write(bytes) }; shotUris.add(puri) }
                    // 截圖是不是全黑，手機自己先看一下（Claude 看不到相簿，至少報告裡有數字）
                    var lit = -1
                    try {
                        val bm = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        if (bm != null) {
                            var n = 0
                            val px = IntArray(bm.width * bm.height)
                            bm.getPixels(px, 0, bm.width, 0, 0, bm.width, bm.height)
                            for (c in px) if (((c shr 8) and 0xFF) > 40) n++
                            lit = n
                            runOnUiThread { shot?.setImageBitmap(bm) }
                        }
                    } catch (_: Exception) {
                    }
                    sb.append("  截圖 ${bytes.size / 1024} KB，亮的點有 $lit 個，存到相簿 Pictures/RokidProbe/$name\n")
                }
                stage = "連線"
                if (!reconnect()) {
                    sb.append("連不上眼鏡（無線偵錯）。先確認它開著、連線埠對。\n")
                } else {
                    // 先把手機這邊的門開好，眼鏡一起來就連得到
                    stage = "在手機上開門"
                    server = java.net.ServerSocket()
                    server.reuseAddress = true
                    try {
                        server.bind(java.net.InetSocketAddress(47820))
                    } catch (e: java.net.BindException) {
                        throw RuntimeException("手機上那條線被佔用了。多半是 GlassTalk 的「字幕改由小幫手畫」開著：請到 GlassTalk 設定把它取消打勾、按儲存，再按一次這顆。測完再勾回去。")
                    }
                    server.soTimeout = 45_000
                    val mine = ArrayList<String>()
                    try {
                        for (ni in java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())) {
                            if (!ni.isUp || ni.isLoopback) continue
                            for (a in java.util.Collections.list(ni.inetAddresses)) if (a is java.net.Inet4Address) mine.add("${ni.name}=${a.hostAddress}")
                        }
                    } catch (_: Exception) {
                    }
                    sb.append("手機的位址：${mine.joinToString(" ")}\n")
                    sb.append("眼鏡的路由：${one("ip route | head -4")}\n")

                    stage = "看眼鏡上的小幫手是哪一版"
                    val have = wadbRun(d, "dumpsys package com.jj.glasshelper | grep versionName", 10_000L)
                    sb.append("眼鏡上的小幫手：${have.trim().ifEmpty { "沒裝" }.take(60)}\n")
                    if (helperOlder(have)) {
                        stage = "把新版小幫手送到眼鏡"
                        status("正在把新版小幫手送到眼鏡…")
                        val apk = assets.open("GlassHelper.apk").use { it.readBytes() }
                        d.openStream("exec:cat > /data/local/tmp/gh.apk").use { st ->
                            val os = st.openOutputStream()
                            var off = 0
                            while (off < apk.size) {
                                val n = minOf(32768, apk.size - off)
                                os.write(apk, off, n)
                                off += n
                            }
                            os.flush()
                        }
                        Thread.sleep(800)
                        if (!reconnect()) throw RuntimeException("送完檔案後連不回眼鏡")
                        val size = wadbRun(d, "wc -c < /data/local/tmp/gh.apk", 10_000L).trim().lineSequence().firstOrNull().orEmpty()
                        if (size.trim() != apk.size.toString()) throw RuntimeException("檔案沒送完整（$size／${apk.size}）")
                        stage = "安裝小幫手"
                        status("正在眼鏡上安裝小幫手…")
                        val inst = wadbRun(d, "pm install -r /data/local/tmp/gh.apk 2>&1", 90_000L)
                        wadbRun(d, "rm -f /data/local/tmp/gh.apk", 8_000L)
                        sb.append("安裝結果：${inst.trim().replace("\n", "／").take(200)}\n")
                        if (!inst.contains("Success")) throw RuntimeException("小幫手裝不上去")
                        sb.append("給權限、啟動開機服務：${one("pm grant com.jj.glasshelper android.permission.WRITE_SECURE_SETTINGS 2>&1; am start-foreground-service -n com.jj.glasshelper/.BootService 2>&1 | tail -1", 20_000L).take(200)}\n")
                    }
                    sb.append("無障礙開著的服務：${one("settings get secure enabled_accessibility_services").take(200)}\n")

                    stage = "等眼鏡連過來"
                    status("等眼鏡上的小幫手連過來（最多 45 秒）…")
                    val tWait = System.currentTimeMillis()
                    sock = try { server.accept() } catch (e: java.net.SocketTimeoutException) { null }
                    if (sock == null) {
                        sb.append("【問題二：連不到】等了 45 秒，眼鏡沒有連過來。\n")
                        sb.append("  無障礙開著的服務（再看一次）：${one("settings get secure enabled_accessibility_services").take(200)}\n")
                        sb.append("  小幫手的行程：${one("ps -A | grep glasshelper").take(200)}\n")
                        sb.append("  眼鏡看得到手機嗎：${one("ping -c 2 -W 2 ${mine.firstOrNull { it.startsWith("ap") || it.startsWith("wlan") || it.startsWith("swlan") }?.substringAfter('=') ?: "192.168.47.1"} 2>&1 | tail -2", 12_000L).take(200)}\n")
                    } else {
                        val s = sock
                        s.tcpNoDelay = true
                        sb.append("【問題二：連得到】眼鏡在 ${(System.currentTimeMillis() - tWait) / 100 / 10.0} 秒後連過來了，來自 ${s.inetAddress.hostAddress}\n")
                        val q = java.util.concurrent.LinkedBlockingQueue<String>()
                        val keys = java.util.concurrent.CopyOnWriteArrayList<String>()
                        var lastKt = 0L
                        val lines = java.util.concurrent.CopyOnWriteArrayList<String>()   // 鍵名＋是攔下還是放行
                        val os = s.getOutputStream()
                        Thread {
                            try {
                                val br = s.getInputStream().bufferedReader(Charsets.UTF_8)
                                while (true) {
                                    val l = br.readLine() ?: break
                                    if (l.startsWith("KEY ")) { keys.add(l.substring(4).substringBefore(' ')); val w = l.split(' '); val kt = w.getOrNull(2)?.toLongOrNull() ?: 0L; val gap = if (lastKt == 0L || kt == 0L) "" else "（+${kt - lastKt} 毫秒）"; lastKt = kt; lines.add(w.getOrElse(1) { "?" }.removePrefix("KEY_") + " " + w.getOrElse(3) { "" } + gap) } else { if (l.startsWith("HIDDEN")) lines.add("〔畫面關掉：${l.removePrefix("HIDDEN ")}〕"); q.offer(l) }
                                }
                            } catch (_: Exception) {
                            }
                            q.offer("CLOSED")
                        }.apply { isDaemon = true }.start()
                        fun tx(line: String) { synchronized(os) { os.write((line + "\n").toByteArray(Charsets.UTF_8)); os.flush() } }
                        fun waitFor(prefix: String, ms: Long): String? {
                            val end = System.currentTimeMillis() + ms
                            while (true) {
                                val left = end - System.currentTimeMillis()
                                if (left <= 0) return null
                                val l = q.poll(left, java.util.concurrent.TimeUnit.MILLISECONDS) ?: return null
                                if (l.startsWith(prefix)) return l
                                if (l == "CLOSED") { q.offer(l); return null }
                                if (l.startsWith("ERR")) sb.append("  眼鏡回報：$l\n")
                            }
                        }
                        fun b64(t: String) = android.util.Base64.encodeToString(t.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
                        fun pings(n: Int, gapMs: Long): String {
                            val rt = ArrayList<Long>()
                            var lost = 0
                            for (i in 1..n) {
                                val t0 = System.nanoTime()
                                try { tx("PING $i") } catch (_: Exception) { lost++; continue }
                                if (waitFor("PONG $i", 2000) != null) rt.add((System.nanoTime() - t0) / 1_000_000) else lost++
                                if (gapMs > 0) Thread.sleep(gapMs)
                            }
                            return if (rt.isEmpty()) "全部沒回（$lost 次）" else "來回 ${rt.size} 次，最快 ${rt.min()} 毫秒、平均 ${rt.sum() / rt.size} 毫秒、最慢 ${rt.max()} 毫秒，沒回 $lost 次"
                        }

                        stage = "打招呼"
                        sb.append("眼鏡說：${waitFor("HELLO", 5000) ?: "（沒打招呼）"}\n")
                        sb.append("一來一回要多久：${pings(10, 100)}\n")

                        if (cardOnly) {
                            // ── 天氣卡小實驗：送假的天氣資料給小幫手，看兩種卡片畫出來跟設計圖像不像 ──
                            // 使用者不用做動作。左上角會標「測試」，免得跟真的字幕搞混。
                            reconnect()
                            one("input keyevent KEYCODE_WAKEUP")
                            Thread.sleep(600)
                            fun base(user: String, body: String) = org.json.JSONObject()
                                .put("user", user).put("body", body).put("card", "").put("step", "").put("clock", "09:20  ☁ 17°")
                                .put("batt", "100").put("charging", false).put("temple", true).put("size", 15).put("tag", "測試畫面，不是真的")
                            fun day(d: String, ic: String, hi: Int, lo: Int) = org.json.JSONObject().put("d", d).put("icon", ic).put("hi", "$hi°").put("lo", "$lo°")
                            fun hr(h: String, t: Int, r: Int) = org.json.JSONObject().put("h", h).put("t", t).put("rain", r)
                            fun wxTop() = org.json.JSONObject().put("place", "基隆市 · 今天").put("icon", "partly").put("temp", "17°")
                                .put("cond", "多雲時陰").put("range", "15° ~ 19°").put("rain", "降雨 60%")
                            fun shot(tag: String, what: String, js: org.json.JSONObject) {
                                sb.append("\n【$what】\n")
                                tx("CAP 20000 1 " + b64(js.toString()))
                                sb.append("  眼鏡回報：${waitFor("SHOWN", 4000) ?: "（沒回報畫出來）"}\n")
                                Thread.sleep(1200)
                                reconnect()
                                saveShot(tag)
                            }
                            status("請看鏡片：會換四個有天氣卡的畫面，左上角有「測試」，不用做任何事（約 20 秒）…")
                            val body2 = "基隆今天多雲，下午可能有短暫雨，\n出門帶把傘比較保險。"
                            shot("card1", "一：A 卡（今天＋未來五天），跟設計圖同一組字", base("今天基隆天氣怎樣", body2).put("wx", wxTop().put("days", org.json.JSONArray()
                                .put(day("週五", "rain", 16, 14)).put(day("週六", "rain", 15, 13)).put(day("週日", "cloud", 17, 14)).put(day("週一", "partly", 19, 15)).put(day("週二", "sun", 21, 16)))))
                            shot("card2", "二：B 卡（今天＋每三小時），跟設計圖同一組字", base("今天基隆天氣怎樣", body2).put("wx", wxTop().put("hours", org.json.JSONArray()
                                .put(hr("9時", 17, 20)).put(hr("12時", 19, 40)).put(hr("15時", 18, 60)).put(hr("18時", 17, 60)).put(hr("21時", 16, 30)).put(hr("0時", 15, 20)))))
                            shot("card3", "三：A 卡配很長的回答（看卡片跟字幕擠不擠）", base("這禮拜天氣怎麼樣，我想帶女兒出去玩", "這禮拜前半段都會下雨，週五週六最明顯，氣溫也偏低，只有十五六度。週日開始轉陰，週一週二出太陽，回到二十度上下。要出去玩的話，週一週二最適合。").put("wx", wxTop().put("place", "基隆市 · 這禮拜").put("days", org.json.JSONArray()
                                .put(day("週五", "rain", 16, 14)).put(day("週六", "rain", 15, 13)).put(day("週日", "cloud", 17, 14)).put(day("週一", "partly", 19, 15)).put(day("週二", "sun", 21, 16)))))
                            shot("card4", "四：B 卡，大晴天、溫差大（看折線上下的範圍）", base("今天會很熱嗎", "中午最熱，三十二度。").put("wx", org.json.JSONObject().put("place", "台北市 · 今天").put("icon", "sun").put("temp", "28°")
                                .put("cond", "晴").put("range", "22° ~ 32°").put("rain", "降雨 0%").put("hours", org.json.JSONArray()
                                .put(hr("6時", 22, 0)).put(hr("9時", 26, 0)).put(hr("12時", 32, 0)).put(hr("15時", 31, 0)).put(hr("18時", 27, 5)).put(hr("21時", 24, 10)))))
                            tx("HIDE"); waitFor("HIDDEN", 2000)
                            sb.append("\n四張截圖已附在這封信裡（相簿 Pictures/RokidProbe/lens-link-card1 到 card4）。像不像由 Claude 看圖判斷。\n")
                        } else
                        if (capOnly) {
                            // ── 字幕小實驗：送幾組假的字幕給小幫手，看它畫出來跟 GlassTalk 現在的排法像不像 ──
                            // 使用者不用做任何動作。每一張都截圖，寄報告時自動附上。
                            reconnect()
                            one("input keyevent KEYCODE_WAKEUP")
                            Thread.sleep(600)
                            fun cap(tag: String, what: String, js: org.json.JSONObject) {
                                sb.append("\n【$what】\n")
                                tx("CAP 20000 1 " + b64(js.toString()))
                                sb.append("  眼鏡回報：${waitFor("SHOWN", 4000) ?: "（沒回報畫出來）"}\n")
                                Thread.sleep(1200)
                                reconnect()
                                saveShot(tag)
                            }
                            status("請看鏡片：會換四個字幕畫面，不用做任何事（約 20 秒）…")
                            cap("cap1", "一：跟設計圖同一組字（回答三行、有卡片、思考中、電量 100、鏡腿記號）", org.json.JSONObject()
                                .put("user", "那清單更新了嗎")
                                .put("body", "靜音這一塊定下來了，127 版不用再換。\n螢幕亮著、停在口袋模式就會靜到。\n清單我也補上去了。")
                                .put("card", "📄 GlassTalk 踩過的坑跟決定 文件")
                                .put("step", "思考中…").put("clock", "15:22  ☀ 20°")
                                .put("batt", "100").put("charging", false).put("temple", true).put("size", 15))
                            cap("cap2", "二：回答很長（看往上長、自動換行），充電中，電量 45", org.json.JSONObject()
                                .put("user", "幫我把今天做的事情整理一下，然後告訴我下一步要做什麼")
                                .put("body", "今天做了四件事。第一，眼鏡上的小幫手可以主動連回手機。第二，鏡片可以由小幫手自己畫字跟畫圖。第三，鏡腿的鍵攔得住，點三下可以關掉畫面。第四，眼鏡重開機之後它會自己起來。下一步是把字幕搬過來，先做成開關，預設關著。")
                                .put("card", "").put("step", "").put("clock", "09:20  ☁ 17°")
                                .put("batt", "45").put("charging", true).put("temple", true).put("size", 15))
                            cap("cap3", "三：只有使用者那句（Claude 還沒回），沒有鏡腿記號，電量 ?77", org.json.JSONObject()
                                .put("user", "我：今天天氣怎麼樣")
                                .put("body", "").put("card", "").put("step", "聆聽中…").put("clock", "09:20  ☂ 15°")
                                .put("batt", "?77").put("charging", false).put("temple", false).put("size", 15))
                            cap("cap4", "四：電量 8、兩張卡片、回答一行", org.json.JSONObject()
                                .put("user", "好")
                                .put("body", "報告做好了，放在聊天裡。")
                                .put("card", "📄 Nexus 玩家現況報告 文件\n📄 GlassTalk 踩過的坑跟決定 文件")
                                .put("step", "").put("clock", "23:59  ☀ 9°")
                                .put("batt", "8").put("charging", false).put("temple", true).put("size", 15))
                            tx("HIDE"); waitFor("HIDDEN", 2000)
                            sb.append("\n四張截圖已附在這封信裡（也存在相簿 Pictures/RokidProbe/lens-link-cap1 到 cap4）。像不像由 Claude 看圖判斷。\n")
                        } else
                        if (keysOnly) {
                            // ── 攔鍵小實驗：我們的畫面開著時，鏡腿的鍵不該漏給 Rokid；點三下要能關掉 ──
                            // 無線偵錯那條線等久了會斷，問之前先接回來，問不到就再接一次
                            fun ask(cmd: String): String {
                                var r = one(cmd)
                                if (r.contains("失敗") || r.isEmpty()) { reconnect(); r = one(cmd) }
                                return r
                            }
                            fun top() = ask("dumpsys activity activities | grep topResumedActivity | head -1").substringAfter("u0 ").substringBefore(" t").take(90)
                            fun stat(): String { tx("STAT"); return waitFor("STAT", 3000) ?: "?" }
                            reconnect()
                            one("input keyevent KEYCODE_WAKEUP")
                            Thread.sleep(800)
                            // ── 順便錄影：請眼鏡自己的錄影功能把整段錄下來（JJ 要求測試都要錄）──
                            // 上次手動「先錄再跑」會卡住，原因還不知道。所以這裡在連線已經通了之後才開錄，
                            // 而且開錄之後如果畫面畫不出來，就自己把錄影停掉、不錄照樣把測試做完，並在報告裡寫清楚卡在哪。
                            val vout = "/sdcard/Movies/ScreenRecord/gt-keys.mp4"
                            val rlog = "/sdcard/Android/data/com.jj.glasshelper/files/rec.log"
                            var recOn = false
                            val tRec = System.currentTimeMillis()
                            if (withRec) {
                            sb.append("\n【錄影】\n")
                            sb.append("  請眼鏡開錄：${ask("rm -f $vout $rlog; am start-foreground-service -n com.jj.glasshelper/.RecService --ei ms 90000 --es out $vout 2>&1 | tail -1").take(160)}\n")
                            recOn = true
                            Thread.sleep(2500)
                            sb.append("  開錄後小幫手的紀錄：${ask("cat $rlog 2>&1").take(400)}\n")
                            sb.append("  開錄後連線還通嗎：${pings(3, 100)}\n")
                            }
                            fun stopRec(why: String) {
                                if (!recOn) return
                                recOn = false
                                sb.append("  停止錄影（$why），錄了 ${(System.currentTimeMillis() - tRec) / 1000} 秒：${ask("am start-foreground-service -n com.jj.glasshelper/.RecService --ez stop true 2>&1 | tail -1").take(120)}\n")
                            }
                            val top0 = top()
                            sb.append("\n【第一段：點一下、滑一下，Rokid 不該有反應】\n  開始前最前面的畫面：$top0\n")
                            keys.clear(); lines.clear()
                            status("請看鏡片照著做：點一下鏡腿，再往前滑一下（12 秒）…")
                            tx("SHOW 30000 1 " + b64("第一段（12 秒）\n\n請點一下鏡腿，\n放開，\n再往前滑一下。\n\n翻譯不應該跳出來。"))
                            var sh1 = waitFor("SHOWN", 4000)
                            if (sh1 == null) {
                                sb.append("  ※ 錄影開著的時候，畫面沒有畫出來。先把錄影停掉，再畫一次。\n")
                                sb.append("    當時連線：${pings(2, 100)}\n")
                                stopRec("錄影開著時畫不出來")
                                Thread.sleep(4000)
                                tx("SHOW 30000 1 " + b64("第一段（12 秒）\n\n請點一下鏡腿，\n放開，\n再往前滑一下。\n\n翻譯不應該跳出來。"))
                                sh1 = waitFor("SHOWN", 5000)
                            }
                            sb.append("  眼鏡回報：${sh1 ?: "（沒回報畫出來）"}\n")
                            Thread.sleep(12_000)
                            val k1 = lines.toList()
                            val st1 = stat()
                            val top1 = top()
                            sb.append("  收到的鍵：${if (k1.isEmpty()) "（一個都沒有）" else k1.joinToString("、")}\n")
                            sb.append("  12 秒後我們的畫面：$st1\n  12 秒後最前面的畫面：$top1\n")
                            saveShot("keys1")
                            val leak = top1 != top0
                            val still = st1.contains("shown=true")
                            val eaten1 = k1.count { it.contains(" eaten") }
                            sb.append("  【判斷】" + when {
                                k1.isEmpty() -> "這 12 秒一個鍵都沒收到，判斷不了（可能沒點到，或鍵根本沒經過小幫手）。"
                                leak -> "沒攔住：最前面的畫面變了（$top0 → $top1），Rokid 還是收到了。"
                                !still -> "我們的畫面不見了，要看上面的紀錄是誰關的。"
                                else -> "攔住了：收到 ${k1.size} 個鍵（攔下 $eaten1 個），最前面的畫面沒變，我們的畫面還在。"
                            } + "\n")

                            sb.append("\n【第二段：點三下，我們的畫面要關掉】\n")
                            keys.clear(); lines.clear()
                            status("請看鏡片照著做：連點三下鏡腿（15 秒內）…")
                            tx("SHOW 30000 1 " + b64("第二段（15 秒內）\n\n請連點三下鏡腿。\n\n這個畫面應該會關掉，\n回到 Rokid。\n\n關掉之後，\n請再點一下鏡腿。"))
                            waitFor("SHOWN", 4000)
                            val hid = waitFor("HIDDEN", 15_000)
                            Thread.sleep(1500)
                            val k2 = lines.toList()
                            sb.append("  收到的鍵：${if (k2.isEmpty()) "（一個都沒有）" else k2.joinToString("、")}\n")
                            sb.append("  眼鏡回報：${hid ?: "（15 秒內沒有關掉）"}\n")
                            val st2 = stat()
                            val top2 = top()
                            sb.append("  之後我們的畫面：$st2\n  之後最前面的畫面：$top2\n")
                            saveShot("keys2")
                            sb.append("  【判斷】" + when {
                                hid != null && hid.contains("triple-tap") && top2 == top0 -> "過了：點三下把我們的畫面關掉，回到原本的 Rokid 畫面。"
                                hid != null && hid.contains("triple-tap") -> "點三下有關掉我們的畫面，但最前面的畫面變了（$top0 → $top2），有鍵漏過去。"
                                hid != null -> "畫面關了，但不是點三下關的（$hid）。"
                                else -> "沒過：15 秒內沒有偵測到連點三下（收到 ${k2.count { it.startsWith("ENTER") }} 次點擊）。"
                            } + "\n")

                            sb.append("\n【第三段：畫面關掉之後，鍵要照舊放行】\n")
                            keys.clear(); lines.clear()
                            tx("HIDE"); waitFor("HIDDEN", 1500)
                            status("最後一段：請再點一下鏡腿（8 秒，這次 Rokid 有反應是正常的）…")
                            Thread.sleep(8000)
                            val k3 = lines.toList()
                            sb.append("  收到的鍵：${if (k3.isEmpty()) "（一個都沒有）" else k3.joinToString("、")}\n")
                            sb.append("  之後最前面的畫面：${top()}\n")
                            sb.append("  【判斷】" + when {
                                k3.isEmpty() -> "這 8 秒沒收到鍵，判斷不了（手機畫面上有提示，鏡片上沒有，可能沒看到）。"
                                k3.any { it.contains(" eaten") } -> "有問題：畫面已經關了還在攔鍵。"
                                else -> "正常：畫面關掉後鍵是放行的（${k3.size} 個）。"
                            } + "\n")

                            // ── 把錄影拿回來 ──
                            sb.append("\n【錄影結果】\n")
                            if (!withRec) {
                                sb.append("  這顆按鈕不錄影（快）。需要看過程的時候按「攔鍵小實驗＋錄影」那一顆。\n")
                            } else if (!recOn) {
                                sb.append("  這次沒有影片：中途把錄影停掉了（原因在上面）。畫面請看截圖。\n")
                            } else {
                                stopRec("測試做完")
                                status("回眼鏡拿影片…")
                                Thread.sleep(6000)
                                reconnect()
                                val rl = ask("cat $rlog 2>&1 | tail -12")
                                sb.append("  小幫手的紀錄：${rl.take(900)}\n")
                                val small = ask("logcat -d 2>/dev/null | grep -c 'less than 300'").trim()
                                sb.append("  影片檔：${ask("ls -l /sdcard/Movies/ScreenRecord/ 2>&1").take(300)}\n")
                                // 12-24：檔案被眼鏡丟掉的時候，這一步白等了 5 分鐘。先看檔案在不在、多大，不在就不搬。
                                val vsize = ask("wc -c < $vout 2>/dev/null || echo 0").trim().lineSequence().firstOrNull()?.trim()?.toLongOrNull() ?: 0L
                                sb.append("  影片大小：$vsize 位元組\n")
                                val vb64 = if (vsize < 2000L) "" else { reconnect(); wadbRun(d, "base64 $vout 2>/dev/null", 20_000L + vsize / 20_000L * 1000L) }
                                val vclean = vb64.substringBefore("（失敗").filter { it.isLetterOrDigit() || it == '+' || it == '/' || it == '=' }
                                val vbytes = try { android.util.Base64.decode(vclean, android.util.Base64.DEFAULT) } catch (e: Exception) { ByteArray(0) }
                                if (vbytes.size < 2000) {
                                    sb.append("  影片沒拿到（只有 ${vbytes.size} 位元組）。眼鏡自己的規矩是不到 300 KB 的檔案會丟掉（紀錄裡出現 $small 次）；畫面大部分是黑的時候檔案就很小。畫面請看截圖。\n")
                                } else {
                                    val vstamp = SimpleDateFormat("MMdd-HHmmss", Locale.US).format(Date())
                                    val vv = ContentValues().apply {
                                        put(MediaStore.Video.Media.DISPLAY_NAME, "lens-keys-$vstamp.mp4")
                                        put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                                        put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/RokidProbe")
                                    }
                                    val vuri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, vv)
                                    if (vuri != null) contentResolver.openOutputStream(vuri)?.use { it.write(vbytes) }
                                    sb.append("  影片 ${vbytes.size / 1024} KB，存到相簿 Movies/RokidProbe/lens-keys-$vstamp.mp4\n")
                                    try {
                                        val f = File(cacheDir, "kk.mp4").apply { writeBytes(vbytes) }
                                        val mmr = android.media.MediaMetadataRetriever()
                                        mmr.setDataSource(f.absolutePath)
                                        val durMs = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 30000L
                                        val frames = ArrayList<android.graphics.Bitmap>()
                                        val step = maxOf(1000L, durMs / 30)
                                        var t = 0L
                                        var litFrames = 0
                                        while (t < durMs && frames.size < 30) {
                                            mmr.getFrameAtTime(t * 1000, android.media.MediaMetadataRetriever.OPTION_CLOSEST)?.let { fr ->
                                                frames.add(fr)
                                                var n = 0
                                                val px = IntArray(fr.width * fr.height)
                                                fr.getPixels(px, 0, fr.width, 0, 0, fr.width, fr.height)
                                                for (c in px) if (((c shr 8) and 0xFF) > 40) n++
                                                if (n > 500) litFrames++
                                            }
                                            t += step
                                        }
                                        mmr.release(); f.delete()
                                        sb.append("  影片長 ${durMs / 1000} 秒，抽 ${frames.size} 格，其中有畫面（不是全黑）的 $litFrames 格\n")
                                        sb.append("  【判斷】" + (if (litFrames == 0) "眼鏡自己的錄影錄不到小幫手畫的那一層（整段是黑的）。以後看畫面靠截圖。" else "錄得到：眼鏡自己的錄影看得見小幫手畫的畫面。") + "\n")
                                        if (frames.isNotEmpty()) {
                                            val fw = frames[0].width / 2; val fh = frames[0].height / 2; val cols = 6
                                            val rows = (frames.size + cols - 1) / cols
                                            val sheet = android.graphics.Bitmap.createBitmap(fw * cols, fh * rows, android.graphics.Bitmap.Config.ARGB_8888)
                                            val cv = android.graphics.Canvas(sheet)
                                            for ((i, fr) in frames.withIndex()) {
                                                val x = (i % cols) * fw; val y = (i / cols) * fh
                                                cv.drawBitmap(fr, null, android.graphics.Rect(x, y, x + fw, y + fh), null)
                                            }
                                            val pv = ContentValues().apply {
                                                put(MediaStore.Images.Media.DISPLAY_NAME, "lens-keys-$vstamp.png")
                                                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                                                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/RokidProbe")
                                            }
                                            val puri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, pv)
                                            if (puri != null) contentResolver.openOutputStream(puri)?.use { sheet.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                                            sb.append("  抽格圖存到相簿 Pictures/RokidProbe/lens-keys-$vstamp.png\n")
                                            runOnUiThread { shot?.setImageBitmap(sheet) }
                                        }
                                    } catch (e: Exception) {
                                        sb.append("  抽格失敗：${e.javaClass.simpleName} ${(e.message ?: "").take(80)}\n")
                                    }
                                }
                            }
                        } else {
                        stage = "送一行字"
                        status("請看鏡片：應該出現一段綠色的字（8 秒）…")
                        sb.append("\n【問題一之一：送一行字】\n")
                        sb.append("  送之前最前面的畫面：${one("dumpsys activity activities | grep topResumedActivity | head -1").take(160)}\n")
                        one("input keyevent KEYCODE_WAKEUP")
                        tx("SHOW 8000 1 " + b64("眼鏡 App 連線成功。\n這行字是手機送過來，\n由眼鏡自己畫在鏡片上的。\n\n看得到這段字，就代表\n這條路是通的。"))
                        sb.append("  眼鏡回報：${waitFor("SHOWN", 4000) ?: "（沒回報畫出來）"}\n")
                        Thread.sleep(1500)
                        saveShot("text")

                        stage = "送整張圖"
                        status("請看鏡片：應該換成一張圖（8 秒）…")
                        sb.append("\n【問題一之二：送整張圖】\n")
                        val bm = android.graphics.Bitmap.createBitmap(480, 640, android.graphics.Bitmap.Config.ARGB_8888)
                        run {
                            val cv = android.graphics.Canvas(bm)
                            cv.drawColor(android.graphics.Color.BLACK)
                            val g = 0xFF40FF5E.toInt()
                            val dim = 0xFF1E8A32.toInt()
                            val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
                            p.style = android.graphics.Paint.Style.STROKE; p.strokeWidth = 2f; p.color = dim
                            cv.drawRoundRect(android.graphics.RectF(20f, 20f, 460f, 620f), 18f, 18f, p)
                            p.style = android.graphics.Paint.Style.FILL; p.color = g; p.textSize = 34f
                            cv.drawText("整張圖測試", 44f, 80f, p)
                            p.color = dim; p.textSize = 20f
                            cv.drawText("手機畫好 480×640，眼鏡原樣貼上", 44f, 112f, p)
                            // 一個長條圖：Nexus 每個月出了幾版（7 到 12 月，從它的程式倉庫數出來的）
                            val vals = intArrayOf(51, 24, 10, 8, 14, 2)
                            val labs = arrayOf("7", "8", "9", "10", "11", "12")
                            val baseY = 430f
                            for (i in vals.indices) {
                                val x = 60f + i * 64f
                                val hgt = vals[i] * 4.6f
                                p.color = g
                                cv.drawRoundRect(android.graphics.RectF(x, baseY - hgt, x + 40f, baseY), 6f, 6f, p)
                                p.textSize = 20f
                                cv.drawText(vals[i].toString(), x + 20f - p.measureText(vals[i].toString()) / 2, baseY - hgt - 8f, p)
                                p.color = dim
                                cv.drawText(labs[i], x + 20f - p.measureText(labs[i]) / 2, baseY + 26f, p)
                            }
                            p.color = dim; p.strokeWidth = 2f
                            cv.drawLine(50f, baseY, 440f, baseY, p)
                            p.textSize = 20f
                            cv.drawText("每月出版次數（月）", 44f, 490f, p)
                            // 細線、圓、八階亮度：看細節糊不糊
                            for (i in 0..7) {
                                val v = 32 + i * 31
                                p.color = android.graphics.Color.rgb(v * 64 / 255, v, v * 94 / 255)
                                cv.drawRect(44f + i * 50f, 520f, 86f + i * 50f, 560f, p)
                            }
                            p.color = g; p.style = android.graphics.Paint.Style.STROKE; p.strokeWidth = 1f
                            for (i in 0..5) cv.drawLine(44f + i * 6f, 575f, 44f + i * 6f, 600f, p)
                            cv.drawCircle(130f, 588f, 12f, p)
                            p.style = android.graphics.Paint.Style.FILL; p.textSize = 16f
                            cv.drawText("小字 16：細節清不清楚", 160f, 594f, p)
                        }
                        val bos = java.io.ByteArrayOutputStream()
                        bm.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, bos)
                        val png = bos.toByteArray()
                        val tImg = System.currentTimeMillis()
                        synchronized(os) { os.write(("IMG 8000 1 ${png.size}\n").toByteArray()); os.write(png); os.flush() }
                        sb.append("  圖檔 ${png.size} 位元組\n")
                        sb.append("  眼鏡回報：${waitFor("GOTIMG", 6000) ?: "（沒回報收到）"}\n")
                        val shown = waitFor("SHOWN", 4000)
                        sb.append("  眼鏡回報：${shown ?: "（沒回報畫出來）"}；從送出到畫好 ${System.currentTimeMillis() - tImg} 毫秒\n")
                        Thread.sleep(1500)
                        saveShot("image")

                        stage = "睡著叫醒"
                        status("測試：讓鏡片睡著，再叫醒它（幾秒）…")
                        sb.append("\n【問題一之三：睡著叫不叫得醒】\n")
                        tx("HIDE"); waitFor("HIDDEN", 3000)
                        one("input keyevent KEYCODE_SLEEP")
                        Thread.sleep(2500)
                        sb.append("  睡下去之後：${one("dumpsys power | grep mWakefulness= | head -1").take(80)}\n")
                        tx("SHOW 6000 1 " + b64("鏡片剛剛睡著了，\n這行字把它叫醒。"))
                        sb.append("  眼鏡回報：${waitFor("SHOWN", 4000) ?: "（沒回報畫出來）"}\n")
                        Thread.sleep(2000)
                        sb.append("  送字之後：${one("dumpsys power | grep mWakefulness= | head -1").take(80)}\n")
                        saveShot("wake")

                        stage = "鏡腿的鍵"
                        keys.clear()
                        status("現在請「點一下鏡腿」，再「往前滑一下」（有 12 秒）…")
                        sb.append("\n【問題三：鏡腿的鍵收不收得到】\n")
                        tx("SHOW 12000 1 " + b64("請點一下鏡腿，\n再往前滑一下。\n\n（12 秒）"))
                        Thread.sleep(12_500)
                        sb.append("  這條線收到的鍵：${if (keys.isEmpty()) "（一個都沒有）" else keys.joinToString(" ")}\n")

                        stage = "連著穩不穩"
                        status("最後看連線穩不穩（30 秒，不用做什麼）…")
                        sb.append("\n【問題五的一部分：連著 30 秒】\n")
                        val st0 = run { tx("STAT"); waitFor("STAT", 3000) }
                        sb.append("  每秒一來一回：${pings(30, 1000)}\n")
                        val st1 = run { tx("STAT"); waitFor("STAT", 3000) }
                        sb.append("  開始：${st0 ?: "?"}\n  結束：${st1 ?: "?"}\n")
                        sb.append("  （電量只看 30 秒看不出掉多快，要另外做長時間的測試）\n")
                        tx("HIDE"); waitFor("HIDDEN", 2000)
                        sb.append("\n還沒測：問題四（眼鏡重開機後會不會自己起來連回來）。\n")
                        }
                    }
                    try { d.disconnect() } catch (_: Exception) {}
                }
            } catch (e: Exception) {
                sb.append("失敗在「$stage」：${e.javaClass.simpleName} ${(e.message ?: "").take(160)}\n")
            } finally {
                try { sock?.close() } catch (_: Exception) {}
                try { server?.close() } catch (_: Exception) {}
            }
            val stamp = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date())
            report = "Rokid 探測報告（$title）$stamp\n\n$sb"
            testRunning = false
            status(report)
        }.start()
    }

    /**
     * 眼鏡重開機之後：小幫手會不會自己起來、自己連回手機？
     * 這個測試「不用無線偵錯」（重開機後無線偵錯的埠號會換，不能靠它）。
     * 只在手機上把門打開等：眼鏡上的小幫手如果有自己起來，幾秒內就會連過來。連上後送一行字到鏡片，看它畫不畫得出來、叫不叫得醒。
     */
    private fun runBootTest() {
        status("在手機上開門，等眼鏡上的小幫手自己連過來（最多 90 秒）…")
        report = ""; testRunning = true; shotUris.clear()
        Thread {
            val sb = StringBuilder("== 重開機後連線測試（不用無線偵錯）==\n")
            var server: java.net.ServerSocket? = null
            var sock: java.net.Socket? = null
            var stage = "開門"
            try {
                server = java.net.ServerSocket()
                server.reuseAddress = true
                server.bind(java.net.InetSocketAddress(47820))
                server.soTimeout = 90_000
                val mine = ArrayList<String>()
                try {
                    for (ni in java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())) {
                        if (!ni.isUp || ni.isLoopback) continue
                        for (a in java.util.Collections.list(ni.inetAddresses)) if (a is java.net.Inet4Address) mine.add("${ni.name}=${a.hostAddress}")
                    }
                } catch (_: Exception) {
                }
                sb.append("手機的位址：${mine.joinToString(" ")}\n")
                stage = "等眼鏡連過來"
                val t0 = System.currentTimeMillis()
                sock = try { server.accept() } catch (e: java.net.SocketTimeoutException) { null }
                if (sock == null) {
                    sb.append("【判斷】沒過：等了 90 秒，眼鏡上的小幫手沒有連過來。\n")
                    sb.append("  可能的原因（這個測試分不出是哪一個）：小幫手的無障礙服務重開機後沒有自己起來；眼鏡還沒連上手機的熱點；眼鏡還沒開完機。\n")
                } else {
                    val s = sock
                    s.tcpNoDelay = true
                    s.soTimeout = 8000
                    sb.append("眼鏡在 ${(System.currentTimeMillis() - t0) / 100 / 10.0} 秒後連過來了，來自 ${s.inetAddress.hostAddress}\n")
                    val br = s.getInputStream().bufferedReader(Charsets.UTF_8)
                    val os = s.getOutputStream()
                    fun tx(line: String) { os.write((line + "\n").toByteArray(Charsets.UTF_8)); os.flush() }
                    fun waitFor(prefix: String, ms: Long): String? {
                        val end = System.currentTimeMillis() + ms
                        while (System.currentTimeMillis() < end) {
                            val l = try { br.readLine() } catch (_: java.net.SocketTimeoutException) { continue } ?: return null
                            if (l.startsWith(prefix)) return l
                        }
                        return null
                    }
                    stage = "打招呼"
                    val hello = waitFor("HELLO", 6000)
                    sb.append("眼鏡說：${hello ?: "（沒打招呼）"}\n")
                    stage = "一來一回"
                    val rt = ArrayList<Long>()
                    for (i in 1..5) {
                        val n0 = System.nanoTime()
                        tx("PING $i")
                        if (waitFor("PONG $i", 2500) != null) rt.add((System.nanoTime() - n0) / 1_000_000)
                        Thread.sleep(150)
                    }
                    sb.append("一來一回：${if (rt.isEmpty()) "都沒回" else "回了 ${rt.size}／5 次，平均 ${rt.sum() / rt.size} 毫秒"}\n")
                    stage = "送一行字"
                    status("連上了。請看鏡片：應該出現一段字（10 秒）…")
                    tx("SHOW 10000 1 " + android.util.Base64.encodeToString("重開機後連線測試\n\n小幫手自己起來，\n自己連回手機了。\n\n（10 秒後自己收掉，\n不用做任何事）".toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP))
                    val shown = waitFor("SHOWN", 6000)
                    sb.append("送一行字，眼鏡回報：${shown ?: "（沒回報畫出來）"}\n")
                    Thread.sleep(3000)
                    tx("STAT")
                    val st = waitFor("STAT", 3000)
                    sb.append("3 秒後：${st ?: "?"}\n")
                    Thread.sleep(7500)
                    tx("HIDE")
                    sb.append("【判斷】" + when {
                        hello == null -> "連上了但沒打招呼，不算過。"
                        shown == null -> "連得回來，但字沒有畫出來。"
                        st?.contains("shown=true") == true && st.contains("screen=on") -> "過了：小幫手自己連回手機，字畫得出來，鏡片是亮的。"
                        else -> "連得回來、也回報畫了，但 3 秒後的狀態不對（看上面那行）。"
                    } + "\n")
                    sb.append("注意：這個測試只能證明「現在」小幫手是活的、會自己連。要確定是重開機後自己起來的，前提是重開機之後沒有人去動過小幫手（沒開過它、沒重裝、沒按過探測其他會重裝它的按鈕）。\n")
                }
            } catch (e: Exception) {
                sb.append("失敗在「$stage」：${e.javaClass.simpleName} ${(e.message ?: "").take(160)}\n")
            } finally {
                try { sock?.close() } catch (_: Exception) {}
                try { server?.close() } catch (_: Exception) {}
            }
            val stamp = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date())
            report = "Rokid 探測報告（重開機後連線測試）$stamp\n\n$sb"
            testRunning = false
            status(report)
        }.start()
    }

    /**
     * 只把眼鏡上的小幫手更新到這個探測帶的版本，不做任何測試。
     * GlassTalk 的「字幕改由小幫手畫」開著的時候，其他幾顆小實驗會跟它搶同一條線、跑不了；這一顆不用那條線，隨時可以按。
     */
    private fun runHelperUpdate() {
        val ip = etIp.text.toString().trim()
        val port = etConn.text.toString().trim().toIntOrNull()
        if (ip.isEmpty() || port == null) {
            Toast.makeText(this, "位址和連線埠要填", Toast.LENGTH_LONG).show()
            return
        }
        status("正在連 $ip:$port …")
        report = ""; testRunning = true; shotUris.clear()
        Thread {
            val sb = StringBuilder("== 更新眼鏡上的小幫手 $ip:$port ==\n")
            var stage = "連線"
            try {
                val d = WirelessAdb.get(this)
                fun reconnect(): Boolean {
                    for (i in 1..4) {
                        try { d.disconnect() } catch (_: Exception) {}
                        try { if (d.connect(ip, port)) return true } catch (_: Exception) {}
                        Thread.sleep(1500)
                    }
                    return false
                }
                fun one(cmd: String, ms: Long = 10_000L) = wadbRun(d, cmd, ms).trim().replace("\n", "／")
                if (!reconnect()) {
                    sb.append("【判斷】沒更新：連不上眼鏡（無線偵錯）。先確認它開著、連線埠對。\n")
                } else {
                    stage = "看版本"
                    val have = one("dumpsys package com.jj.glasshelper | grep versionName")
                    sb.append("眼鏡上原本的小幫手：${have.ifEmpty { "沒裝" }.take(60)}\n要裝的版本：$HELPER_WANT\n")
                    if (have.contains("versionName=$HELPER_WANT")) {
                        sb.append("【判斷】已經是這一版，不用更新。\n")
                    } else {
                        stage = "把新版小幫手送到眼鏡"
                        status("正在把新版小幫手送到眼鏡…")
                        val apk = assets.open("GlassHelper.apk").use { it.readBytes() }
                        d.openStream("exec:cat > /data/local/tmp/gh.apk").use { st ->
                            val os = st.openOutputStream()
                            var off = 0
                            while (off < apk.size) {
                                val n = minOf(32768, apk.size - off)
                                os.write(apk, off, n)
                                off += n
                            }
                            os.flush()
                        }
                        Thread.sleep(800)
                        if (!reconnect()) throw RuntimeException("送完檔案後連不回眼鏡")
                        val size = wadbRun(d, "wc -c < /data/local/tmp/gh.apk", 10_000L).trim().lineSequence().firstOrNull().orEmpty()
                        if (size.trim() != apk.size.toString()) throw RuntimeException("檔案沒送完整（$size／${apk.size}）")
                        stage = "安裝小幫手"
                        status("正在眼鏡上安裝小幫手（鏡腿會斷幾秒）…")
                        val inst = wadbRun(d, "pm install -r /data/local/tmp/gh.apk 2>&1", 90_000L)
                        wadbRun(d, "rm -f /data/local/tmp/gh.apk", 8_000L)
                        sb.append("安裝結果：${inst.trim().replace("\n", "／").take(200)}\n")
                        if (!inst.contains("Success")) throw RuntimeException("小幫手裝不上去")
                        reconnect()
                        sb.append("給權限、啟動開機服務：${one("pm grant com.jj.glasshelper android.permission.WRITE_SECURE_SETTINGS 2>&1; am start-foreground-service -n com.jj.glasshelper/.BootService 2>&1 | tail -1", 20_000L).take(200)}\n")
                        Thread.sleep(2500)
                        reconnect()
                        val now = one("dumpsys package com.jj.glasshelper | grep versionName")
                        val acc = one("settings get secure enabled_accessibility_services")
                        sb.append("現在的小幫手：${now.take(60)}\n無障礙開著的服務：${acc.take(200)}\n")
                        sb.append("【判斷】" + (if (now.contains("versionName=$HELPER_WANT") && acc.contains("com.jj.glasshelper")) "更新好了，小幫手的服務也還開著。" else "裝上去了，但版本或服務狀態不對，看上面兩行。") + "\n")
                    }
                    try { d.disconnect() } catch (_: Exception) {}
                }
            } catch (e: Exception) {
                sb.append("失敗在「$stage」：${e.javaClass.simpleName} ${(e.message ?: "").take(160)}\n")
            }
            val stamp = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date())
            report = "Rokid 探測報告（更新小幫手）$stamp\n\n$sb"
            testRunning = false
            status(report)
        }.start()
    }

    private fun field(hint: String, value: String, number: Boolean): EditText = EditText(this).apply {
        this.hint = hint
        setText(value)
        textSize = 14f
        inputType = if (number) InputType.TYPE_CLASS_NUMBER else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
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

    // ── 錄鏡片的倒數和計時：寫在「開始錄」那顆按鈕上（倒數 5 秒 → 錄影中 mm:ss），回到這個畫面也接得上 ──
    private val REC_IDLE = "● 開始錄鏡片（眼鏡自己的錄影；按了 5 秒後開始，最長 5 分鐘）"
    private var btnRec: Button? = null
    private val recUi = android.os.Handler(android.os.Looper.getMainLooper())
    private val recTick = object : Runnable {
        override fun run() {
            val at = getSharedPreferences("probe", MODE_PRIVATE).getLong("recAt", 0L)
            val b = btnRec
            if (at <= 0L || b == null) { b?.text = REC_IDLE; return }
            val now = System.currentTimeMillis()
            when {
                now < at -> b.text = "● ${((at - now + 999) / 1000)} 秒後開始錄…（現在讓鏡片上有畫面）"
                now - at > 300_000L -> { recMark(0L); b.text = REC_IDLE; return }
                else -> {
                    val sec = (now - at) / 1000
                    b.text = String.format(Locale.US, "● 錄影中 %d:%02d%s", sec / 60, sec % 60, if (sec < 20) "（至少錄 20 秒，太短眼鏡會自己丟掉）" else "（錄夠了按下面的停止）")
                }
            }
            recUi.postDelayed(this, 500L)
        }
    }

    /** 記下「幾點開始錄」（0＝沒在錄），並讓按鈕開始或停止跳字。 */
    private fun recMark(at: Long) {
        getSharedPreferences("probe", MODE_PRIVATE).edit().putLong("recAt", at).apply()
        runOnUiThread { recUi.removeCallbacks(recTick); recUi.post(recTick) }
    }

    // ── 眼鏡上的小幫手會把無線偵錯的位址和連線埠報過來（眼鏡每次重開機都會換），這裡收到就自動填好 ──
    @Volatile private var portSock: java.net.DatagramSocket? = null

    override fun onResume() {
        super.onResume()
        recUi.removeCallbacks(recTick); recUi.post(recTick)
        if (portSock != null) return
        Thread {
            try {
                val sock = java.net.DatagramSocket(null).apply {
                    reuseAddress = true
                    soTimeout = 0
                    bind(java.net.InetSocketAddress(47813))
                }
                portSock = sock
                val buf = ByteArray(64)
                while (!sock.isClosed) {
                    val pkt = java.net.DatagramPacket(buf, buf.size)
                    sock.receive(pkt)
                    val from = pkt.address?.hostAddress ?: continue
                    val q = from.split('.').mapNotNull { it.toIntOrNull() }
                    if (q.size != 4 || !(q[0] == 10 || (q[0] == 192 && q[1] == 168) || (q[0] == 172 && q[1] in 16..31))) continue
                    val msg = String(pkt.data, 0, pkt.length, Charsets.US_ASCII).trim()
                    if (!msg.startsWith("GT1 P ")) continue
                    val port = msg.substring(6).trim().toIntOrNull() ?: continue
                    if (port !in 1024..65535) continue
                    runOnUiThread {
                        if (etIp.text.toString().trim() != from || etConn.text.toString().trim() != port.toString()) {
                            etIp.setText(from)
                            etConn.setText(port.toString())
                            getSharedPreferences("probe", MODE_PRIVATE).edit().putString("ip", from).putString("conn", port.toString()).apply()
                            Toast.makeText(this, "眼鏡的小幫手報來新的位址，已自動填好：$from:$port", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }
    }

    override fun onPause() {
        super.onPause()
        val s0 = portSock
        portSock = null
        Thread { try { s0?.close() } catch (_: Exception) {} }.start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
        }
        root.addView(TextView(this).apply {
            text = "Rokid 探測"
            textSize = 15f
        })
        val sp = getSharedPreferences("probe", MODE_PRIVATE)
        root.addView(TextView(this).apply {
            text = "無線偵錯（眼鏡的開發者選項裡已經打開「無線偵錯」才有用）"
            textSize = 14f
        })
        etIp = field("眼鏡位址，例如 192.168.68.5", sp.getString("ip", "192.168.68.5") ?: "", false)
        etConn = field("連線埠（無線偵錯主畫面「IP 位址和通訊埠」冒號後面）", sp.getString("conn", "39515") ?: "", true)
        etPairPort = field("配對埠（配對碼畫面上冒號後面，每次都不同）", "", true)
        etCode = field("六位數配對碼", "", true)
        for (e in listOf(etIp, etConn, etPairPort, etCode)) root.addView(e, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(Button(this).apply { text = "配對"; setOnClickListener { runPair() } }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(Button(this).apply { text = "連線並截圖"; setOnClickListener { runWireless() } }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 2f))
        root.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(Button(this).apply {
            text = "錄鏡片畫面（按了就切去 Claude，5 秒後開始錄 15 秒）"
            setOnClickListener { runRecord() }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        // 單獨一顆：只做一件事，把 Claude App 叫回前面（語音不會斷）
        root.addView(Button(this).apply {
            text = "回到 Claude App"
            setOnClickListener {
                try {
                    val it2 = packageManager.getLaunchIntentForPackage("com.anthropic.claude")
                    if (it2 != null) startActivity(it2) else Toast.makeText(this@MainActivity, "找不到 Claude App", Toast.LENGTH_LONG).show()
                } catch (_: Exception) {
                    Toast.makeText(this@MainActivity, "打不開 Claude App", Toast.LENGTH_LONG).show()
                }
            }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(Button(this).apply {
            text = REC_IDLE
            setOnClickListener { runRokidRecord(false) }
            btnRec = this
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(Button(this).apply {
            text = "■ 停止，把影片拿回來"
            setOnClickListener { runRokidRecord(true) }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(Button(this).apply {
            text = "鏡片圖片測試（小幫手直接在鏡片畫一張圖，15 秒）"
            setOnClickListener { runPicTest() }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(Button(this).apply {
            text = "照 Claude 開的清單查眼鏡（只看不改）"
            setOnClickListener { runQuery() }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(Button(this).apply {
            text = "檢查眼鏡上的小幫手（版本、有沒有開、網路）"
            setOnClickListener { runHelperCheck() }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(Button(this).apply {
            text = "聽鏡腿觸控板（15 秒，照畫面上的順序摸）"
            setOnClickListener { runTouch() }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(Button(this).apply {
            text = "自動配對（等眼鏡的小幫手送配對碼，不用自己打）"
            setOnClickListener { runAutoPair() }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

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
            text = "鏡片連線小實驗（眼鏡連手機，送一行字跟一張圖到鏡片，約 1 分半）"
            setOnClickListener { runLinkTest() }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(Button(this).apply {
            text = "攔鍵小實驗（快，只截圖。照鏡片上的字做：點一下、滑一下、再點三下，約 1 分鐘）"
            setOnClickListener { runLinkTest(true) }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(Button(this).apply {
            text = "攔鍵小實驗＋錄影（同一個測試，多錄影，要多等一下。有狀況要看過程時才按）"
            setOnClickListener { runLinkTest(true, true) }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(Button(this).apply {
            text = "重開機後連線測試（眼鏡重開機、開好之後按。不用無線偵錯，最多等 90 秒）"
            setOnClickListener { runBootTest() }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(Button(this).apply {
            text = "字幕小實驗（小幫手畫字幕，換四個畫面自動截圖，不用做動作，約 30 秒）"
            setOnClickListener { runLinkTest(capOnly = true) }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(Button(this).apply {
            text = "天氣卡小實驗（小幫手畫天氣卡，換四個畫面自動截圖，不用做動作，約 30 秒。要先把 GlassTalk 的新畫法關掉）"
            setOnClickListener { runLinkTest(cardOnly = true) }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(Button(this).apply {
            text = "更新眼鏡上的小幫手（只更新、不測試。GlassTalk 新畫法開著也可以按）"
            setOnClickListener { runHelperUpdate() }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(Button(this).apply {
            text = "回音診斷（回音時按一次、正常時也按一次）"
            setOnClickListener { runEchoDiag() }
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
        // 按鈕越加越多，整頁都要能上下滑：按鈕、截圖、結果文字全部放進同一個可以滑的框
        root.addView(inner, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            addView(root, android.view.ViewGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        })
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
            Toast.makeText(this, if (testRunning) "測試還在跑，報告還沒出來，請等一下" else "還沒有報告：先跑一個測試", Toast.LENGTH_LONG).show()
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
        val shots = ArrayList<android.net.Uri>(shotUris)
        val i = Intent(if (shots.isEmpty()) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE).apply {
            type = if (shots.isEmpty()) "text/plain" else "image/png"
            putExtra(Intent.EXTRA_EMAIL, arrayOf(to))
            putExtra(Intent.EXTRA_SUBJECT, report.lineSequence().first())
            putExtra(Intent.EXTRA_TEXT, report.take(330_000))
            if (shots.isNotEmpty()) {
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, shots)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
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
