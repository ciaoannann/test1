package com.jj.glasstalk

import android.content.Context
import java.io.File
import java.util.zip.ZipFile

/**
 * 12-27 18:15 JJ：「那你去查吧，查清楚吧」——眼鏡為什麼不在 Google「信任的裝置」清單裡。
 * 直接讀手機裡 Google Play 服務的程式：找出「列出已配對藍牙裝置」的那幾段，看它用什麼條件挑。只讀程式，不改、不碰任何帳號資料。
 * 順便記下配對過的裝置各自是哪一類、現在連著沒（名字只留前三個字）。看完把暫存的檔刪掉。
 */
object GmsLook {
    private const val ID = "1227g6"
    private const val GMS = "com.google.android.gms"
    private const val MAX = 1500
    /** 第一輪找到的：gwnv 把裝置排成清單，gwis.e 是「不給選」的類別，gwnk 畫那一列。這輪把這幾個整個看完，連它們叫到的也看。 */
    private val WANT = setOf("gwoa", "gwox", "gwoy", "gwoz", "gwpa", "gwmw", "gwmv", "gwmj", "gwmk", "gwpm")
    /** 記住哪些裝置、什麼時候算「信任」的那幾段。 */
    private val NEEDLE = listOf("no_such_string_here")
    /** 上面那幾段用到的小零件（預設值就寫在裡面），第二輪再看。 */
    private val more = LinkedHashSet<String>()

    private fun put(t: String) = DiagLog.add("查清單", t.take(200))
    private fun root(cmd: String): String {
        for (w in listOf(listOf("su", "-mm", "-c"), listOf("su", "-c"))) try {
            val p = ProcessBuilder(w + cmd).redirectErrorStream(true).start()
            val o = p.inputStream.bufferedReader().readText().trim(); p.waitFor()
            if (o.isNotEmpty()) return o
        } catch (_: Throwable) {}
        return ""
    }

    fun once(ctx: Context) {
        if (Prefs.gmsLook == ID) return
        Thread {
            try { Thread.sleep(35_000L); DiagLog.roll(); groups(ctx); code(ctx); Prefs.gmsLook = ID; put("看完了") }
            catch (t: Throwable) { put("中斷：${t.javaClass.simpleName} ${(t.message ?: "").take(80)}") }
        }.start()
    }

    private fun devices(ctx: Context) {
        val ad = ctx.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter ?: return
        try {
            for (d in ad.bondedDevices) {
                val on = try { d.javaClass.getMethod("isConnected").invoke(d) } catch (_: Throwable) { "?" }
                val enc = try { d.javaClass.getMethod("isEncrypted").invoke(d) } catch (_: Throwable) { "?" }
                val c = d.bluetoothClass
                put("裝置 ${(d.name ?: "").take(3)}… 種類=${d.type} 大類=${c?.majorDeviceClass?.toString(16)} 細類=${c?.deviceClass?.toString(16)} 連著=$on 加密=$enc 服務=${d.uuids?.size ?: 0}")
            }
        } catch (t: Throwable) { put("裝置讀不到：${t.javaClass.simpleName}") }
        put("螢幕關掉多久才鎖（毫秒）：" + root("settings get secure lock_screen_lock_after_timeout"))
    }

    /**
     * 選裝置那一頁會把「同一組」的藍牙裝置併成一列，只寫第一個的名字；組別是問手機的 LE Audio。
     * 這裡用同樣的問法問一次：九個裝置各是第幾組。-1 才是「沒有組」。
     */
    private fun groups(ctx: Context) {
        put("藍牙 LE 音訊的開關：" + root("getprop | grep -i -E 'leaudio|le_audio|lea_' | head -20").replace('\n', ' '))
        val ad = ctx.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter ?: return
        val done = java.util.concurrent.CountDownLatch(1)
        val ok = try { ad.getProfileProxy(ctx, object : android.bluetooth.BluetoothProfile.ServiceListener {
            override fun onServiceConnected(p: Int, x: android.bluetooth.BluetoothProfile) {
                try {
                    val le = x as android.bluetooth.BluetoothLeAudio
                    val on = le.getDevicesMatchingConnectionStates(intArrayOf(3, 0, 1, 2))
                    put("LE 音訊說有 ${on.size} 個：" + on.joinToString("、") { (it.name ?: "").take(3) })
                    for (d in ad.bondedDevices) put("組別 ${(d.name ?: "").take(3)}… = " + try { le.getGroupId(d).toString() } catch (t: Throwable) { t.javaClass.simpleName })
                } catch (t: Throwable) { put("問不到組別：${t.javaClass.simpleName} ${(t.message ?: "").take(80)}") }
                try { ad.closeProfileProxy(p, x) } catch (_: Throwable) {}
                done.countDown()
            }
            override fun onServiceDisconnected(p: Int) { done.countDown() }
        }, 22) } catch (t: Throwable) { put("LE 音訊叫不到：${t.javaClass.simpleName}"); false }
        put("手機有沒有 LE 音訊：$ok")
        if (ok) if (!done.await(8, java.util.concurrent.TimeUnit.SECONDS)) put("LE 音訊八秒沒回")
    }

    private fun has(b: ByteArray, s: String): Boolean {
        val k = s.toByteArray(); val last = b.size - k.size
        var i = 0
        while (i <= last) { if (b[i] == k[0]) { var j = 1; while (j < k.size && b[i + j] == k[j]) j++; if (j == k.size) return true }; i++ }
        return false
    }

    private fun code(ctx: Context) {
        val dir = File(ctx.cacheDir, "gl").apply { deleteRecursively(); mkdirs() }
        try {
            val info = ctx.packageManager.getApplicationInfo(GMS, 0)
            val apks = (listOf(info.sourceDir) + (info.splitSourceDirs?.toList() ?: emptyList())).filterNotNull().toMutableList()
            root("find /data/user_de/0/$GMS/app_chimera/m -name '*.apk'").lines().filter { it.endsWith(".apk") }.forEachIndexed { i, p ->
                val f = File(dir, "m$i.apk"); root("cat '$p' > '${f.path}'; chmod 644 '${f.path}'"); if (f.length() > 1000) apks.add(f.path)
            }
            put("Google 的程式 ${apks.size} 包")
            var lines = 0; var hit = 0
            val dexes = ArrayList<File>()
            for (a in apks) {
                val z = try { ZipFile(a) } catch (_: Throwable) { continue }
                z.use {
                    for (e in it.entries()) {
                        if (!e.name.endsWith(".dex")) continue
                        val b = it.getInputStream(e).readBytes()
                        if (!has(b, "Lgwis;")) continue
                        put("${File(a).name.take(24)} ${e.name} ${b.size / 1024}KB")
                        dexes.add(File(dir, "x${dexes.size}.dex").apply { writeBytes(b); setReadable(true, false) })
                    }
                }
            }
            for (f in dexes) { val r = dump(f, MAX - lines, WANT, NEEDLE); lines += r; if (r > 0) hit++ }
            val second = more.filter { it !in WANT }.take(60).toSet()
            put("第二輪：" + second.joinToString(" "))
            // 這些小零件可能在別包裡：整個 Google 主程式再翻一次，只拆有提到它們的
            if (second.isNotEmpty()) ZipFile(info.sourceDir).use {
                for (e in it.entries()) {
                    if (!e.name.endsWith(".dex") || lines >= MAX) continue
                    val b = it.getInputStream(e).readBytes()
                    if (second.none { c -> has(b, "L$c;") }) continue
                    val f = File(dir, "y.dex"); f.writeBytes(b); f.setReadable(true, false)
                    lines += dump(f, MAX - lines, second, emptyList()); f.delete()
                }
            }
            put("找到 $hit 份、寫了 $lines 行")
        } finally { dir.deleteRecursively() }
    }

    /** 把這一份程式拆成一段一段，只留「讀配對清單」或「看藍牙類別」、而且跟信任裝置有關的那幾段。 */
    private fun dump(f: File, room: Int, want: Set<String>, needles: List<String>): Int {
        var p: Process? = null
        for (w in listOf(listOf("/apex/com.android.art/bin/dexdump", "-d", f.path), listOf("su", "-c", "/apex/com.android.art/bin/dexdump -d ${f.path}"), listOf("su", "-c", "dexdump -d ${f.path}"))) {
            try {
                val q = ProcessBuilder(w).redirectErrorStream(true).start()
                val first = q.inputStream.apply { mark(1) }
                Thread.sleep(400L)
                val dead = try { q.exitValue() != 0 && first.available() < 300 } catch (_: IllegalThreadStateException) { false }
                if (!dead) { p = q; break } else q.destroy()
            } catch (_: Throwable) {}
        }
        val pr = p ?: run { put("手機上沒有拆程式的工具"); return 0 }
        var n = 0; val cur = ArrayList<String>(); var keep = false; var name = ""
        fun flush() {
            if (keep && needles.isNotEmpty() && name.startsWith("gwis."))
                for (l in cur) Regex("L([a-z]{3,5});").findAll(l).forEach { more.add(it.groupValues[1]) }
            if (keep && n < room) { put("段 $name"); n++; for (c in cur.chunked(6)) { if (n >= room) break; DiagLog.add("查清單", c.joinToString(" ; ").take(900)); n += c.size } }
            cur.clear(); keep = false
        }
        pr.inputStream.bufferedReader().useLines { s ->
            for (l in s) {
                val k = l.indexOf('|'); if (k < 0) continue
                val t = l.substring(k + 1).trim()
                if (t.startsWith("[")) { flush(); name = t.substringAfter("] ").take(150); val k0 = name.substringBefore('.'); val k1 = name.substringBefore(':').substringBeforeLast('.'); keep = k0 in want; continue }
                if (cur.size < 260 && !t.contains(": nop") && !t.contains(": move-result") ) { cur.add(t.substringBefore(" // ").take(170)); if (needles.any { t.contains(it) }) keep = true }
            }
        }
        flush(); pr.waitFor()
        return n
    }
}
