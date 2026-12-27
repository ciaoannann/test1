package com.jj.glasstalk

import android.content.Context

/**
 * 眼鏡重開機了，就把「為什麼」查出來寫進紀錄。只看，不改眼鏡上任何東西。
 *
 * 12-26 09:35 JJ 用那句話拍照，照片存好之後大約兩三秒眼鏡自己重開。那一刻前後的系統記錄在眼鏡裡，
 * 重開之後從外面看不到原因，所以每次小幫手連上來就看一下「這次開機的編號」，跟上次不一樣就是重開過，才去讀原因。
 * 讀的東西都是寫死在這裡的；系統記錄只挑跟電、溫度、相機、當掉有關的行，不拿對話。
 */
object GlassBoot {

    @Volatile private var busy = false
    private const val MAX_CHARS = 13_000      // 匯出的紀錄只有三萬字，不能把別的擠掉
    private const val WAIT_MS = 20_000L       // 剛開機先讓它忙完

    private const val WORDS = "'bootreason|boot.reason|shutdown|reboot|panic|watchdog|FATAL|Fatal signal|system_server|lowmemory|undervolt|uvlo|brown|thermal|over.?temp|battery|soc=|camera_page|CameraPageManager|CameraService|cameraserver|glasshelper'"

    // 0.86.1：12-27 早上眼鏡忽然不認得手機。只看「認得幾支、上次什麼時候連的、多久沒用會忘記」，鑰匙本身不寫。
    private val LOOKS = listOf(
        "偵錯配對多久會忘" to "settings get global adb_allowed_connection_time",
        "偵錯配對紀錄" to "dumpsys adb | grep -o -i -E 'lastConnection=.[0-9]+|lastConnected=.[0-9]+' | tail -6",
        "開機多久" to "cat /proc/uptime",
        "重開原因" to "getprop | grep -i -E 'boot.?reason|reboot|shutdown'",
        "電池現在" to "dumpsys battery | grep -i -E 'level|voltage|temperature|status|health|powered'",
        "溫度" to "dumpsys thermalservice | grep -i -E 'Status|Temperature' | head -14",
        "系統存的事故" to "dumpsys dropbox | grep -E '^2' | grep -v _wtf | tail -16",
        "重開前的核心" to "cat /sys/fs/pstore/console-ramoops* 2>&1 | tail -22 | cut -c1-170",
        "重開前的系統" to "logcat -L -d -b all 2>&1 | grep -E $WORDS | tail -45 | cut -c1-190",
        "上次系統當掉" to "dumpsys dropbox --print system_server_crash 2>&1 | grep -v -E '^(Drop box|Max entries|Low priority|Searching)' | tail -14 | cut -c1-170",
        "上次系統卡死" to "dumpsys dropbox --print system_server_watchdog 2>&1 | grep -v -E '^(Drop box|Max entries|Low priority|Searching)' | head -14 | cut -c1-170",
        "當掉的程式" to "dumpsys dropbox --print SYSTEM_TOMBSTONE 2>&1 | grep -E '^20|^Cmdline|^pid:|^signal|^Abort' | tail -24 | cut -c1-170",
        "開機前後的電壓" to "dumpsys batterystats --history 2>/dev/null | grep -B 16 ' START' | grep -E 'volt=|START|SHUTDOWN|TIME' | tail -26 | cut -c1-170",
        "電壓經過" to "dumpsys batterystats --history 2>/dev/null | grep -E 'volt=|START|SHUTDOWN|camera' | tail -12 | cut -c1-170"
    )

    // 0.86.5：12-27 早上配對為什麼會不見。只看一次、只看不改：設定頁什麼時候被打開過、哪些系統程式更新過、
    // 開機時的時鐘對不對、存配對的檔案什麼時候動過。鑰匙的內容不讀，別的 App 開過什麼也不看。
    private val PAIR_CASE = listOf(
        "開關機" to "dumpsys usagestats | grep -E 'type=DEVICE_(STARTUP|SHUTDOWN)' | cut -c1-120 | sort -u | tail -16",
        "設定頁" to "dumpsys usagestats | grep 'package=com.android.settings ' | grep -E 'type=ACTIVITY_(RESUMED|STOPPED|DESTROYED)' | sed -E 's/ taskRoot.*//' | cut -c1-170 | sort -u | tail -70",
        "這兩天更新的程式" to "dumpsys package packages | grep -E '^  Package .|lastUpdateTime=' | grep -B 1 -E 'lastUpdateTime=(2026-12-2[67]|19|202[0-5])' | grep -A 1 -E 'Package .(com.rokid|com.jj|com.android.settings|android)' | grep -v '^--' | cut -c1-90 | tail -40",
        "系統版本" to "getprop | grep -E 'ro.build.(version.incremental|date.utc|date|display.id)|ro.vendor.build.date.utc|ota'",
        "配對檔" to "stat -c '%y %s %n' /data/misc/adb /data/misc/adb/adb_keys /data/misc/adb/adb_temp_keys.xml 2>&1",
        "認得幾支" to "dumpsys adb | grep -c RokidProbe",
        "時鐘" to "date; cat /sys/class/rtc/rtc0/date /sys/class/rtc/rtc0/time 2>&1; getprop | grep -i sync.time",
        "校時" to "dumpsys time_detector | grep -v -i location | cut -c1-190 | tail -30",
        "以前的開機" to "dumpsys dropbox | grep -E 'SYSTEM_(BOOT|RESTART|RECOVERY)' | tail -24",
        "開機經過" to "dumpsys batterystats --history 2>/dev/null | grep -E 'START|SHUTDOWN|TIME:|RESET' | cut -c1-120 | tail -30",
        "設定" to "settings list global | grep -i -E 'adb|development_settings'"
    )
    private const val CASE_ID = "1227a"

    /** 查完上面那一次之後：把「配對七天不更新就忘記」改成不會過期。要 JJ 點頭才開。 */
    private const val KEEP_PAIR = false

    private fun pairCase(ctx: Context) {
        if (Prefs.glassCase == CASE_ID) return
        val outs = Temple.look(ctx, PAIR_CASE.map { it.second }) ?: return
        Prefs.glassCase = CASE_ID
        var used = 0
        for ((i, o) in outs.withIndex()) {
            val name = PAIR_CASE[i].first
            if (o.isBlank()) { DiagLog.add("查配對", "$name：（空的）"); continue }
            for (line in o.lines()) {
                if (line.isBlank()) continue
                used += line.length + 40
                if (used > MAX_CHARS) break
                DiagLog.add("查配對", "$name：${line.trim().take(200)}")
            }
        }
        DiagLog.add("查配對", "看完了" + if (used > MAX_CHARS) "（太長，後面的沒寫）" else "")
    }

    private fun keepPair(ctx: Context) {
        if (!KEEP_PAIR) return
        val now = Temple.look(ctx, listOf("settings get global adb_allowed_connection_time"))?.firstOrNull()?.trim() ?: return
        if (now == "0") return
        val after = Temple.look(ctx, listOf("settings put global adb_allowed_connection_time 0; settings get global adb_allowed_connection_time"))?.firstOrNull()?.trim()
        DiagLog.add("配對", "眼鏡的「配對多久會忘」：$now → ${after ?: "沒改成"}（0＝不會過期）")
    }

    /** 小幫手一連上就叫。不在主執行緒做事。 */
    fun check(ctx: Context) {
        if (busy) return
        busy = true
        Thread {
            try {
                Thread.sleep(WAIT_MS)
                if (GlassCamera.on || PhotoAttach.running) Thread.sleep(WAIT_MS)
                val id = Temple.look(ctx, listOf("cat /proc/sys/kernel/random/boot_id"))?.firstOrNull()?.trim().orEmpty()
                if (id.matches(Regex("[0-9a-f-]{36}")) && id != Prefs.glassBootId) {
                    val had = Prefs.glassBootId.isNotEmpty()
                    val outs = Temple.look(ctx, LOOKS.map { it.second })
                    if (outs != null) {
                        Prefs.glassBootId = id
                        DiagLog.add("重開機", if (had) "眼鏡重開過了，查原因（只看不改）" else "第一次看這副眼鏡的開機紀錄（只看不改）")
                        var used = 0
                        for ((i, o) in outs.withIndex()) {
                            val name = LOOKS[i].first
                            if (o.isBlank()) { DiagLog.add("重開機", "$name：（空的）"); continue }
                            for (line in o.lines()) {
                                if (line.isBlank()) continue
                                used += line.length + 40
                                if (used > MAX_CHARS) break
                                DiagLog.add("重開機", "$name：${line.trim().take(200)}")
                            }
                        }
                        DiagLog.add("重開機", "看完了" + if (used > MAX_CHARS) "（太長，後面的沒寫）" else "")
                    }
                }
                pairCase(ctx)
                keepPair(ctx)
            } catch (t: Throwable) {
                DiagLog.error("重開機", "查不到", t)
            } finally {
                busy = false
            }
        }.apply { isDaemon = true; name = "glass-boot"; start() }
    }
}
