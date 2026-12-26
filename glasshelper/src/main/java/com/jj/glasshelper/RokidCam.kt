package com.jj.glasshelper

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.database.ContentObserver
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.provider.MediaStore
import android.view.accessibility.AccessibilityEvent
import org.json.JSONObject

/**
 * 替手機上的 GlassTalk 打開／關掉 Rokid 自己的拍照頁（有預覽的那個）。
 *
 * 做法跟 Rokid 桌面點「拍照」完全一樣：連上眼鏡系統的 MasterAssistService，送「打開 camera_page」這個命令。
 * 所以預覽、點一下拍、點兩下離開、縮圖，全部是 Rokid 原本的，這裡不碰相機、不讀照片。
 * 不直接叫那個畫面起來，是因為那樣 Rokid 不知道拍照頁開著，點兩下會關不掉。
 *
 * 回報給手機的只有狀態：opened（預覽出來了）、shot（拍了）、gone（離開了）、fail（沒開起來）。
 * 平常這裡什麼都不做；只有手機叫的時候才動，最久 90 秒一定自己收掉。都在主執行緒。
 */
class RokidCam(private val svc: HelperService, private val say: (String) -> Unit) {

    private companion object {
        const val PKG = "com.rokid.os.sprite.assistserver"
        const val SERVICE = "com.rokid.os.sprite.assist.MasterAssistService"
        const val DESC = "com.rokid.os.sprite.assist.server.IAssistServer"
        const val CODE_CONTROL = 3
        const val SCENE = "camera_page"
        const val MAX_MS = 90_000L
    }

    private val h = Handler(Looper.getMainLooper())
    private var conn: ServiceConnection? = null
    private var remote: IBinder? = null
    private var pagesBefore: Array<String>? = null

    var active = false
        private set
    private var startedAt = 0L
    private var openedAt = 0L
    private var enterAt = 0L
    private var shot = false
    private var closing = false
    private var away = 0

    private fun now() = System.currentTimeMillis()

    fun open() {
        if (active) { say("CAM note already on"); return }
        active = true
        startedAt = now(); openedAt = 0L; enterAt = 0L; shot = false; closing = false; away = 0
        watchPages(true)
        try { svc.contentResolver.registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, media) } catch (e: Throwable) { say("CAM note observer ${e.javaClass.simpleName}") }
        try {
            svc.registerReceiver(button, android.content.IntentFilter().apply {
                addAction("com.android.action.ACTION_SPRITE_BUTTON_CLICK")
                addAction("com.android.action.ACTION_SPRITE_BUTTON_UP")
            })
        } catch (e: Throwable) { say("CAM note button ${e.javaClass.simpleName}") }
        command("cmd_open_scene_with_ignore_tips", JSONObject().put("sceneKey", SCENE).put("useTips", true).put("aiAssist", false))
        h.removeCallbacks(tick)
        h.postDelayed(tick, 300L)
    }

    fun close(why: String) {
        if (!active || closing) return
        closing = true
        say("CAM note closing ($why)")
        command("cmd_scene_stop_by_launcher", JSONObject().put("sceneKey", SCENE).put("status", false))
        // 正常會看到拍照頁收掉；沒看到也不能一直掛著
        h.postDelayed({ if (active) finish("gone after-close") }, 2500L)
    }

    /** 眼鏡上換了畫面。只看是哪個程式的哪個畫面，不看內容。 */
    fun event(e: AccessibilityEvent) {
        if (!active || e.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = e.packageName?.toString().orEmpty()
        val cls = e.className?.toString().orEmpty()
        if (pkg == PKG && cls.contains("CameraActivity")) { opened("event"); return }
        if (openedAt != 0L && cls.endsWith("Activity")) finish("gone " + cls.substringAfterLast('.'))
    }

    /** 鏡腿按了什麼（已經放給 Rokid 了，這裡只是知道一下）。 */
    fun key(name: String) { if (name == "KEY_ENTER") pressed("tap") }

    // 0.23.1：快門不只一種。12-26 09:20 JJ 是按眼鏡上那顆實體鍵拍的，它不走鍵盤那條路，是用系統廣播送出來的，
    // 0.23.0 只認點觸控板，所以以為他沒拍。
    private val button = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) { pressed("button " + i?.action?.substringAfterLast('_').orEmpty()) }
    }

    private fun pressed(how: String) {
        if (!active || openedAt == 0L) return
        say("CAM note pressed $how")
        enterAt = now()
        // 系統沒說有新照片、可是預覽早就好了：多半也拍了，四秒後先當成拍了
        val mine = enterAt
        if (mine - openedAt > 2000L) h.postDelayed({ if (active && !shot && enterAt == mine) gotShot("guess") }, 4000L)
    }

    private val media = object : ContentObserver(h) {
        // 拍照頁把照片存好之後，會請系統登記這個檔案，這裡就會收到。這是最準的，不管用哪一種方式按快門都有。
        // 只有「刪掉」的通知不算（自動同步傳完會刪檔）。
        override fun onChange(selfChange: Boolean, uris: MutableCollection<android.net.Uri>, flags: Int) {
            val added = flags and (android.content.ContentResolver.NOTIFY_INSERT or android.content.ContentResolver.NOTIFY_UPDATE) != 0 || flags == 0
            if (!active || shot) return
            say("CAM note media flags=$flags n=${uris.size} pressed=${if (enterAt == 0L) "no" else "${now() - enterAt}ms ago"}")
            if (openedAt != 0L && added) gotShot("media")
        }
    }

    private fun gotShot(how: String) {
        shot = true
        say("CAM shot $how")
    }

    private fun opened(how: String) {
        if (openedAt != 0L) return
        openedAt = now()
        say("CAM opened $how ${openedAt - startedAt}ms")
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!active) return
            val front = try { svc.rootInActiveWindow?.packageName?.toString().orEmpty() } catch (_: Throwable) { "" }
            if (openedAt == 0L && front == PKG) opened("poll")
            // 萬一沒收到「換畫面」的通知：最前面連續一秒多不是拍照頁，也算離開了
            if (openedAt != 0L && front.isNotEmpty() && front != PKG) { if (++away >= 5) { finish("gone poll front=$front"); return } } else away = 0
            if (openedAt == 0L && now() - startedAt > 5000L) { finish("fail not-opened front=$front"); return }
            if (now() - startedAt > MAX_MS) { close("too long"); return }
            h.postDelayed(this, 300L)
        }
    }

    private fun finish(what: String) {
        if (!active) return
        active = false
        h.removeCallbacks(tick)
        try { svc.contentResolver.unregisterContentObserver(media) } catch (_: Throwable) {}
        try { svc.unregisterReceiver(button) } catch (_: Throwable) {}
        watchPages(false)
        say("CAM $what" + (if (what.startsWith("gone")) " enter=${enterAt != 0L}" else ""))
        val c = conn
        conn = null; remote = null
        if (c != null) try { svc.unbindService(c) } catch (_: Throwable) {}
    }

    /** 平常只收「設定」的畫面變化；拍照頁開著的這段時間多收 Rokid 自己那兩個程式的，結束就改回去。 */
    private fun watchPages(on: Boolean) {
        try {
            val i = svc.serviceInfo ?: return
            if (on) {
                pagesBefore = i.packageNames
                i.packageNames = (i.packageNames ?: arrayOf()) + arrayOf(PKG, "com.rokid.os.sprite.launcher")
            } else {
                val b = pagesBefore ?: return
                pagesBefore = null
                i.packageNames = b
            }
            svc.serviceInfo = i
        } catch (e: Throwable) {
            say("CAM note pages ${e.javaClass.simpleName}")
        }
    }

    private fun command(type: String, data: JSONObject) {
        val json = JSONObject().put("type", type).put("data", data).toString()
        val r = remote
        if (r != null && r.isBinderAlive) { transact(r, json); return }
        val c = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (service == null) { finish("fail no-binder"); return }
                remote = service
                transact(service, json)
            }
            override fun onServiceDisconnected(name: ComponentName?) { remote = null }
        }
        try {
            val old = conn
            conn = null
            if (old != null) try { svc.unbindService(old) } catch (_: Throwable) {}
            val ok = svc.bindService(Intent().setComponent(ComponentName(PKG, SERVICE)), c, Context.BIND_AUTO_CREATE)
            conn = c
            if (!ok) finish("fail bind")
        } catch (e: Throwable) {
            finish("fail bind ${e.javaClass.simpleName}")
        }
    }

    private fun transact(b: IBinder, json: String) {
        val d = Parcel.obtain()
        val r = Parcel.obtain()
        try {
            d.writeInterfaceToken(DESC)
            d.writeString(svc.packageName)
            d.writeString(json)
            b.transact(CODE_CONTROL, d, r, 0)
            r.readException()
        } catch (e: Throwable) {
            finish("fail send ${e.javaClass.simpleName}")
        } finally {
            d.recycle(); r.recycle()
        }
    }
}
