package com.jj.glasstalk

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.rokid.cxr.link.CXRLink
import com.rokid.cxr.link.callbacks.ICXRLinkCbk
import com.rokid.cxr.link.callbacks.ICustomViewCbk
import com.rokid.cxr.link.utils.CxrDefs
import com.rokid.cxr.link.utils.GlassInfo
import com.rokid.sprite.aiapp.externalapp.auth.AuthResult
import com.rokid.sprite.aiapp.externalapp.auth.AuthorizationHelper
import com.rokid.sprite.aiapp.externalapp.auth.GlassPermission
import org.json.JSONArray
import org.json.JSONObject

/**
 * 眼鏡這一端的所有事情：向 Hi Rokid 取得授權、建立連線、在鏡片上開一個文字畫面並更新它。
 *
 * 流程（依 Rokid CXR-L SDK 1.0.4 文件）：
 *   授權拿 token → CXRLink(CUSTOMVIEW).connect(token)
 *   → onCXRLConnected(true) 且 onGlassBtConnected(true) → customViewOpen(JSON)
 *   → onCustomViewOpened → 之後用 customViewUpdate 換文字
 *
 * 所有對外的方法都請在主執行緒呼叫。
 */
object GlassesLink {

    private const val TAG = "GlassesLink"
    const val AUTH_REQUEST_CODE = 1001

    private const val ID_STATUS = "tv_status"
    private const val ID_BODY = "tv_body"
    private const val CONNECT_TIMEOUT_MS = 20_000L
    private const val REOPEN_MIN_INTERVAL_MS = 3_000L

    private val main = Handler(Looper.getMainLooper())

    @Volatile
    var cxrlConnected = false
        private set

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

    private var statusText = "GlassTalk"
    private var bodyText = "已連線，可以開始對話"
    private var sentStatus: String? = null
    private var sentBody: String? = null
    private var lastOpenAt = 0L

    val linkReady: Boolean
        get() = cxrlConnected && btConnected

    // ───────────────────────── 授權 ─────────────────────────

    sealed class AuthOutcome {
        data class Success(val token: String) : AuthOutcome()
        data class Failed(val message: String) : AuthOutcome()
        data object Cancelled : AuthOutcome()
    }

    /** 手機上有沒有裝 Hi Rokid（海外）或 Rokid AI App（中國大陸）。 */
    fun isOfficialAppInstalled(activity: Activity): Boolean {
        return try {
            AuthorizationHelper.isRequiredRokidAppInstalled(activity) ||
                AuthorizationHelper.isRequiredHiRokidInstalled(activity)
        } catch (t: Throwable) {
            Log.e(TAG, "check official app failed", t)
            false
        }
    }

    /**
     * 開啟 Hi Rokid 的授權畫面。
     * 如果以前授權過，SDK 可能直接回傳結果，這時會立刻呼叫 onResult 並回傳 true；
     * 否則回傳 false，結果會從 Activity.onActivityResult 回來，請交給 [handleAuthResult]。
     */
    fun requestAuthorization(activity: Activity, onResult: (AuthOutcome) -> Unit): Boolean {
        val pair = try {
            AuthorizationHelper.requestAuthorization(
                activity,
                emptyArray<GlassPermission>(),
                AUTH_REQUEST_CODE
            )
        } catch (t: Throwable) {
            Log.e(TAG, "requestAuthorization failed", t)
            onResult(AuthOutcome.Failed(t.message ?: "無法開啟授權畫面"))
            return true
        }
        if (pair == null) {
            // 沒有同步結果，等 onActivityResult
            return false
        }
        val resultCode = pair.first
        val data = pair.second
        if (resultCode != Activity.RESULT_CANCELED || data != null) {
            onResult(handleAuthResult(resultCode, data))
            return true
        }
        return false
    }

    fun handleAuthResult(resultCode: Int, data: Intent?): AuthOutcome {
        val result = try {
            AuthorizationHelper.parseAuthorizationResult(resultCode, data)
        } catch (t: Throwable) {
            Log.e(TAG, "parseAuthorizationResult failed", t)
            return AuthOutcome.Failed(t.message ?: "授權結果解析失敗")
        }
        return when (result) {
            is AuthResult.AuthSuccess -> {
                val token = result.token
                if (token.isBlank()) {
                    Prefs.token = ""
                    AuthOutcome.Failed("沒有拿到授權碼")
                } else {
                    Prefs.token = token
                    AuthOutcome.Success(token)
                }
            }
            is AuthResult.AuthCancel -> {
                Prefs.token = ""
                AuthOutcome.Cancelled
            }
            else -> {
                Prefs.token = ""
                AuthOutcome.Failed("授權失敗")
            }
        }
    }

    // ───────────────────────── 連線 ─────────────────────────

    private val linkCallback = object : ICXRLinkCbk {
        override fun onCXRLConnected(connected: Boolean) {
            Log.d(TAG, "onCXRLConnected: $connected")
            main.post {
                cxrlConnected = connected
                onLinkStateChanged()
            }
        }

        override fun onGlassBtConnected(connected: Boolean) {
            Log.d(TAG, "onGlassBtConnected: $connected")
            main.post {
                btConnected = connected
                onLinkStateChanged()
            }
        }

        override fun onGlassDeviceInfo(info: GlassInfo) {
            Log.d(TAG, "onGlassDeviceInfo: $info")
        }

        override fun onGlassWearingStatus(wearing: Boolean) {
            Log.d(TAG, "onGlassWearingStatus: $wearing")
        }

        override fun onGlassAiAssistStart() {
            Log.d(TAG, "onGlassAiAssistStart")
        }

        override fun onGlassAiAssistStop() {
            Log.d(TAG, "onGlassAiAssistStop")
        }

        override fun onGlassAiInterrupt(interrupt: Boolean) {
            Log.d(TAG, "onGlassAiInterrupt: $interrupt")
        }
    }

    private val viewCallback = object : ICustomViewCbk {
        override fun onCustomViewIconsSent() {
        }

        override fun onCustomViewOpened() {
            Log.d(TAG, "onCustomViewOpened")
            main.post {
                viewReady = true
                // 開啟時用的就是當下的文字
                pushIfChanged()
                onStateChanged?.invoke()
            }
        }

        override fun onCustomViewUpdated() {
        }

        override fun onCustomViewClosed() {
            Log.d(TAG, "onCustomViewClosed")
            main.post {
                viewReady = false
                sentStatus = null
                sentBody = null
                onStateChanged?.invoke()
            }
        }

        override fun onCustomViewError(code: Int, msg: String?) {
            Log.e(TAG, "onCustomViewError: $code $msg")
            main.post {
                viewReady = false
                sentStatus = null
                sentBody = null
                lastError = "鏡片畫面錯誤（$code）${msg ?: ""}"
                onStateChanged?.invoke()
            }
        }
    }

    private val timeoutRunnable = Runnable {
        if (connecting && !linkReady) {
            connecting = false
            lastError = "連線逾時。請先打開 Hi Rokid，確認眼鏡已經連上，再試一次"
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
        if (linkReady && App.sharedLink != null) {
            ensureViewOpen()
            return
        }
        disconnectInternal()
        connecting = true
        lastError = null
        try {
            val link = CXRLink(context.applicationContext)
            link.configCXRSession(CxrDefs.CXRSession(CxrDefs.CXRSessionType.CUSTOMVIEW))
            link.setCXRLinkCbk(linkCallback)
            link.setCXRCustomViewCbk(viewCallback)
            App.sharedLink = link
            val started = link.connect(token)
            Log.d(TAG, "connect started=$started")
            if (!started) {
                connecting = false
                App.sharedLink = null
                lastError = "無法連到 Hi Rokid，請先打開 Hi Rokid 再試一次"
            } else {
                main.removeCallbacks(timeoutRunnable)
                main.postDelayed(timeoutRunnable, CONNECT_TIMEOUT_MS)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "connect failed", t)
            connecting = false
            App.sharedLink = null
            lastError = "連線失敗：${t.message ?: t.javaClass.simpleName}"
        }
        onStateChanged?.invoke()
    }

    fun disconnect() {
        disconnectInternal()
        onStateChanged?.invoke()
    }

    private fun disconnectInternal() {
        main.removeCallbacks(timeoutRunnable)
        val link = App.sharedLink
        if (link != null) {
            try {
                if (viewReady) link.customViewClose()
            } catch (_: Throwable) {
            }
            try {
                link.disconnect()
            } catch (_: Throwable) {
            }
        }
        App.sharedLink = null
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
        bodyText = text
        pushIfChanged()
    }

    fun setStatusAndBody(status: String, body: String) {
        statusText = status
        bodyText = body
        pushIfChanged()
    }

    /** 字體大小改了之後呼叫，會把畫面關掉重開。 */
    fun reopenView() {
        val link = App.sharedLink ?: return
        if (!linkReady) return
        try {
            if (viewReady) link.customViewClose()
        } catch (_: Throwable) {
        }
        viewReady = false
        sentStatus = null
        sentBody = null
        lastOpenAt = 0L
        main.postDelayed({ ensureViewOpen() }, 500L)
    }

    private fun ensureViewOpen() {
        val link = App.sharedLink ?: return
        if (!linkReady || viewReady) return
        val now = System.currentTimeMillis()
        if (now - lastOpenAt < REOPEN_MIN_INTERVAL_MS) return
        lastOpenAt = now
        try {
            val json = buildLayoutJson()
            sentStatus = statusText
            sentBody = bodyText
            val ok = link.customViewOpen(json)
            Log.d(TAG, "customViewOpen ok=$ok")
            if (!ok) {
                sentStatus = null
                sentBody = null
            }
        } catch (t: Throwable) {
            Log.e(TAG, "customViewOpen failed", t)
            sentStatus = null
            sentBody = null
        }
    }

    private fun pushIfChanged() {
        val link = App.sharedLink ?: return
        if (!linkReady) return
        if (!viewReady) {
            ensureViewOpen()
            return
        }
        val updates = JSONArray()
        if (statusText != sentStatus) {
            updates.put(updateItem(ID_STATUS, statusText))
        }
        if (bodyText != sentBody) {
            updates.put(updateItem(ID_BODY, bodyText))
        }
        if (updates.length() == 0) return
        try {
            val ok = link.customViewUpdate(updates.toString())
            if (ok) {
                sentStatus = statusText
                sentBody = bodyText
            }
        } catch (t: Throwable) {
            Log.e(TAG, "customViewUpdate failed", t)
        }
    }

    private fun updateItem(id: String, text: String): JSONObject {
        return JSONObject()
            .put("action", "update")
            .put("id", id)
            .put("props", JSONObject().put("text", text))
    }

    /** 鏡片畫面：上面一行小字狀態，下面是字幕。鏡片是單色綠光，黑色等於透明。 */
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
                    .put("textSize", "${Prefs.lensTextSize}sp")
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
        return root.toString()
    }
}
