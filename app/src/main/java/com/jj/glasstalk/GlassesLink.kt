package com.jj.glasstalk

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import com.rokid.sprite.aiapp.externalapp.IAiEventCallback
import com.rokid.sprite.aiapp.externalapp.ICustomViewCallback
import com.rokid.sprite.aiapp.externalapp.IDeviceStatusCallback
import com.rokid.sprite.aiapp.externalapp.IMediaStreamService
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 眼鏡這一端的所有事情：向 Hi Rokid 取得授權、建立連線、在鏡片上開一個文字畫面並更新它。
 *
 * 做法：直接綁定 Hi Rokid App 提供的服務（AIDL 介面來自 Rokid 官方 CXR-L SDK）。
 * 官方 SDK 的高階包裝在海外版 Hi Rokid 上連不起來，所以這裡自己指定要連哪一個 App：
 * 先找海外版 Hi Rokid（com.rokid.sprite.global.aiapp），沒有才找中國版 Rokid AI。
 *
 * 流程：授權拿 token → bindService → 服務連上 + 眼鏡已連線 → openCustomView(JSON)
 *       → onCustomViewOpened → 之後用 updateCustomView 換文字
 *
 * 所有對外的方法都請在主執行緒呼叫。
 */
object GlassesLink {

    private const val TAG = "GlassesLink"
    const val AUTH_REQUEST_CODE = 1001

    private const val PKG_GLOBAL = "com.rokid.sprite.global.aiapp"
    private const val PKG_CN = "com.rokid.sprite.aiapp"
    private const val AUTH_ACTION = "com.rokid.sprite.aiapp.externalapp.AUTHORIZATION"
    private const val SERVICE_ACTION = "com.rokid.sprite.aiapp.externalapp.MEDIA_STREAM_SERVICE"
    private const val EXTRA_AUTH_RESULT = "auth_result"
    private const val EXTRA_AUTH_TOKEN = "auth_token"
    private const val EXTRA_AUTH_PACKAGE = "auth_package"
    private const val AUTH_RESULT_SUCCESS = 2001
    private const val AUTH_RESULT_CANCEL = 2003

    private const val ID_STATUS = "tv_status"
    private const val ID_BODY = "tv_body"
    private const val ID_STEP = "tv_step"
    private const val ID_USER = "tv_user"
    private const val ID_CARD = "tv_card"
    private const val ID_BATT_NUM = "tv_batt_num"
    private const val DIM = "#FF009600"   // 比較暗的綠：使用者的話、正在做什麼
    private const val ID_BATT_BOX = "batt_box"
    private val BATT_BARS = listOf("batt_l", "batt_t", "batt_b", "batt_r")
    // 電池裡面是 5 列 × 3 欄的小格子：沒充電時由下往上亮幾列代表電量，充電時排成一個閃電
    private const val BATT_ROWS = 5
    private const val BATT_COLS = 3
    private fun cellId(r: Int, c: Int) = "batt_c$r$c"
    // 閃電的樣子（上到下），1＝亮
    private val BOLT = listOf("001", "011", "111", "110", "100")
    private const val ID_BATT_NUB = "batt_nub"
    private const val ID_BATT_IN = "batt_in"
    private const val GREEN = "#FF00FF00"
    private const val BLACK = "#FF000000"
    private const val CONNECT_TIMEOUT_MS = 20_000L
    private const val REOPEN_MIN_INTERVAL_MS = 3_000L
    private const val MAX_OPEN_RETRIES = 8
    private const val RESET_MIN_INTERVAL_MS = 30_000L
    private const val POLL_INTERVAL_MS = 2_000L

    private val main = Handler(Looper.getMainLooper())

    /** Hi Rokid 的服務有沒有連上。 */
    @Volatile
    var cxrlConnected = false
        private set

    /** Hi Rokid 回報眼鏡有沒有連著。 */
    @Volatile
    var btConnected = false
        private set

    @Volatile
    var viewReady = false
        private set

    var connecting = false
        private set

    /** 最近一次的錯誤說明（給手機畫面顯示）。 */
    var lastError: String? = null
        private set

    /** 狀態有變化時通知（主執行緒）。 */
    var onStateChanged: (() -> Unit)? = null

    private var appContext: Context? = null
    private var service: IMediaStreamService? = null
    private var bound = false

    // 一開始是空的。紀錄顯示：手機把 GlassTalk 收掉又叫起來時，會自己重連，
    // 這時鏡片不該突然跳出「已連線」那句話去吵使用者。
    private var statusText = ""
    private var bodyText = ""

    /** 使用者自己按「連接眼鏡」成功時，才在鏡片上打一聲招呼。 */
    fun greet() {
        statusText = "GlassTalk"
        bodyText = "已連線，可以開始對話"
        pushIfChanged()
    }
    private var sentStatus: String? = null
    private var sentBody: String? = null
    private var lastOpenAt = 0L

    val linkReady: Boolean
        get() = cxrlConnected && btConnected

    // ───────────────────────── 診斷紀錄（顯示在手機畫面） ─────────────────────────

    private val events = ArrayList<String>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private fun note(msg: String) {
        Log.d(TAG, msg)
        DiagLog.add("眼鏡", msg)
        val line = timeFmt.format(Date()) + " " + msg
        main.post {
            events.add(line)
            while (events.size > 14) events.removeAt(0)
            onStateChanged?.invoke()
        }
    }

    fun diagnostics(): String = events.joinToString("\n")

    // ───────────────────────── 找 Hi Rokid ─────────────────────────

    private fun isInstalled(context: Context, pkg: String): Boolean {
        return try {
            context.packageManager.getPackageInfo(pkg, 0)
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** 回傳手機上裝的 Rokid 官方 App 的套件名稱；沒裝就回傳 null。 */
    fun hostPackage(context: Context): String? {
        return when {
            isInstalled(context, PKG_GLOBAL) -> PKG_GLOBAL
            isInstalled(context, PKG_CN) -> PKG_CN
            else -> null
        }
    }

    private fun hostLabel(context: Context, pkg: String): String {
        val version = try {
            context.packageManager.getPackageInfo(pkg, 0).versionName ?: "?"
        } catch (_: Throwable) {
            "?"
        }
        val name = if (pkg == PKG_GLOBAL) "Hi Rokid" else "Rokid AI"
        return "$name $version"
    }

    fun isOfficialAppInstalled(activity: Activity): Boolean = hostPackage(activity) != null

    // ───────────────────────── 授權 ─────────────────────────

    sealed class AuthOutcome {
        data class Success(val token: String) : AuthOutcome()
        data class Failed(val message: String) : AuthOutcome()
        data object Cancelled : AuthOutcome()
    }

    /**
     * 開啟 Hi Rokid 的授權畫面。結果會從 Activity.onActivityResult 回來，請交給 [handleAuthResult]。
     * 回傳 true 代表已經直接呼叫過 onResult（開不起來時）。
     */
    fun requestAuthorization(activity: Activity, onResult: (AuthOutcome) -> Unit): Boolean {
        val host = hostPackage(activity)
        if (host == null) {
            note("找不到 Hi Rokid")
            onResult(AuthOutcome.Failed("手機上找不到 Hi Rokid"))
            return true
        }
        return try {
            note("向 ${hostLabel(activity, host)} 要求授權")
            val intent = Intent(AUTH_ACTION).setPackage(host)
            activity.startActivityForResult(intent, AUTH_REQUEST_CODE)
            false
        } catch (t: Throwable) {
            note("授權畫面開不起來：${t.javaClass.simpleName} ${t.message ?: ""}")
            onResult(AuthOutcome.Failed("Hi Rokid 的授權畫面開不起來，請先把 Hi Rokid 更新到最新版"))
            true
        }
    }

    fun handleAuthResult(resultCode: Int, data: Intent?): AuthOutcome {
        if (resultCode != Activity.RESULT_OK || data == null) {
            note("授權沒有完成（resultCode=$resultCode）")
            return AuthOutcome.Cancelled
        }
        val code = data.getIntExtra(EXTRA_AUTH_RESULT, -1)
        return when (code) {
            AUTH_RESULT_SUCCESS -> {
                val token = data.getStringExtra(EXTRA_AUTH_TOKEN) ?: ""
                if (token.isBlank()) {
                    Prefs.token = ""
                    note("授權成功但沒有拿到授權碼")
                    AuthOutcome.Failed("沒有拿到授權碼")
                } else {
                    Prefs.token = token
                    note("授權成功")
                    AuthOutcome.Success(token)
                }
            }
            AUTH_RESULT_CANCEL -> {
                note("授權被取消")
                AuthOutcome.Cancelled
            }
            else -> {
                Prefs.token = ""
                note("授權失敗（代碼 $code）")
                AuthOutcome.Failed("授權失敗（代碼 $code）")
            }
        }
    }

    // ───────────────────────── 連線 ─────────────────────────

    private var lastLoggedConnected: Boolean? = null
    private var lastInfoKeys = ""

    /** 眼鏡電量（百分比）。Hi Rokid 沒給、或還沒收到，就是 null。 */
    @Volatile
    var glassesBattery: Int? = null
        private set

    private fun findBattery(json: String, keys: MutableList<String>): Int? {
        var hit: Int? = null
        fun walk(o: Any?, path: String) {
            when (o) {
                is JSONObject -> {
                    val it = o.keys()
                    while (it.hasNext()) {
                        val k = it.next()
                        val v = o.opt(k)
                        val p = if (path.isEmpty()) k else "$path.$k"
                        if (v is JSONObject || v is JSONArray) walk(v, p) else {
                            keys.add(p)
                            val lk = k.lowercase()
                            val looks = (lk.contains("batter") || lk.contains("electri") || lk == "power" || lk.contains("powerlevel") || lk == "soc")
                                && !lk.contains("charg") && !lk.contains("status") && !lk.contains("state")
                            if (looks && hit == null) {
                                val n = when (v) {
                                    is Number -> v.toInt()
                                    is String -> v.trim().removeSuffix("%").toIntOrNull()
                                    else -> null
                                }
                                if (n != null && n in 0..100) hit = n
                            }
                        }
                    }
                }
                is JSONArray -> if (o.length() > 0) walk(o.opt(0), "$path[]")
            }
        }
        try {
            walk(JSONObject(json), "")
        } catch (e: Exception) {
            keys.add("（不是 JSON，長度 ${json.length}）")
        }
        return hit
    }

    private val deviceCallback = object : IDeviceStatusCallback.Stub() {
        override fun onDeviceConnectChanged(connected: Boolean) {
            // 眼鏡沒開的時候 Hi Rokid 會每 40 秒回報一次 false，只在有變化時才記
            if (lastLoggedConnected != connected) {
                lastLoggedConnected = connected
                note("眼鏡連線狀態：$connected")
            }
            main.post {
                btConnected = connected
                onLinkStateChanged()
            }
        }

        override fun onDeviceInfoNotifiy(infoJson: String?) {
            // Hi Rokid 送來的眼鏡資訊。裡面有沒有電量、叫什麼名字，官方文件沒寫，
            // 所以先記下它有哪些欄位（只記欄位名稱，不記內容，免得把序號之類的寫進紀錄），
            // 再試著找名字像電量、數值在 0–100 的欄位。
            val json = infoJson ?: return
            val keys = ArrayList<String>()
            val found = findBattery(json, keys)
            val sig = keys.joinToString(",")
            if (sig != lastInfoKeys) {
                lastInfoKeys = sig
                DiagLog.add("眼鏡", "眼鏡資訊的欄位：${sig.take(400)}；找到的電量：${found ?: "沒有"}")
            }
            if (found != null && found != glassesBattery) {
                glassesBattery = found
                DiagLog.add("眼鏡", "眼鏡電量：$found%")
            }
        }

        override fun onWearingStatusNotify(wearing: Boolean) {
            DiagLog.add("眼鏡", "配戴狀態：$wearing")
        }

        override fun onCurrentScenesNotify(scenesJson: String?) {
            DiagLog.add("眼鏡", "眼鏡目前的功能：${(scenesJson ?: "").take(240)}")
            main.post { RokidTurn.scenes(scenesJson ?: "") }
        }
    }

    // 0.74.0：Rokid 自己的助理醒了、結束了（官方連線本來就有的通知，只聽，不去攔它）
    private val aiCallback = object : IAiEventCallback.Stub() {
        override fun onAiKeyDown() { DiagLog.add("Rokid 助理", "通知：醒了"); main.post { RokidTurn.woke() } }
        override fun onAiKeyUp() { DiagLog.add("Rokid 助理", "通知：聽完了") }
        override fun onAiExit() { DiagLog.add("Rokid 助理", "通知：結束"); main.post { RokidTurn.exited() } }
        override fun onInterruptAiWake(interrupted: Boolean) { DiagLog.add("Rokid 助理", "通知：喚醒被攔=$interrupted") }
        override fun onGlassAppResumeChange(from: String?, to: String?) { DiagLog.add("眼鏡", "眼鏡最前面的程式：${(from ?: "").take(60)} → ${(to ?: "").take(60)}") }
    }

    private val viewCallback = object : ICustomViewCallback.Stub() {
        override fun onCustomViewOpened() {
            note("鏡片畫面已開啟")
            main.post {
                viewReady = true
                pushIfChanged()
                onStateChanged?.invoke()
            }
        }

        override fun onCustomViewUpdated() {
        }

        override fun onCustomViewClosed() {
            note("鏡片畫面被關閉")
            main.post {
                viewReady = false
                sentStatus = null
                sentBody = null
                onStateChanged?.invoke()
            }
        }

        override fun onCustomViewIconsSent() {
        }

        override fun onCustomViewError(code: Int, msg: String?) {
            note("鏡片畫面錯誤 $code ${msg ?: ""}")
            main.post {
                viewReady = false
                sentStatus = null
                sentBody = null
                lastError = "鏡片畫面錯誤（$code）${msg ?: ""}"
                onStateChanged?.invoke()
            }
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (binder == null) {
                note("Hi Rokid 服務回傳空的連線")
                markServiceGone("Hi Rokid 沒有提供連線")
                return
            }
            val svc = IMediaStreamService.Stub.asInterface(binder)
            service = svc
            try {
                svc.registerDeviceStatusCallback(deviceCallback)
            } catch (t: Throwable) {
                note("註冊眼鏡狀態通知失敗：${t.message ?: t.javaClass.simpleName}")
            }
            try {
                svc.registerCustomViewCallback(viewCallback)
            } catch (t: Throwable) {
                note("註冊鏡片畫面通知失敗：${t.message ?: t.javaClass.simpleName}")
            }
            try {
                svc.registAiEventCallback(aiCallback)
            } catch (t: Throwable) {
                note("註冊 Rokid 助理通知失敗：${t.message ?: t.javaClass.simpleName}")
            }
            val glass = queryDeviceConnected()
            note("Hi Rokid 服務已連上，眼鏡連線=$glass")
            cxrlConnected = true
            btConnected = glass
            onLinkStateChanged()
            if (!glass) {
                main.removeCallbacks(pollRunnable)
                main.postDelayed(pollRunnable, POLL_INTERVAL_MS)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            note("Hi Rokid 服務中斷")
            markServiceGone("和 Hi Rokid 的連線中斷了")
        }

        override fun onBindingDied(name: ComponentName?) {
            note("Hi Rokid 服務結束")
            markServiceGone("Hi Rokid 被關掉了，請重新打開它再連一次")
        }

        override fun onNullBinding(name: ComponentName?) {
            note("Hi Rokid 拒絕連線（可能是授權失效）")
            markServiceGone("Hi Rokid 拒絕連線，請再按一次「連接眼鏡」重新授權")
        }
    }

    /** 0.99.81：開或關 Rokid 官方那條眼鏡收音（只給 [OwnVoice] 的測試用）。回一句話說結果。不要在主執行緒叫。 */
    fun ownAudio(cb: com.rokid.sprite.aiapp.externalapp.IAudioStreamCallback, on: Boolean): String {
        val svc = service ?: return "和 Hi Rokid 沒有連著"
        return try {
            if (on) {
                val was = svc.isAudioStreaming()
                val r = svc.registerAudioCallback(cb)
                val s = svc.startAudioStream(1)      // 1＝沒壓縮的聲音（PCM）
                "本來就開著=$was 登記=$r 開始=$s"
            } else {
                val s = svc.stopAudioStream()
                val r = svc.unregisterAudioCallback(cb)
                "停止=$s 取消登記=$r 還開著=${svc.isAudioStreaming()}"
            }
        } catch (t: Throwable) { "出錯：${t.javaClass.simpleName} ${t.message ?: ""}" }
    }

    private fun queryDeviceConnected(): Boolean {
        val svc = service ?: return false
        return try {
            svc.isDeviceConnected()
        } catch (t: Throwable) {
            note("查詢眼鏡狀態失敗：${t.message ?: t.javaClass.simpleName}")
            false
        }
    }

    /** 有些情況下 Hi Rokid 不會主動通知眼鏡已連上，所以連上服務後自己再問幾次。 */
    private val pollRunnable = object : Runnable {
        override fun run() {
            if (service == null || btConnected) return
            if (queryDeviceConnected()) {
                note("查到眼鏡已連線")
                btConnected = true
                onLinkStateChanged()
            } else {
                main.postDelayed(this, POLL_INTERVAL_MS)
            }
        }
    }

    private val timeoutRunnable = Runnable {
        if (connecting && !linkReady) {
            connecting = false
            lastError = if (!cxrlConnected) {
                "Hi Rokid 沒有回應。請打開 Hi Rokid 停在它的主畫面幾秒，再回來按「連接眼鏡」"
            } else {
                "已連上 Hi Rokid，但它說眼鏡沒有連線。請在 Hi Rokid 確認眼鏡顯示已連接"
            }
            note("連線逾時（服務=$cxrlConnected 眼鏡=$btConnected）")
            onStateChanged?.invoke()
        }
    }

    /** 用授權拿到的 token 建立連線。結果透過 [onStateChanged] 通知。 */
    fun connect(context: Context, token: String) {
        if (token.isBlank()) {
            lastError = "還沒有授權"
            onStateChanged?.invoke()
            return
        }
        if (connecting) return
        if (linkReady && service != null) {
            ensureViewOpen()
            return
        }
        disconnectInternal()
        val ctx = context.applicationContext
        appContext = ctx
        val host = hostPackage(ctx)
        if (host == null) {
            lastError = "手機上找不到 Hi Rokid"
            note("找不到 Hi Rokid")
            onStateChanged?.invoke()
            return
        }
        connecting = true
        lastError = null
        try {
            val intent = Intent(SERVICE_ACTION)
                .setPackage(host)
                .putExtra(EXTRA_AUTH_TOKEN, token)
                .putExtra(EXTRA_AUTH_PACKAGE, ctx.packageName)
            bound = ctx.bindService(intent, connection, Context.BIND_AUTO_CREATE)
            note("連接 ${hostLabel(ctx, host)}：${if (bound) "已送出" else "被拒絕"}")
            if (!bound) {
                connecting = false
                try {
                    ctx.unbindService(connection)
                } catch (_: Throwable) {
                }
                lastError = "連不上 Hi Rokid。請把 Hi Rokid 更新到最新版，再按一次「連接眼鏡」"
            } else {
                main.removeCallbacks(timeoutRunnable)
                main.postDelayed(timeoutRunnable, CONNECT_TIMEOUT_MS)
            }
        } catch (t: Throwable) {
            note("連線發生例外：${t.javaClass.simpleName} ${t.message ?: ""}")
            connecting = false
            bound = false
            lastError = "連線失敗：${t.message ?: t.javaClass.simpleName}"
        }
        onStateChanged?.invoke()
    }

    fun disconnect() {
        parked = false
        disconnectInternal()
        note("已中斷眼鏡連線")
        onStateChanged?.invoke()
    }

    private fun markServiceGone(message: String) {
        main.post {
            val ctx = appContext
            if (bound && ctx != null) {
                try {
                    ctx.unbindService(connection)
                } catch (_: Throwable) {
                }
            }
            bound = false
            service = null
            connecting = false
            cxrlConnected = false
            btConnected = false
            viewReady = false
            sentStatus = null
            sentBody = null
            lastError = message
            main.removeCallbacks(timeoutRunnable)
            main.removeCallbacks(pollRunnable)
            onStateChanged?.invoke()
        }
    }

    private fun disconnectInternal() {
        main.removeCallbacks(timeoutRunnable)
        main.removeCallbacks(pollRunnable)
        val svc = service
        if (svc != null) {
            try {
                if (viewReady) svc.closeCustomView()
            } catch (_: Throwable) {
            }
            try {
                svc.unregisterDeviceStatusCallback(deviceCallback)
            } catch (_: Throwable) {
            }
            try {
                svc.unregisterCustomViewCallback(viewCallback)
            } catch (_: Throwable) {
            }
        }
        val ctx = appContext
        if (bound && ctx != null) {
            try {
                ctx.unbindService(connection)
            } catch (_: Throwable) {
            }
        }
        bound = false
        service = null
        connecting = false
        cxrlConnected = false
        btConnected = false
        viewReady = false
        sentStatus = null
        sentBody = null
        lastOpenAt = 0L
    }

    private fun onLinkStateChanged() {
        if (linkReady) {
            if (connecting) {
                connecting = false
                main.removeCallbacks(timeoutRunnable)
            }
            main.removeCallbacks(pollRunnable)
            lastError = null
            ensureViewOpen()
        } else {
            viewReady = false
            sentStatus = null
            sentBody = null
        }
        onStateChanged?.invoke()
    }

    // ───────────────────────── 鏡片畫面 ─────────────────────────

    /** 設定鏡片上方那一小行狀態（例如「聆聽中」）。 */
    fun setStatus(text: String) {
        statusText = text
        pushIfChanged()
    }

    /** 設定鏡片主要顯示的文字（字幕）。 */
    fun setBody(text: String) {
        if (text.isEmpty()) userText = ""
        bodyText = text
        pushIfChanged()
    }

    // 「一問一答」排法裡，右上那一句使用者的話
    private var userText = ""
    private var sentUser: String? = null

    fun setUserText(text: String) {
        userText = text
        // 0.55.0：使用者開口把卡片叫回來。那句話裡有「卡片」再加一個「回來／再出來／再看／再畫／還沒看完」之類的詞才算
        //（語音轉出來的字多半是簡體，兩種都認）。只在「剛變成符合」的那一下觸發一次，字一個一個長出來不會連發。
        val hit = text.contains("卡片") && RECALL_WORDS.any { text.contains(it) }
        if (hit && !recallHit) {
            val last = lensCardLast
            if (last != null && helperActive()) {
                DiagLog.add("卡片", "聽到叫卡片回來的話，把上一張卡片再放一次")
                setLensCard(last)
            } else DiagLog.add("卡片", "聽到叫卡片回來的話，但${if (last == null) "還沒有卡片可以放" else "現在不是小幫手畫法"}")
        }
        recallHit = hit
    }
    private var recallHit = false
    private var lensCardLast: String? = null
    private val RECALL_WORDS = listOf("回來", "回来", "再出來", "再出来", "再看", "再畫", "再画", "還沒看完", "还没看完", "再一次", "再給我", "再给我")

    // 來電：電話響的時候，字幕那一塊換成「來電／誰打來的／怎麼接」三行。null 代表沒有來電。
    private var callWho: String? = null

    /** 是不是正顯示著來電畫面。 */
    fun callShowing(): Boolean = callWho != null

    fun setCall(who: String?) {
        if (callWho == who) return
        val was = callWho != null
        callWho = who
        note(if (who != null) "來電：鏡片換成來電畫面" else "來電結束：鏡片換回字幕")
        if (parked) return
        if (helperActive()) { pushIfChanged(); return }
        // 版面不一樣（多一行大字），要把畫面關掉重開；只是換名字也一樣重開
        if (who != null || was) reopenView()
    }

    // 「一問一答」排法裡，回答下面那一行小字：Claude 附的卡片（文件、檔案）的名稱
    private var cardText = ""
    private var sentCard: String? = null

    fun setCardText(text: String) {
        cardText = text
    }

    /** 字幕模式是不是用「一問一答」的排法。 */
    /** 0.69.0：Rokid 的拍照頁要用鏡片了，或用完了。跟來電一樣，讓開或拿回來。 */
    fun cameraChanged() { if (helperActive()) pushHelper() }

    fun chatStyle(): Boolean = mirrorLayout && Prefs.mirrorChatStyle

    fun setStatusAndBody(status: String, body: String) {
        // 整個清空的時候，右上那句使用者的話也要一起清，不然會剩它一行孤零零留在鏡片上
        if (status.isEmpty() && body.isEmpty()) { userText = ""; cardText = "" }
        statusText = status
        bodyText = body
        pushIfChanged()
    }

    private var promptOnly = false
    fun setPrompt(on: Boolean) { promptOnly = on }

    /** 鏡片現在是不是給 Claude 鏡像用（字比較小、一頁比較多字）。 */
    private var mirrorLayout = false

    /** 切換鏡片版面：鏡像模式或一般對話。有變才會重開畫面。 */
    fun useMirrorLayout(on: Boolean) {
        if (mirrorLayout == on) return
        mirrorLayout = on
        DiagLog.add("眼鏡", "鏡片版面切換：${if (on) "鏡像" else "對話"}")
        if (Prefs.mirrorTextSize != Prefs.lensTextSize) reopenView()
    }

    /** 字體大小改了之後呼叫，會把畫面關掉重開。 */
    fun reopenView() {
        if (helperActive()) { pushIfChanged(); return }
        val svc = service ?: return
        if (!linkReady) return
        try {
            if (viewReady) svc.closeCustomView()
        } catch (_: Throwable) {
        }
        viewReady = false
        sentStatus = null
        sentBody = null
        lastOpenAt = 0L
        // 關掉之後留一點時間給眼鏡，這段期間先不要搶著重開
        holdOpenUntil = System.currentTimeMillis() + 900L
        main.postDelayed({ ensureViewOpen() }, 1000L)
    }

    private var holdOpenUntil = 0L
    private var lastPushAt = 0L

    /**
     * 鏡片畫面可能被來電之類的事情蓋掉，而且不一定會通知我們。
     * 所以隔了一陣子沒更新、又要顯示新內容時，乾脆重開一次。
     */
    fun reopenIfIdle(idleMs: Long) {
        if (!linkReady || !viewReady) return
        if (System.currentTimeMillis() - lastPushAt < idleMs) return
        note("鏡片畫面閒置後重開")
        lastPushAt = System.currentTimeMillis()
        reopenView()
    }

    /**
     * 使用者在鏡腿連點三下說「先退下」：把鏡片畫面關掉，而且不再自己開回來，
     * 鏡片就還給 Rokid（Hi Rokid 的助手才能用）。跟眼鏡的連線留著，再點三下馬上回來。
     */
    @Volatile
    var parked = false
        private set

    /**
     * 0.62.2：GlassTalk 被重啟（自動裝新版）前如果是「退下」的，重啟後繼續退下。
     * 12-24 22:21 JJ 剛點三下退到 Rokid，27 秒後我裝新版，GlassTalk 重啟就忘了他退下，
     * 自己把鏡片搶回來、麥克風打開、音量調回去——他問「怎麼自己回來？」。
     */
    fun restoreParked() {
        if (parked) return
        parked = true
        note("被重啟前鏡片是退下的（點三下），繼續退下，不搶回來")
    }

    fun setParked(on: Boolean) {
        if (parked == on) return
        parked = on
        Prefs.parkedAt = if (on) System.currentTimeMillis() else 0L
        main.removeCallbacks(retryOpenRunnable)
        openRefusals = 0
        if (on) {
            note("鏡腿連點三下：退出鏡片畫面，不自動開回來")
            try {
                if (viewReady) service?.closeCustomView()
            } catch (_: Throwable) {
            }
            viewReady = false
            sentStatus = null
            sentBody = null
        } else {
            note("鏡腿連點三下：回到鏡片畫面")
            lastOpenAt = 0L
            holdOpenUntil = 0L
            // 紀錄顯示：連點三下的前兩下會被眼鏡當成「返回」，畫面是眼鏡自己關的；
            // 這種情況直接要求重開一定被拒絕，要重新連線才開得起來（約 0.4 秒）。所以回來時直接重連。
            val ctx = appContext
            val token = Prefs.token
            if (ctx != null && token.isNotBlank()) {
                lastResetAt = System.currentTimeMillis()
                disconnectInternal()
                connect(ctx, token)
            } else {
                ensureViewOpen()
            }
        }
        if (helperActive()) pushIfChanged()
        onStateChanged?.invoke()
    }

    private fun ensureViewOpen() {
        val svc = service ?: return
        if (parked) return
        if (helperActive()) return
        if (!linkReady || viewReady) return
        // 0.86.3：剛啟動、字幕本來就是小幫手畫的：先等它十秒，不急著開官方畫面。
        // 12-27 10:59 更新完一啟動就開官方畫面，Rokid 換畫面時把還留在工作清單裡的小幫手強制停止了，重開機也沒回來。
        val left = START_GRACE_MS - (android.os.SystemClock.elapsedRealtime() - bornAt)
        // 0.86.5：剛啟動那一瞬間鏡像還沒開始，chatStyle() 還是 false，12-27 11:54:40 就這樣漏過去，小幫手又被停了一次。所以只看設定。
        if (left > 0 && Prefs.helperDraw && Prefs.mirrorChatStyle) {
            main.removeCallbacks(retryOpenRunnable)
            main.postDelayed(retryOpenRunnable, left + 200L)
            return
        }
        val now = System.currentTimeMillis()
        if (now < holdOpenUntil) return
        if (now - lastOpenAt < REOPEN_MIN_INTERVAL_MS) return
        lastOpenAt = now
        lastPushAt = now
        try {
            val json = layoutOverride ?: buildLayoutJson()
            sentStatus = statusText
            sentBody = bodyText
            val ok = svc.openCustomView(json)
            if (ok) {
                openRefusals = 0
                note("要求開啟鏡片畫面：已送出")
            } else {
                sentStatus = null
                sentBody = null
                retryOpenLater()
            }
        } catch (t: Throwable) {
            note("開啟鏡片畫面失敗：${t.message ?: t.javaClass.simpleName}")
            sentStatus = null
            sentBody = null
            retryOpenLater()
        }
    }

    private var openRefusals = 0
    private val retryOpenRunnable = Runnable { ensureViewOpen() }

    /**
     * 眼鏡拒絕開畫面，通常是它正忙著別的事（語音助理、通話、剛關掉上一個畫面）。
     * 以前被拒絕後要等到有新的字才會再試，鏡片就一直空著。現在自己隔幾秒重試。
     */
    private fun retryOpenLater() {
        openRefusals++
        main.removeCallbacks(retryOpenRunnable)
        if (openRefusals > MAX_OPEN_RETRIES) {
            note("要求開啟鏡片畫面：連續被拒絕 $openRefusals 次，先停手，等有新內容再試")
            openRefusals = 0
            return
        }
        // 紀錄顯示：眼鏡自己把畫面關掉之後，再怎麼要求都被拒絕，要整個重新連線才會好。
        // 所以第二次被拒絕就自動重連一次，等於幫使用者按「中斷眼鏡」再按「連接眼鏡」。
        val now = System.currentTimeMillis()
        if (openRefusals == 2 && now - lastResetAt > RESET_MIN_INTERVAL_MS) {
            val ctx = appContext
            val token = Prefs.token
            if (ctx != null && token.isNotBlank()) {
                lastResetAt = now
                note("要求開啟鏡片畫面：連續被拒絕，自動重新連線")
                disconnectInternal()
                connect(ctx, token)
                return
            }
        }
        val wait = REOPEN_MIN_INTERVAL_MS + 200L + 1500L * (openRefusals - 1)
        note("要求開啟鏡片畫面：被拒絕（第 $openRefusals 次），${wait / 1000} 秒後再試")
        main.postDelayed(retryOpenRunnable, wait)
    }

    private var lastResetAt = 0L
    private const val START_GRACE_MS = 10_000L
    private val bornAt = android.os.SystemClock.elapsedRealtime()

    /** 不管眼鏡那邊記得什麼，把目前的字重新送一次（手機螢幕重開之後用）。 */
    fun resend() {
        sentStatus = null
        sentBody = null
        pushIfChanged()
    }

    // ───────── 新的畫法（試驗）：交給眼鏡上的小幫手畫 ─────────
    // 只有設定裡打開、小幫手也連上了、而且是「一問一答」排法，才走這條。其他情況全部照舊走官方畫面。
    private fun helperActive(): Boolean = Prefs.helperDraw && HelperLink.connected && chatStyle()
    private var wasHelper = false

    /** 小幫手連上或斷線、或設定改了的時候叫：重新決定走哪條路，把現在的內容再送一次。 */
    fun helperChanged() {
        sentStatus = null
        sentBody = null
        pushIfChanged()
        onStateChanged?.invoke()
    }

    // Claude 要鏡片畫的卡片（目前只有天氣）。只有小幫手畫法才畫得出來；官方畫面那條路不理它。
    private var lensCard: String? = null

    private var lensCardUntil = 0L
    private val LENS_CARD_MS: Long get() = Prefs.lensCardSecs * 1000L
    private val lensCardEnd = Runnable {
        if (lensCard != null && System.currentTimeMillis() >= lensCardUntil) {
            DiagLog.add("卡片", "卡片滿 ${Prefs.lensCardSecs} 秒，收掉")
            lensCard = null
            pushHelper2()
        }
    }

    /** 新卡片來：換成新的，重新算兩分鐘。字幕清掉了它也自己留著，滿兩分鐘才收。 */
    fun setLensCard(wxJson: String?) {
        lensCard = wxJson
        main.removeCallbacks(lensCardEnd)
        if (wxJson != null) {
            lensCardLast = wxJson
            DiagLog.add("卡片", "卡片放上鏡片，留 ${Prefs.lensCardSecs} 秒")
            lensCardUntil = System.currentTimeMillis() + LENS_CARD_MS
            main.postDelayed(lensCardEnd, LENS_CARD_MS + 200L)
        }
        pushHelper2()
    }

    // 0.58.0 整張圖上鏡片。圖在的時候字幕不畫；時間到（跟卡片同一個秒數設定）自己收掉、字幕回來。
    private val lensImageEnd = Runnable {
        if (HelperLink.imageLive()) return@Runnable
        DiagLog.add("鏡片圖", "圖滿 ${Prefs.lensCardSecs} 秒，收掉，字幕回來")
        HelperLink.endImage()
        pushHelper2()
    }

    fun showLensImage(name: String, bytes: ByteArray) {
        if (!helperActive()) { DiagLog.add("鏡片圖", "「$name」抓到了，但現在不是小幫手在畫鏡片，畫不了整張圖"); return }
        if (parked || callWho != null) { DiagLog.add("鏡片圖", "「$name」抓到了，但現在鏡片交還給 Rokid（退下或來電中），不畫"); return }
        val ms = LENS_CARD_MS
        main.removeCallbacks(lensImageEnd)
        if (HelperLink.showImage(bytes, ms)) {
            DiagLog.add("鏡片圖", "「$name」送給小幫手（${bytes.size / 1000} KB），留 ${Prefs.lensCardSecs} 秒")
            main.postDelayed(lensImageEnd, ms + 300L)
        } else {
            DiagLog.add("鏡片圖", "「$name」抓到了，但小幫手沒連上，送不過去")
        }
    }

    /** 手機自己的電量（0.59.0：畫在鏡片最右邊）。讀不到就回空字串，小幫手就不畫。 */
    private fun phoneBatt(): String = try {
        val bm = appContext?.getSystemService(Context.BATTERY_SERVICE) as? android.os.BatteryManager
        val n = bm?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        if (n in 0..100) n.toString() else ""
    } catch (_: Throwable) { "" }

    /** 0.63.0：手機是不是插著電在充（鏡片上手機圖示裡面換成閃電）。插著線就算，充滿了也算。 */
    fun phoneCharging(): Boolean = try {
        val i = appContext?.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
        (i?.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
    } catch (_: Throwable) { false }

    /** 0.99.41（JJ 12-28 16:05「現在是通話的模式，你卻顯示麥克風斜線」）：鏡片下面那排畫了什麼，有變就記一行，之後他說哪裡不對，直接查得到。 */
    private var iconsNoted = ""
    private fun noteIcons(what: String) { if (what != iconsNoted) { iconsNoted = what; DiagLog.add("鏡片圖示", what) } }

    private fun pushHelper2() { if (helperActive()) pushHelper() else pushIfChanged() }

    private fun pushHelper() {
        val empty = bodyText.isEmpty() && userText.isEmpty() && cardText.isEmpty() && clockPart().isEmpty() && stepPart().isBlank()
        // 退下了、來電中（讓眼鏡自己的來電畫面出來）、測試畫面：把小幫手的畫面收起來，鏡片還給 Rokid。
        if (parked || callWho != null || layoutOverride != null || GlassCamera.on) {
            noteIcons("鏡片還給 Rokid，我們什麼都不畫")
            HelperLink.hide()
            return
        }
        // 傳訊息的提示：在的時候蓋過字幕，收掉字幕就回來
        notice?.let { n ->
            HelperLink.show(
                JSONObject().put("head", n.head).put("user", "").put("body", n.body).put("card", "").put("step", n.step).put("clock", noticeClock())
                    .put("batt", lastBattNum).put("idle", false).put("rest", false)
                    .put("mic", micOn && inVoiceCall()).put("mm", micOff && !micOn && inVoiceCall()).put("pk", if (pocketOn) 1 else 0)
                    .put("pbatt", phoneBatt()).put("pcharging", phoneCharging()).put("charging", lastBattCharging)
                    .put("temple", templeOn && stepLineLayout()).put("size", Prefs.mirrorTextSize).put("keepOn", true).toString(), false)
            return
        }
        // 鏡片該是空的時候（字幕自動清掉、不在口袋模式…）：跟原本的畫法一樣，留一張全黑的畫面，不露出 Rokid 的桌面。
        // 0.52.0／0.52.1 是把畫面整個收起來，結果使用者一直以為「跳回 Rokid、回不來了」。
        // 全黑的時候不硬撐著不讓鏡片睡（keepOn=false），有字要看才撐著。
        val cardLive = lensCard != null && System.currentTimeMillis() < lensCardUntil
        val bs = battState()
        // 0.61.0 狀態那一排（JJ 12-24 手繪、在鏡片上看著定的）：
        // 字幕清掉之後不再整片全黑，右下角留一排很淡的圖示（亮度 3/8），鏡片也撐著不熄——
        // 「右下有一排＝我們的字幕模式；整片都沒有＝在 Rokid 那邊」，不用自己記現在是哪個模式。
        // 只有在口袋模式、或語音通話進行中才留；兩個都不是（平常沒在用）就照舊全黑、讓鏡片自己熄，不然眼鏡會整天亮著。
        // 0.69.5：不在口袋模式只放一句照片提示時，下面那排也照這個暗的畫，樣子不變。
        val idleRow = (empty || promptOnly) && !cardLive && (pocketOn || inVoiceCall())
        // 0.80.0（JJ 12-26 18:52 要的，18:56 看圖同意）：不在口袋模式、也沒開語音，右下角只留眼鏡電量，一樣暗、同一個位置。
        // 要看得到鏡片就得亮著，可是眼鏡自己要熄（例如拿下來）的時候不去叫醒它，見小幫手的 rest。
        val restRow = empty && !cardLive && !idleRow && Prefs.mirrorTranscript && lastBattNum.isNotEmpty() && HelperLink.canRest()
        noteIcons("麥克風＝" + (if (micOn && inVoiceCall()) "開著" else if (micOff && inVoiceCall()) "斜線" else "不畫") +
            "，口袋＝" + (if ((empty || promptOnly) && !cardLive && !idleRow) "不畫" else if (pocketOn) "在口袋模式" else "斜線（不在口袋模式）") +
            (if (restRow) "，只留眼鏡電量跟時間" else if (idleRow) "，沒有字，只留下面那排" else ""))
        val dim = idleRow || restRow
        HelperLink.show(
            JSONObject()
                .put("user", userText)
                .put("body", bodyText)
                .put("card", cardText)
                .put("step", stepPart().trim())
                .put("clock", clockPart())
                // 0.61.1：字幕清掉時 MirrorService 會把眼鏡電量設成空的，所以那一排要用「最後一次知道的」電量。
                .put("batt", if (dim) lastBattNum else if (bs.isEmpty()) "" else battNum)
                .put("idle", idleRow)
                .put("rest", restRow)
                .put("mic", micOn && inVoiceCall())
                // 0.87.0（JJ 12-27 13:11 看圖說好看）：靜音＝空心的麥克風加一條斜線。舊的小幫手不認得這一格，就照舊不畫
                .put("mm", micOff && !micOn && inVoiceCall())
                // 0.80.0：整片該是空的時候，口袋圖示也不送。以前漏了這一格，語音一關就剩一個亮亮的口袋（12-26 18:53 抓鏡片看到的）
                .put("pk", if ((empty || promptOnly) && !cardLive && !idleRow) -1 else if (pocketOn) 1 else 0)
                // 0.60.1：鏡片該全黑的時候（字幕清掉、不在口袋模式）手機電量也不畫，跟眼鏡電量同進同出。
                // 0.59.0 是一律送，結果全黑的畫面右下角還留著小手機跟數字。
                .put("pbatt", if (dim) phoneBatt() else if (!stepLineLayout() || clockPart().isEmpty()) "" else phoneBatt())
                .put("pcharging", phoneCharging())
                .put("charging", if (dim) lastBattCharging else battCharging)
                .put("temple", if (idleRow) (templeOn && stepLineLayout()) else templeShown())
                .put("size", Prefs.mirrorTextSize)
                .put("keepOn", !empty || cardLive || dim)
                .apply { if (cardLive) try { put("wx", JSONObject(lensCard!!)) } catch (_: Throwable) {} }
                .toString(),
            empty && !cardLive && !idleRow
        )
    }

    /**
     * 0.91.0：傳 Messenger 的時候，鏡片上從頭到尾看得到做到哪裡（12-27 JJ 看圖說「先把鏡片的顯示弄上去」「過程中開始提示一下比較好」）。
     * head＝暗字「Messenger　傳給 誰」，body＝亮字內容，step＝暗字，現在在做什麼、要他說什麼。null＝收掉。
     */
    class Notice(val head: String, val body: String, val step: String)
    @Volatile private var notice: Notice? = null
    private val noticeEnd = Runnable { showNotice(null) }
    fun noticeLive() = notice != null
    fun showNotice(n: Notice?, ms: Long = 0L) {
        main.post {
            main.removeCallbacks(noticeEnd)
            val was = notice != null
            notice = n
            if (n != null && ms > 0L) main.postDelayed(noticeEnd, ms)
            if ((n != null || was) && helperActive()) pushHelper()
        }
    }
    private fun noticeClock(): String {
        val c = if (Prefs.mirrorClock) java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date()) else ""
        val w = if (Prefs.mirrorWeather) Weather.current() else ""
        return if (w.isEmpty()) c else if (c.isEmpty()) w else "$c  $w"
    }

    /** 給狀態那一排用：Claude 語音畫面的麥克風是不是開著（有在聽）、手機是不是在口袋模式。MirrorService 有變就來講。 */
    @Volatile var micOn = false
        private set
    @Volatile var pocketOn = false
        private set

    /** Claude 語音開著、可是靜音中。語音沒開、或根本不知道的時候是 false（什麼都不畫）。 */
    @Volatile private var micOff = false

    fun setStatusIcons(mic: Boolean? = null, pocket: Boolean? = null, micOff: Boolean? = null) {
        var changed = false
        if (micOff != null && micOff != this.micOff) { this.micOff = micOff; changed = true }
        if (mic != null && mic != micOn) { micOn = mic; changed = true }
        if (pocket != null && pocket != pocketOn) { pocketOn = pocket; changed = true }
        if (changed) main.post { if (helperActive()) pushHelper() }
    }

    /** 0.84.0：語音開著，可是聲音模式不是通話（見 MirrorService.talking）。 */
    @Volatile private var voiceOn = false
    fun setVoice(on: Boolean) { if (on != voiceOn) { voiceOn = on; main.post { if (helperActive()) pushHelper() } } }

    /** 語音通話是不是進行中（聲音模式是通話）。 */
    private fun inVoiceCall(): Boolean = try {
        val am = appContext?.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
        voiceOn || (am != null && am.mode == android.media.AudioManager.MODE_IN_COMMUNICATION)
    } catch (_: Throwable) { false }

    /** 聲音模式變了（通話開始／結束）：狀態那一排要不要留跟著重算。 */
    fun onAudioModeChanged() { main.post { if (helperActive()) pushHelper() } }

    private fun pushIfChanged() {
        val h = helperActive()
        if (h != wasHelper) {
            wasHelper = h
            if (h) {
                // 換成小幫手畫：先把官方那一層關掉（它開著會蓋住小幫手畫的）
                note("改由小幫手畫字幕：關掉官方畫面")
                try { if (viewReady) service?.closeCustomView() } catch (_: Throwable) {}
                viewReady = false
                main.removeCallbacks(retryOpenRunnable)
            } else {
                // 換回官方畫面：請小幫手收起來，下面照舊的流程會自己把官方畫面開回來
                note("換回官方畫面畫字幕")
                HelperLink.hide()
                lastOpenAt = 0L
                holdOpenUntil = 0L
            }
            sentStatus = null
            sentBody = null
        }
        if (h) {
            pushHelper()
            return
        }
        val svc = service ?: return
        if (!linkReady) return
        if (!viewReady) {
            ensureViewOpen()
            return
        }
        // 圖形測試畫面開著的時候，不要用字幕去更新它（它沒有字幕那兩個元件）
        if (layoutOverride != null) return
        // 來電畫面開著的時候，字幕那幾個元件不在畫面上，不要去更新它們
        if (callWho != null && chatStyle()) return
        val updates = JSONArray()
        if (statusText != sentStatus) {
            if (stepLineLayout()) {
                updates.put(updateItem(ID_STEP, stepPart()))
                updates.put(updateItem(ID_STATUS, clockPart()))
            } else {
                updates.put(updateItem(ID_STATUS, statusText))
            }
        }
        if (bodyText != sentBody) {
            updates.put(updateItem(ID_BODY, bodyText))
        }
        if (chatStyle() && (sentStatus == null || userText != sentUser)) {
            updates.put(updateItem(ID_USER, userText))
        }
        if (chatStyle() && (sentStatus == null || cardText != sentCard)) {
            updates.put(updateItem(ID_CARD, cardText))
        }
        // 電池小圖，照手機狀態列的樣子：外框是一個綠底的小盒子，裡面一格黑底寫電量數字，右邊一個小凸點。
        // 充電中的閃電放在凸點右邊（在文字那一段裡）。
        // 鏡片清空或不知道電量時，把外框改成黑色（等於看不見）。
        val batt = battState()
        if (stepLineLayout() && (sentStatus == null || batt != sentBatt)) {
            val color = if (batt.isEmpty()) BLACK else GREEN
            for (id in BATT_BARS) updates.put(updateProps(id, JSONObject().put("backgroundColor", color)))
            updates.put(updateProps(ID_BATT_NUB, JSONObject().put("backgroundColor", color)))
            for (r in 0 until BATT_ROWS) for (c in 0 until BATT_COLS) {
                updates.put(updateProps(cellId(r, c), JSONObject().put("backgroundColor", if (cellOn(batt, r, c)) GREEN else BLACK)))
            }
            if (chatStyle()) updates.put(updateItem(ID_BATT_NUM, if (batt.isEmpty()) "" else battNum))
        }
        val tShown = templeShown()
        if (stepLineLayout() && (sentStatus == null || tShown != sentTemple)) {
            for (i in 0 until wifiCount) updates.put(updateProps("wf_$i", JSONObject().put("backgroundColor", if (tShown) GREEN else BLACK)))
        }
        if (updates.length() == 0) return
        try {
            val ok = svc.updateCustomView(updates.toString())
            if (ok) {
                sentTemple = tShown
                sentStatus = statusText
                sentBody = bodyText
                sentBatt = batt
                sentUser = userText
                sentCard = cardText
                lastPushAt = System.currentTimeMillis()
            } else {
                DiagLog.add("眼鏡", "眼鏡不收畫面更新，標記為需要重開")
                // 眼鏡不收更新，多半是畫面已經不在了：下次重開
                viewReady = false
                sentStatus = null
                sentBody = null
            }
        } catch (t: Throwable) {
            Log.e(TAG, "updateCustomView failed", t)
            DiagLog.error("眼鏡", "更新鏡片畫面失敗", t)
        }
    }

    private fun updateProps(id: String, props: JSONObject): JSONObject =
        JSONObject().put("action", "update").put("id", id).put("props", props)

    // ───────── 鏡腿連線記號 ─────────
    // 19 格寬、16 格高的點陣（# 是亮的）。使用者看過實際比例的圖才定的，要改先畫給他看。
    private val WIFI = listOf(
        "......#######......",
        "...#############...",
        ".####.........####.",
        "###.............###",
        "........###........",
        ".....#########.....",
        "...####.....####...",
        "...##.........##...",
        "...................",
        ".......#####.......",
        "......###.###......",
        "...................",
        "...................",
        ".........#.........",
        "........###........",
        "........###........"
    )
    private var wifiCount = 0

    /**
     * 鏡片上的寬度只能用 dp 給，而且小數會被捨去：1dp 畫 1 格、2dp 畫 3 格、3dp 畫 4 格…
     * 所以要剛好 n 格寬，查這張表；表上沒有的（2、5、8…）就用「少一格的」再補一個 1 格的。
     */
    private fun dpForPx(n: Int): List<String> {
        val exact = mapOf(1 to 1, 3 to 2, 4 to 3, 6 to 4, 7 to 5, 9 to 6, 10 to 7, 12 to 8, 13 to 9, 15 to 10, 16 to 11, 18 to 12, 19 to 13)
        exact[n]?.let { return listOf("${it}dp") }
        val rest = exact[n - 1] ?: return List(n) { "1dp" }
        return listOf("${rest}dp", "1dp")
    }

    private var templeOn = false
    private var sentTemple = false

    /** 鏡腿現在聽不聽得到（GlassTalk 已經連進眼鏡、正在聽觸控板）。 */
    fun setTemple(on: Boolean) {
        if (on == templeOn) return
        templeOn = on
        pushIfChanged()
    }

    /** 跟電池一樣：鏡片清空的時候不畫。 */
    private fun templeShown(): Boolean = templeOn && stepLineLayout() && clockPart().isNotEmpty()

    // ───────── 電池小圖 ─────────
    private var battNum = ""
    private var lastBattNum = ""
    /** 最後一次知道的眼鏡電量；不知道就 null。 */
    fun battLevel(): Int? = lastBattNum.filter { it.isDigit() }.toIntOrNull()
    private var lastBattCharging = false
    private var battCharging = false
    private var sentBatt = ""

    /** ""＝不畫（不知道電量，或鏡片現在是清空的）；其他是「c77」（充電中）或「n77」（沒在充電）。 */
    private fun battState(): String =
        if (battNum.isEmpty() || !stepLineLayout() || clockPart().isEmpty()) "" else (if (battCharging) "c" else "n") + battNum

    /** 沒充電時要亮幾列：0–5，每 20% 一列，有電就至少亮一列。 */
    private fun battRows(state: String): Int {
        val n = state.filter { it.isDigit() }.toIntOrNull() ?: return 0
        return when {
            n >= 80 -> 5
            n >= 60 -> 4
            n >= 40 -> 3
            n >= 20 -> 2
            n >= 5 -> 1
            else -> 0
        }
    }

    /** 第 r 列（0 是最上面）第 c 欄的小格子要不要亮。 */
    private fun cellOn(state: String, r: Int, c: Int): Boolean = when {
        state.isEmpty() -> false
        state.startsWith("c") -> BOLT[r][c] == '1'
        else -> r >= BATT_ROWS - battRows(state)
    }

    /** 這個排法下電池是用畫的（直立的小電池，照 Rokid 自己的樣子），文字那邊放數字就好，不用電池符號。 */
    fun drawsBattery(): Boolean = stepLineLayout()

    /** num 是電量數字（退回藍牙時前面有問號）；空字串代表不知道電量。 */
    fun setBattery(num: String, charging: Boolean) {
        if (num.isNotEmpty()) { lastBattNum = num; lastBattCharging = charging }
        if (num == battNum && charging == battCharging) return
        battNum = num
        battCharging = charging
        pushIfChanged()
    }

    /** 現在的眼鏡電量（不管鏡片上有沒有字幕都會更新）。給字幕清掉後那一排用。 */
    fun setLiveBattery(num: String, charging: Boolean) {
        if (num.isEmpty() || (num == lastBattNum && charging == lastBattCharging)) return
        lastBattNum = num
        lastBattCharging = charging
        main.post { if (helperActive()) pushHelper() }
    }

    private fun updateItem(id: String, text: String): JSONObject {
        return JSONObject()
            .put("action", "update")
            .put("id", id)
            .put("props", JSONObject().put("text", text))
    }

    // ───────────── 圖形測試：看鏡片畫不畫得出並排的欄位、長條和符號 ─────────────

    private var layoutOverride: String? = null
    private val endTestRunnable = Runnable {
        layoutOverride = null
        note("圖形測試結束，換回字幕畫面")
        reopenView()
    }

    /** 在鏡片上畫一張範例圖卡 40 秒，之後自動換回字幕。回傳 false 代表眼鏡還沒連上。 */
    fun showTestCard(): Boolean {
        if (service == null || !linkReady) return false
        layoutOverride = buildTestCardJson()
        note("圖形測試：送出範例圖卡")
        reopenView()
        main.removeCallbacks(endTestRunnable)
        main.postDelayed(endTestRunnable, 40_000L)
        return true
    }

    private fun textNode(text: String, size: Int, width: String = "wrap_content"): JSONObject =
        JSONObject().put("type", "TextView").put(
            "props", JSONObject()
                .put("layout_width", width)
                .put("layout_height", "wrap_content")
                .put("text", text)
                .put("textColor", "#FF00FF00")
                .put("textSize", "${size}sp")
                .put("gravity", "center")
        )

    private fun buildTestCardJson(): String {
        val days = arrayOf("一", "二", "三", "四", "五", "六", "日")
        val highs = intArrayOf(16, 21, 24, 23, 19, 12, 14)
        val marks = arrayOf("☂", "☁", "☀", "☁", "☂", "☂", "☁")
        val columns = JSONArray()
        for (i in days.indices) {
            val bar = JSONObject().put("type", "TextView").put(
                "props", JSONObject()
                    .put("layout_width", "16dp")
                    .put("layout_height", "${(highs[i] - 8) * 4}dp")
                    .put("text", "")
                    .put("backgroundColor", "#FF00FF00")
            )
            val column = JSONObject().put("type", "LinearLayout").put(
                "props", JSONObject()
                    .put("layout_width", "40dp")
                    .put("layout_height", "wrap_content")
                    .put("orientation", "vertical")
                    .put("gravity", "center_horizontal")
            ).put(
                "children", JSONArray()
                    .put(textNode(marks[i], 14))
                    .put(textNode(highs[i].toString(), 13))
                    .put(bar)
                    .put(textNode(days[i], 13))
            )
            columns.put(column)
        }
        val chart = JSONObject().put("type", "LinearLayout").put(
            "props", JSONObject()
                .put("layout_width", "match_parent")
                .put("layout_height", "wrap_content")
                .put("orientation", "horizontal")
                .put("gravity", "bottom")
        ).put("children", columns)
        val root = JSONObject().put("type", "LinearLayout").put(
            "props", JSONObject()
                .put("id", "root")
                .put("layout_width", "match_parent")
                .put("layout_height", "match_parent")
                .put("orientation", "vertical")
                .put("gravity", "bottom")
                .put("backgroundColor", "#FF000000")
                .put("paddingLeft", "12dp")
                .put("paddingRight", "12dp")
                .put("paddingTop", "8dp")
                .put("paddingBottom", "12dp")
        ).put(
            "children", JSONArray()
                .put(textNode("圖形測試：基隆一週高溫", 14, "match_parent"))
                .put(chart)
                .put(textNode("符號 ☀☁☂❄ ↑↓ ▁▃▅▇ ●○", 13, "match_parent"))
                .put(textNode("卡片候選 1✉ 2📄 3❏ 4☰ 5✎ 6▤ 7📝", 15, "match_parent"))
                // 現成符號測試：看眼鏡的字型裡有沒有無線、訊號、電池這幾個符號（沒有的會變成方框或空白）
                .put(textNode("無線候選 1\uD83D\uDEDC 2\uD83D\uDCF6 3\uD83D\uDCE1 4\u2301 5\u25E0", 15, "match_parent"))
                .put(textNode("電池候選 6\uD83D\uDD0B 7\uD83E\uDEAB 8\u26A1 9\uD83D\uDD0C", 15, "match_parent"))
        )
        return root.toString()
    }

    /** 鏡片畫面：上面一行小字狀態，下面是字幕。鏡片是單色綠光，黑色等於透明。 */
    /** 字幕底下固定兩行小字的排法：上面一行靠左是「Claude 正在做什麼」，下面一行靠右是電量、天氣、時間。 */
    private fun stepLineLayout(): Boolean = mirrorLayout && (Prefs.mirrorClockPinned || Prefs.mirrorChatStyle)

    // 這個排法下，狀態文字是「正在做什麼\n電量 天氣 時間」兩行，送到鏡片時拆給兩個元件
    private fun stepPart(): String = (if (statusText.contains('\n')) statusText.substringBefore('\n') else "").ifEmpty { " " }
    private fun clockPart(): String = if (statusText.contains('\n')) statusText.substringAfter('\n') else statusText

    private fun buildLayoutJson(): String {
        val status = JSONObject()
            .put("type", "TextView")
            .put(
                "props", JSONObject()
                    .put("id", ID_STATUS)
                    .put("layout_width", "match_parent")
                    .put("layout_height", "wrap_content")
                    .put("text", statusText)
                    .put("textColor", "#FF00FF00")
                    .put("textSize", "14sp")
                    .put("gravity", "start")
                    .put("marginBottom", "6dp")
            )
        val body = JSONObject()
            .put("type", "TextView")
            .put(
                "props", JSONObject()
                    .put("id", ID_BODY)
                    .put("layout_width", "match_parent")
                    .put("layout_height", "wrap_content")
                    .put("text", bodyText)
                    .put("textColor", "#FF00FF00")
                    .put("textSize", "${if (mirrorLayout) Prefs.mirrorTextSize else Prefs.lensTextSize}sp")
                    .put("gravity", "start")
            )
        val root = JSONObject()
            .put("type", "LinearLayout")
            .put(
                "props", JSONObject()
                    .put("id", "root")
                    .put("layout_width", "match_parent")
                    .put("layout_height", "match_parent")
                    .put("orientation", "vertical")
                    .put("gravity", "bottom")
                    .put("backgroundColor", "#FF000000")
                    // 官方文件：LinearLayout 的左右內距在 JSON 裡的鍵名是 paddingLeft / paddingRight
                    .put("paddingLeft", "12dp")
                    .put("paddingRight", "12dp")
                    .put("paddingTop", "8dp")
                    .put("paddingBottom", "12dp")
            )
            .put("children", JSONArray().put(status).put(body))
        if (stepLineLayout()) {
            // 整塊貼著鏡片底。由上到下：字幕（往上長）、「Claude 正在做什麼」靠左、電量天氣時間靠右。
            // 下面兩行位置固定；「正在做什麼」沒事時是一行空白，不拿掉，字幕才不會跟著跳。
            // 右上角試過（build-51/53），離貼底的字幕太遠，所以放底下。
            status.getJSONObject("props").put("gravity", "end").put("marginBottom", "0dp").put("text", clockPart())
            val step = JSONObject()
                .put("type", "TextView")
                .put(
                    "props", JSONObject()
                        .put("id", ID_STEP)
                        .put("layout_width", "match_parent")
                        .put("layout_height", "wrap_content")
                        .put("text", stepPart())
                        .put("textColor", "#FF00FF00")
                        .put("textSize", "14sp")
                        .put("gravity", "start")
                        .put("marginTop", "4dp")
                )
            // 最底下那行：靠右一排，由左到右是電池小圖、（充電閃電）電量數字＋天氣＋時間。
            // 電池照 Rokid 眼鏡自己主畫面右下角那顆畫：直立的小電池，上面一個小凸點，
            // 裡面由下往上亮幾格代表電量，數字寫在電池右邊。
            // 尺寸是照鏡片截圖量的（鏡片 1dp＝1.5 像素）：旁邊數字的頂端在這一行往下 7 像素、高 16 像素，
            // 所以電池從 5dp 開始，凸點 1dp＋本體 9dp，總高 10dp，跟數字差不多高。
            // 充電的時候裡面不填滿，改成一個小閃電（Rokid 自己也是這樣）。
            val bs = battState()
            val bcolor = if (bs.isEmpty()) BLACK else GREEN
            status.getJSONObject("props").put("layout_width", "wrap_content").put("gravity", "start")
            fun bar(id: String?, w: String, hgt: String, color: String) = JSONObject().put("type", "TextView").put(
                "props", JSONObject().apply {
                    if (id != null) put("id", id)
                    put("layout_width", w)
                    put("layout_height", hgt)
                    put("text", "")
                    put("backgroundColor", color)
                }
            )
            fun box(orientation: String, vararg kids: JSONObject) = JSONObject().put("type", "LinearLayout").put(
                "props", JSONObject()
                    .put("layout_width", "wrap_content")
                    .put("layout_height", "wrap_content")
                    .put("orientation", orientation)
                    .put("gravity", "center")
            ).put("children", JSONArray().apply { kids.forEach { put(it) } })
            // 本體中間那一欄（寬 5dp）：上邊、空一格、5 列小格子（每列 3 格、各 1dp 見方、置中）、空一格、下邊
            val midKids = ArrayList<JSONObject>()
            midKids.add(bar("batt_t", "5dp", "1dp", bcolor))
            midKids.add(bar(null, "5dp", "1dp", BLACK))
            for (r in 0 until BATT_ROWS) {
                // 鏡片上 1dp 實際只畫 1 格、2dp 畫 3 格（截圖量到的，小數會被捨去）。
                // 兩側的邊是 13 格高，所以中間這一欄也要剛好 13 格：上邊 1、空 1、五列 1+3+1+3+1、空 1、下邊 1。
                // 之前五列各 1 格，中間只有 9 格高，上下兩條邊就縮在裡面、框沒有合起來。
                val rowH = if (r % 2 == 0) "2dp" else "1dp"   // 五列 3+1+3+1+3＝11 格，加上下邊和空格共 15 格，連凸點 16 格，跟旁邊的數字一樣高
                midKids.add(box("horizontal", *Array(BATT_COLS) { c -> bar(cellId(r, c), "1dp", rowH, if (cellOn(bs, r, c)) GREEN else BLACK) }))
            }
            midKids.add(bar(null, "5dp", "1dp", BLACK))
            midKids.add(bar("batt_b", "5dp", "1dp", bcolor))
            val mid = box("vertical", *midKids.toTypedArray())
            val bodyRow = box("horizontal", bar("batt_l", "1dp", "10dp", bcolor), mid, bar("batt_r", "1dp", "10dp", bcolor))
            val icon = box("vertical", bar(ID_BATT_NUB, "3dp", "1dp", bcolor), bodyRow)
            icon.getJSONObject("props").put("id", ID_BATT_BOX).put("marginTop", "5dp")
            // 鏡腿連線記號：電池左邊一個扇形的 WiFi 樣子（一個點加三道弧），高度跟電池一樣（16 格）。
            // 鏡片只會畫方塊，所以照 WIFI 那張點陣一列一列拼：每一列是「空的一段、亮的一段、空的一段…」。
            // 連上了亮的那些是綠色，沒連上全部黑色（等於看不見）。
            val tcolor = if (templeShown()) GREEN else BLACK
            var wn = 0
            val wifiRows = ArrayList<JSONObject>()
            for (line in WIFI) {
                val kids = ArrayList<JSONObject>()
                var i = 0
                while (i < line.length) {
                    var j = i
                    while (j < line.length && line[j] == line[i]) j++
                    val lit = line[i] == '#'
                    for (w in dpForPx(j - i)) kids.add(bar(if (lit) "wf_${wn++}" else null, w, "1dp", if (lit) tcolor else BLACK))
                    i = j
                }
                wifiRows.add(box("horizontal", *kids.toTypedArray()))
            }
            wifiCount = wn
            val wifi = box("vertical", *wifiRows.toTypedArray())
            wifi.getJSONObject("props").put("marginTop", "5dp")   // 跟電池同一個高度起頭
            fun withTemple(vararg rest: JSONObject): JSONArray = JSONArray().apply {
                put(wifi); put(bar(null, "4dp", "1dp", BLACK))
                rest.forEach { put(it) }
            }
            sentTemple = templeShown()
            val row = JSONObject().put("type", "LinearLayout").put(
                "props", JSONObject()
                    .put("layout_width", "match_parent")
                    .put("layout_height", "wrap_content")
                    .put("orientation", "horizontal")
                    .put("gravity", "end")
            ).put("children", withTemple(icon, bar(null, "2dp", "1dp", BLACK), status))  // 電池和數字中間留一點縫
            sentBatt = bs
            if (chatStyle()) {
                // 「一問一答」的排法，照 Hi Rokid 回答時的樣子（從鏡片錄影看到的）：
                //   右上：使用者剛講的那句，暗色小字
                //   中間：Claude 的回答，靠左、亮色
                //   下面：正在做什麼（暗色小字）
                //   最底：左邊是時間、天氣；右邊是電池小圖和電量數字
                val userView = JSONObject().put("type", "TextView").put(
                    "props", JSONObject()
                        .put("id", ID_USER)
                        .put("layout_width", "wrap_content")
                        .put("layout_height", "wrap_content")
                        .put("text", userText)
                        .put("textColor", DIM)
                        .put("textSize", "12sp")
                        // 這一塊整個靠右放，但裡面的字從左邊開始排：第二行才會從左往右長，不會掛在右邊跳
                        .put("gravity", "start")
                )
                val userRow = JSONObject().put("type", "LinearLayout").put(
                    "props", JSONObject()
                        .put("layout_width", "match_parent")
                        .put("layout_height", "wrap_content")
                        .put("orientation", "horizontal")
                        .put("gravity", "end")
                        .put("paddingLeft", "60dp")   // 使用者的話最多佔右邊這一段，不要頂到最左邊
                        .put("marginBottom", "6dp")
                ).put("children", JSONArray().put(userView))
                step.getJSONObject("props").put("textColor", DIM).put("textSize", "12sp")
                val numView = JSONObject().put("type", "TextView").put(
                    "props", JSONObject()
                        .put("id", ID_BATT_NUM)
                        .put("layout_width", "wrap_content")
                        .put("layout_height", "wrap_content")
                        .put("text", if (bs.isEmpty()) "" else battNum)
                        .put("textColor", GREEN)
                        .put("textSize", "14sp")
                )
                // 右邊那一組佔掉左邊文字以外剩下的寬度，裡面的東西靠右
                val rightGroup = JSONObject().put("type", "LinearLayout").put(
                    "props", JSONObject()
                        .put("layout_width", "match_parent")
                        .put("layout_height", "wrap_content")
                        .put("orientation", "horizontal")
                        .put("gravity", "end")
                ).put("children", withTemple(icon, bar(null, "2dp", "1dp", BLACK), numView))
                val bottomRow = JSONObject().put("type", "LinearLayout").put(
                    "props", JSONObject()
                        .put("layout_width", "match_parent")
                        .put("layout_height", "wrap_content")
                        .put("orientation", "horizontal")
                ).put("children", JSONArray().put(status).put(rightGroup))
                sentUser = userText
                // 卡片名稱：回答下面一行更小的暗色字（10sp，實際約 15 個點高），不跟回答混在一起
                val cardView = JSONObject().put("type", "TextView").put(
                    "props", JSONObject()
                        .put("id", ID_CARD)
                        .put("layout_width", "match_parent")
                        .put("layout_height", "wrap_content")
                        .put("text", cardText)
                        .put("textColor", DIM)
                        .put("textSize", "10sp")
                        .put("gravity", "start")
                )
                sentCard = cardText
                val who = callWho
                if (who != null) {
                    // 來電畫面（照給使用者看過的圖）：上面「來電」跟回答一樣大，中間誰打來的用大字，下面暗色小字寫怎麼接
                    fun line(text: String, size: String, color: String, bottom: String) = JSONObject().put("type", "TextView").put(
                        "props", JSONObject()
                            .put("layout_width", "match_parent")
                            .put("layout_height", "wrap_content")
                            .put("text", text)
                            .put("textColor", color)
                            .put("textSize", size)
                            .put("gravity", "start")
                            .put("marginBottom", bottom)
                    )
                    val bodySize = "${Prefs.mirrorTextSize}sp"
                    root.put(
                        "children", JSONArray()
                            .put(line("☎ 來電", bodySize, GREEN, "0dp"))
                            .put(line(who, "20sp", GREEN, "4dp"))
                            .put(line("鏡腿點一下接聽，點兩下拒接", "12sp", DIM, "20dp"))
                            .put(bottomRow)
                    )
                    return root.toString()
                }
                root.put("children", JSONArray().put(userRow).put(body).put(cardView).put(step).put(bottomRow))
                return root.toString()
            }
            root.put("children", JSONArray().put(body).put(step).put(row))
        }
        return root.toString()
    }
}
