package com.jj.glasshelper

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 叫眼鏡「用你自己的錄影功能錄鏡片畫面」。
 *
 * 眼鏡系統裡本來就有一個錄影服務（com.rokid.os.sprite.record 的 RecordingService），對外開放。
 * 這裡只是連上它、請它錄幾秒、錄完就走；錄影本身是眼鏡自己做的，檔案也是它自己存的。
 * 由手機上的 Rokid 探測用無線偵錯啟動：
 *   am start-foreground-service -n com.jj.glasshelper/.RecService --ei ms 15000 --es out /sdcard/Movies/ScreenRecord/gt-lens.mp4
 * 過程寫在 /sdcard/Android/data/com.jj.glasshelper/files/rec.log，探測回來會讀。
 */
class RecService : Service() {

    private val desc = "com.rokid.os.sprite.record.service.IRecorderService"
    private val cbDesc = "com.rokid.os.sprite.record.service.IRecordingCallback"
    private val main = Handler(Looper.getMainLooper())
    private var conn: ServiceConnection? = null
    private var remote: IBinder? = null

    private fun log(s: String) {
        try {
            val f = File(getExternalFilesDir(null), "rec.log")
            f.appendText(SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date()) + " " + s + "\n")
        } catch (_: Exception) {
        }
    }

    /** 錄影服務回報進度用的。它傳什麼來就照原樣記下來（開始、完成、出錯都會經過這裡）。 */
    private val callback = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == INTERFACE_TRANSACTION) { reply?.writeString(cbDesc); return true }
            try {
                val raw = data.marshall()
                val text = String(raw, Charsets.UTF_16LE).filter { it.code in 32..126 || it.code > 0x2E7F }
                val ints = (0 until minOf(raw.size / 4, 40)).joinToString(",") { i ->
                    ((raw[i * 4].toInt() and 0xFF) or ((raw[i * 4 + 1].toInt() and 0xFF) shl 8) or
                        ((raw[i * 4 + 2].toInt() and 0xFF) shl 16) or ((raw[i * 4 + 3].toInt() and 0xFF) shl 24)).toString()
                }
                log("callback code=$code text=$text ints=$ints")
            } catch (e: Exception) {
                log("callback code=$code (讀不出內容：${e.javaClass.simpleName})")
            }
            reply?.writeNoException()
            return true
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 一啟動就先掛上前景通知：從無線偵錯啟動的服務如果不是前景服務，眼鏡會以「App 在背景」為由直接擋掉
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            nm.createNotificationChannel(android.app.NotificationChannel("rec", "錄鏡片畫面", android.app.NotificationManager.IMPORTANCE_LOW))
            startForeground(7, android.app.Notification.Builder(this, "rec")
                .setContentTitle("正在請眼鏡錄鏡片畫面")
                .setSmallIcon(android.R.drawable.presence_video_online)
                .build())
        } catch (e: Exception) {
            log("startForeground failed: ${e.javaClass.simpleName} ${e.message}")
        }
        // 「停」：手機那邊按了停止。請錄影服務現在就停，等它把檔案存好再收工。
        if (intent?.getBooleanExtra("stop", false) == true) {
            log("stop requested (recording=${remote != null})")
            main.removeCallbacksAndMessages(null)
            if (remote != null) {
                stopRec()
                main.postDelayed({ finish() }, 3500L)
            } else {
                main.postDelayed({ finish() }, 300L)
            }
            return START_NOT_STICKY
        }
        val ms = (intent?.getIntExtra("ms", 15000) ?: 15000).coerceIn(3000, 600000)
        val out = intent?.getStringExtra("out") ?: "/sdcard/Movies/ScreenRecord/gt-lens.mp4"
        try { File(getExternalFilesDir(null), "rec.log").delete() } catch (_: Exception) {}
        log("start ms=$ms out=$out")
        val c = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                remote = service
                log("connected $name")
                try {
                    val b = Bundle().apply {
                        putInt("type", 2)          // 2 = 錄螢幕（鏡片畫面）
                        putInt("width", 480)
                        putInt("height", 640)
                        putInt("screenWidth", 480)
                        putInt("screenHeight", 640)
                        putInt("durationMs", ms)
                        putInt("fps", 30)
                        putString("screenOutputPath", out)
                    }
                    val data = Parcel.obtain()
                    val reply = Parcel.obtain()
                    try {
                        data.writeInterfaceToken(desc)
                        data.writeInt(1)
                        b.writeToParcel(data, 0)
                        data.writeStrongBinder(callback)
                        val ok = service!!.transact(1, data, reply, 0)
                        reply.readException()
                        log("startRecording transact=$ok result=${reply.readInt()}")
                    } finally {
                        data.recycle(); reply.recycle()
                    }
                } catch (e: Exception) {
                    log("startRecording failed: ${e.javaClass.simpleName} ${e.message}")
                }
                // 時間到就請它停（它自己到時間也會停，這裡是保險），再多等一下讓它把檔案存好
                main.postDelayed({ stopRec() }, ms + 1500L)
                main.postDelayed({ finish() }, ms + 5000L)
            }

            override fun onServiceDisconnected(name: ComponentName?) { log("disconnected") }
        }
        conn = c
        val it = Intent("com.rokid.os.sprite.record.action.RECORDING_SERVICE")
            .setComponent(ComponentName("com.rokid.os.sprite.record", "com.rokid.os.sprite.record.service.RecordingService"))
        val bound = try { bindService(it, c, Context.BIND_AUTO_CREATE) } catch (e: Exception) { log("bind failed: ${e.javaClass.simpleName} ${e.message}"); false }
        log("bindService=$bound")
        if (!bound) main.postDelayed({ finish() }, 500)
        return START_NOT_STICKY
    }

    private fun stopRec() {
        val r = remote ?: return
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(desc)
            data.writeInt(2)
            r.transact(2, data, reply, 0)
            reply.readException()
            log("stopRecording sent")
        } catch (e: Exception) {
            log("stopRecording failed: ${e.javaClass.simpleName} ${e.message}")
        } finally {
            data.recycle(); reply.recycle()
        }
    }

    private fun finish() {
        log("finish")
        remote = null
        try { conn?.let { unbindService(it) } } catch (_: Exception) {}
        conn = null
        stopSelf()
    }
}
