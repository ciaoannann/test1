package com.jj.glasstalk

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import java.util.concurrent.TimeUnit

/**
 * 0.88.4（12-27 14:07，JJ：「你現在翻翻看有沒有吧」）：手機裡有沒有「延長解鎖」（以前叫 Smart Lock）。
 * 大陸版小米把設定裡的入口拿掉了。這裡只看一次、只看不改：系統有沒有這個零件、Google 服務有沒有帶、
 * 那一頁叫什麼名字、鎖定畫面認不認它。藍牙位址遮掉才寫進紀錄，鎖的密碼資料庫不碰。
 *
 * 找得到那一頁，主畫面才會多一顆「打開延長解鎖那一頁」，由 JJ 自己按、自己在裡面設。
 */
object PhoneLook {
    private const val ID = "1227lock1"
    private const val ACT_AGENT = "android.service.trust.TrustAgentService"
    private const val GMS = "com.google.android.gms"
    private const val HIDE = "sed -E 's/([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}/(位址)/g'"

    private val LOOKS = listOf(
        "系統" to "for k in ro.miui.ui.version.name ro.build.version.incremental ro.build.version.release ro.build.version.security_patch ro.miui.region ro.product.mod_device; do echo \"\$k=\$(getprop \$k)\"; done",
        "解鎖零件現在的樣子" to "dumpsys trust 2>&1 | cut -c1-190 | head -45 | $HIDE",
        "有哪些解鎖零件" to "cmd package query-services --components -a $ACT_AGENT 2>&1 | head -12",
        "Google 服務版本" to "dumpsys package $GMS | grep -E 'versionName|firstInstall|lastUpdate' | head -4",
        "Google 服務裡跟它有關的" to "dumpsys package $GMS | grep -i -o -E '[A-Za-z0-9_./]*trustagent[A-Za-z0-9_./]*' | sort -u | head -30",
        "手機支援的功能" to "pm list features | grep -i -E 'lock|trust|face|finger' | head -12",
        "設定裡藏著的頁" to "for p in \$(pm path com.android.settings | cut -d: -f2); do unzip -p \$p 'classes*.dex' 2>/dev/null | grep -a -o -i -E 'com/android/settings/[A-Za-z0-9_/]*(trustagent|smartlock|bluetoothunlock|bluetoothdeviceinfo)[A-Za-z0-9_/]*'; done | sort -u | head -30",
        "鎖定畫面認不認" to "for p in \$(pm path com.android.systemui | cut -d: -f2); do unzip -p \$p 'classes*.dex' 2>/dev/null | grep -a -o -E 'getUserHasTrust|getUserCanSkipBouncer|onTrustManagedChanged|onTrustGrantedWithFlags|lock_screen_lock_after_timeout|power_button_instantly_locks|[A-Za-z]*Ble[A-Za-z]*Unlock[A-Za-z]*'; done | sort | uniq -c | sort -rn | head -24",
        "系統核心裡的零件" to "for p in /system/framework/services.jar /system_ext/framework/miui-services.jar /system/system_ext/framework/miui-services.jar; do [ -f \$p ] && unzip -p \$p 'classes*.dex' 2>/dev/null | grep -a -o -E 'com/android/server/trust/[A-Za-z]+'; done | sort -u | head -20",
        "鎖的設定" to "for k in lock_screen_lock_after_timeout bluetooth_unlock_status bluetooth_address_to_unlock bluetooth_name_to_unlock; do echo \"\$k=\$(settings get secure \$k)\"; done | $HIDE; echo \"screen_off_timeout=\$(settings get system screen_off_timeout)\"",
        "鎖現在的狀態" to "dumpsys window policy | grep -i -E 'showing=|secure=|trust|inputRestricted' | cut -c1-160 | head -10",
        "有沒有人管著鎖" to "dumpsys device_policy | grep -i -E 'keyguard|trust|maximumTimeToLock' | cut -c1-160 | head -10",
        "root 跟外掛" to "su -v 2>&1 | head -1; ls /data/adb/modules 2>&1 | head -20; pm list packages | grep -i -E 'lsposed|customiuizer|xposed|cemiuiler|hyperceiler|magisk|kernelsu|apatch' | head"
    )

    /** 沒有網頁版說明：這幾個名字是別人在小米上叫出來過的（xda、xiaomi.eu），從新到舊。 */
    private val KNOWN = listOf(
        "$GMS.trustagent.GoogleTrustAgentPersonalUnlockingSettings",
        "$GMS.auth.trustagent.GoogleTrustAgentPersonalUnlockingSettings",
        "$GMS.trustagent.GoogleTrustAgentTrustedDevicesSettings",
        "$GMS.auth.trustagent.GoogleTrustAgentTrustedDevicesSettings",
        "$GMS.trustagent.TrustedDevicesIntroActivity",
        "$GMS.trustagent.TrustAgentSearchEntryPointActivity"
    )

    @Volatile private var busy = false

    fun check(ctx: Context) {
        this.ctx = ctx.applicationContext
        if (busy || Prefs.phoneCase == ID) return
        busy = true
        Thread {
            try {
                Thread.sleep(15_000L)
                DiagLog.add("查解鎖", "開始翻（只看不改）")
                for ((name, cmd) in LOOKS) write(name, root(cmd))
                val page = pages(ctx)
                Prefs.trustPage = page
                write("那一頁", if (page.isEmpty()) "找不到" else "找到了：$page")
                Prefs.phoneCase = ID
                DiagLog.add("查解鎖", "看完了")
            } catch (t: Throwable) {
                DiagLog.add("查解鎖", "中斷：${t.javaClass.simpleName}")
            } finally {
                busy = false
            }
        }.start()
    }

    private fun write(name: String, out: String) {
        if (out.isBlank()) { DiagLog.add("查解鎖", "$name：（空的）"); return }
        var used = 0
        for (line in out.lines()) {
            if (line.isBlank()) continue
            used += line.length + 40
            if (used > 3_000) { DiagLog.add("查解鎖", "$name：（後面還有，太長不寫）"); break }
            DiagLog.add("查解鎖", "$name：${line.trim().take(200)}")
        }
    }

    private fun root(cmd: String): String = try {
        val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        val sb = StringBuffer()
        val t = Thread { try { sb.append(p.inputStream.bufferedReader().readText()) } catch (_: Throwable) {} }
        t.start()
        if (!p.waitFor(40, TimeUnit.SECONDS)) { p.destroyForcibly(); sb.append("\n（超過 40 秒，不等了）") }
        t.join(1_000)
        sb.toString().trim()
    } catch (e: Throwable) {
        "（問不到：${e.javaClass.simpleName}）"
    }

    /** 先問系統「這個零件自己說它的設定頁是哪一頁」，再對照別人用過的名字。回傳「套件/頁」，沒有就空的。 */
    private fun pages(ctx: Context): String {
        val pm = ctx.packageManager
        val found = LinkedHashSet<String>()
        try {
            @Suppress("DEPRECATION")
            val list = pm.queryIntentServices(Intent(ACT_AGENT), PackageManager.GET_META_DATA or PackageManager.MATCH_DISABLED_COMPONENTS)
            for (r in list) {
                val si = r.serviceInfo ?: continue
                var page = ""
                try {
                    si.loadXmlMetaData(pm, "android.service.trust.trustagent")?.use { x ->
                        while (x.next() != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                            if (x.eventType != org.xmlpull.v1.XmlPullParser.START_TAG) continue
                            for (i in 0 until x.attributeCount) if (x.getAttributeName(i) == "settingsActivity") page = x.getAttributeValue(i) ?: ""
                        }
                    }
                } catch (_: Throwable) {}
                write("零件", "${si.packageName}/${si.name} 開著=${si.enabled} 設定頁=${page.ifEmpty { "沒寫" }}")
                if (si.packageName == GMS && page.isNotEmpty())
                    found.add(if (page.contains('/')) page else "$GMS/$page")
            }
        } catch (t: Throwable) {
            write("零件", "問不到：${t.javaClass.simpleName}")
        }
        for (k in KNOWN) {
            try {
                val a = pm.getActivityInfo(ComponentName(GMS, k), PackageManager.MATCH_DISABLED_COMPONENTS)
                write("Google 的頁", "$k 開著=${a.enabled} 外面叫得動=${a.exported}")
                found.add("$GMS/$k")
            } catch (_: Throwable) {}
        }
        return found.firstOrNull { it.matches(Regex("[A-Za-z0-9_.]+/[A-Za-z0-9_.]+")) } ?: ""
    }

    // ── 0.92.0（12-27 15:54 JJ：「弄啊！我覺得如果可以的話，還蠻方便的」）──
    // Claude 在文字回覆裡單獨寫一行「打開設定頁 編號：信任代理」（或 延長解鎖、檢查），手機就把那一頁叫出來。
    // 只叫得出這裡寫死的兩頁，只是打開，裡面的開關由 JJ 自己按；「檢查」只讀不改。一個編號只做一次。
    class Page(val id: String, val what: String)
    private val LINE = Regex("^打開設定頁 ?([a-z0-9]{1,10}) ?[：:] ?(信任代理|延長解鎖|檢查|傳訊息可以問)。?$")
    private val CARD = Regex("打開設定頁 ?([a-z0-9]{1,10}) ?[：:] ?(信任代理|延長解鎖|檢查|傳訊息可以問)")
    /** 收成卡片的回覆：後面會多幾個字，只看開頭。 */
    fun parseCard(t: String): Page? = CARD.find(t.trim())?.let { Page(it.groupValues[1], it.groupValues[2]) }
    fun parse(t: String): Page? = LINE.find(t.trim())?.let { Page(it.groupValues[1], it.groupValues[2]) }

    /** 這段時間內，回到 Claude 或螢幕亮起來，就看一次開關變了沒。 */
    @Volatile private var watchUntil = 0L
    @Volatile private var lastState = ""
    fun watching() = System.currentTimeMillis() < watchUntil
    /** 叫出那一頁之後五分鐘內，他在設定跟 Google 那幾頁上看到什麼，記按鈕跟裝置的名字，才知道清單裡有誰。 */
    @Volatile private var labelsUntil = 0L
    fun reading() = System.currentTimeMillis() < labelsUntil

    private fun pageCmd(what: String) =
        if (what == "信任代理")
                    "am start --user 0 -f 0x10008000 -n com.android.settings/.SubSettings -a android.intent.action.MAIN --es ':settings:show_fragment' 'com.android.settings.security.trustagent.TrustAgentSettings' --es ':settings:show_fragment_title' '信任代理' 2>&1"
                else "am start --user 0 -f 0x10008000 -n ${Prefs.trustPage.ifEmpty { "$GMS/" + KNOWN[0] }} 2>&1"

    /** 不用密碼的鎖定畫面（眼鏡連著、Google 幫忙維持解鎖）往上滑開。要密碼的時候不叫這個。 */
    fun slideOpen(size: IntArray?) {
        Thread {
            val t0 = System.currentTimeMillis()
            // 先請系統收掉鎖定畫面；沒收掉，下一次就照他的手勢往上滑
            val out = root(if (size == null) "wm dismiss-keyguard" else "input swipe ${size[0] / 2} ${size[1] * 8 / 10} ${size[0] / 2} ${size[1] * 2 / 10} 180")
            DiagLog.add("解鎖", "手機不用密碼，替他滑開（" + (if (size == null) "請系統收掉" else "往上滑") + "，${System.currentTimeMillis() - t0} 毫秒）" + (if (out.isEmpty()) "" else "：" + out.take(120)))
        }.start()
    }

    /** 桌面按鈕用：只把那一頁打開，開不起來就講。 */
    fun open(ctx: Context, what: String) {
        this.ctx = ctx
        watchUntil = System.currentTimeMillis() + 10 * 60_000L
        Thread {
            val out = root(pageCmd(what))
            Thread.sleep(1_500L)
            val top = root("dumpsys activity activities | grep -m 1 ResumedActivity").trim()
            val ok = top.contains("com.android.settings") || top.contains(GMS)
            DiagLog.add("解鎖", "桌面按鈕打開「$what」：" + (if (ok) "開了" else "沒開成 " + out.replace('\n', ' ').take(160) + " 最前面：" + top.take(120)))
            if (!ok) android.os.Handler(android.os.Looper.getMainLooper()).post {
                android.widget.Toast.makeText(ctx, "這一頁沒打開，跟 Claude 說一聲", android.widget.Toast.LENGTH_LONG).show()
            }
        }.start()
    }

    /** labels：把現在這一頁上的字拿回來（只給「信任代理」那一頁用）。 */
    fun page(p: Page, labels: () -> String) {
        watchUntil = System.currentTimeMillis() + 60 * 60_000L
        if (p.what != "檢查") labelsUntil = System.currentTimeMillis() + 5 * 60_000L
        Thread {
            if (p.what != "檢查") {
                // 0.99.3（12-27 18:33 JJ：「剛剛跑出來是 Line」）：設定裡還留著 LINE 的權限頁，系統只把那一頁叫到前面、沒開新的。先把留著的清掉再開
                val cmd = pageCmd(p.what)
                val out = root(cmd)
                Thread.sleep(2_500L)
                val top = root("dumpsys activity activities | grep -m 1 ResumedActivity").trim()
                DiagLog.add("解鎖", "叫出「${p.what}」那一頁：" + out.replace('\n', ' ').take(260) + " 現在最前面：" + top.take(160))
                DiagLog.add("解鎖", "那一頁上的字：" + try { labels() } catch (_: Throwable) { "讀不到" })
            }
            if (p.what == "檢查") ctx?.let { MsgLook.run(it) }
            if (p.what != "信任代理") blue()
            state("叫頁之後")
        }.start()
    }

    /** 0.92.1（16:03 JJ：「沒在清單裡面啊」）：手機配對過哪些藍牙、是哪一種、現在連著沒、連線有沒有加密。位址遮掉。只讀。 */
    private fun blue() {
        for ((name, cmd) in listOf(
            "配對過的藍牙" to "dumpsys bluetooth_manager | grep -A 40 -i 'Bonded devices' | head -44 | cut -c1-160 | $HIDE",
            "現在連著的" to "dumpsys bluetooth_manager | grep -i -E 'mConnectionState|ConnectionState:|STATE_CONNECTED|mActiveDevice|isEncrypted|encrypt|auth' | head -30 | cut -c1-160 | $HIDE",
            "藍牙設定檔" to "grep -E '^\\[|^(Name|Aliase|DevType|DevClass|LinkKeyType|PinLength|LE_KEY_[A-Z]+ ?=)' /data/misc/bluedroid/bt_config.conf | sed -E 's/(LE_KEY_[A-Z]+ ?=).*/\\1有/' | $HIDE | tail -60",
            "Google 那邊說的" to "logcat -d -t 4000 2>/dev/null | grep -i -E 'trustagent|trustlet|TrustedDevice|Coffee' | tail -25 | cut -c1-220 | $HIDE"
        )) {
            var used = 0
            for (line in root(cmd).lines()) {
                if (line.isBlank()) continue
                used += line.length + 40
                if (used > 3_500) break
                DiagLog.add("解鎖", "$name：${line.trim().take(200)}")
            }
        }
        // 沒有 root 也問得到的那一份：App 看到的配對清單（Google 的清單就是從這裡挑的）
        try {
            val am = ctx?.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter
            am?.bondedDevices?.forEach { d ->
                DiagLog.add("解鎖", "App 看得到的：" + d.name + " 種類=" + d.type + " 類別=" + (d.bluetoothClass?.majorDeviceClass?.toString(16) ?: "無") + "/" + (d.bluetoothClass?.deviceClass?.toString(16) ?: "無") + " 連著=" + (try { d.javaClass.getMethod("isConnected").invoke(d) } catch (_: Throwable) { "?" }) + " 加密=" + (try { d.javaClass.getMethod("isEncrypted").invoke(d) } catch (_: Throwable) { "?" }))
            } ?: DiagLog.add("解鎖", "App 問不到配對清單")
        } catch (t: Throwable) { DiagLog.add("解鎖", "App 問不到配對清單：${t.javaClass.simpleName}") }
    }
    @Volatile private var ctx: Context? = null

    /** 看解鎖零件現在開了沒、眼鏡連著的時候有沒有算「信任」。只讀。 */
    fun state(why: String) {
        val out = root("dumpsys trust 2>&1 | head -30 | cut -c1-200 | $HIDE")
        val keep = out.lines().map { it.trim() }.filter { it.startsWith("User") && it.contains("current") || it.contains("bound=") || it.contains("Agent") || it.contains("message") || it.startsWith("#") }.take(14).joinToString("｜")
        if (keep == lastState) return
        lastState = keep
        DiagLog.add("解鎖", "$why：$keep")
    }
    fun stateLater(why: String) { if (watching()) Thread { state(why) }.start() }

    /** JJ 自己按：把那一頁叫出來。只是打開，裡面要不要設由他決定。 */
    fun open(done: (Boolean) -> Unit) {
        val page = Prefs.trustPage
        if (page.isEmpty()) { done(false); return }
        Thread {
            val out = root("am start -n $page")
            val ok = !out.contains("Error") && !out.contains("Exception") && !out.contains("問不到")
            DiagLog.add("查解鎖", "打開延長解鎖那一頁：" + (if (ok) "叫出來了" else "叫不出來") + "（" + out.replace('\n', ' ').take(160) + "）")
            done(ok)
        }.start()
    }
}
