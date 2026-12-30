package com.jj.glasstalk

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import java.util.concurrent.TimeUnit

/**
 * 0.99.71：叫了 Claude，上面卻蓋著一層系統的畫面（android）。
 * 12-30 14:34:49、14:36:45 JJ 喊「Hey Claude」兩次都是這樣，擋了二十幾秒，一讓開 Claude 就在那裡。
 * 猜是小米的「防誤觸」（亮起來的時候手機上緣被遮住就蓋住整個畫面）。這裡只看、不改：
 * 手機上緣有沒有被遮住、最上面幾層視窗的名字、跟防誤觸有關的設定現在是什麼。
 */
object CoverLook {
    private fun root(cmd: String): String = try {
        val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        val sb = StringBuffer()
        val t = Thread { try { sb.append(p.inputStream.bufferedReader().readText()) } catch (_: Throwable) {} }
        t.start()
        if (!p.waitFor(12, TimeUnit.SECONDS)) p.destroyForcibly()
        t.join(500)
        sb.toString().trim()
    } catch (e: Throwable) { "（問不到：${e.javaClass.simpleName}）" }

    /** 跟防誤觸有關的設定，只讀。GlassTalk 啟動的時候記一次。 */
    fun settings() {
        Thread {
            val out = root("for s in system secure global; do settings list \$s | grep -iE 'proximity|mistouch|touch_prevent|pocket' | sed \"s/^/\$s /\"; done")
            DiagLog.add("擋住", "手機裡跟防誤觸有關的設定：" + out.replace('\n', '；').take(600).ifEmpty { "（沒有找到）" })
        }.start()
    }

    /** 最上面幾層視窗的名字（只有零件的名字，沒有上面的字）。 */
    fun windows(done: ((Boolean) -> Unit)? = null) {
        Thread {
            val top = root("dumpsys window windows | grep -E '^ *Window #' | head -9")
            val focus = root("dumpsys window | grep -E 'mCurrentFocus|mFocusedApp' | head -3")
            DiagLog.add("擋住", "最上面幾層：" + top.lines().joinToString("；") { it.trim().replace(Regex("Window\\{[0-9a-f]+ "), "{") }.take(900))
            DiagLog.add("擋住", "現在的焦點：" + focus.lines().joinToString("；") { it.trim() }.take(300))
            // 0.99.72：那一層叫 ScreenOnProximitySensorGuide，就是小米的防誤觸（12-30 16:25 起五次都是它）
            val guard = (top + focus).contains("ScreenOnProximitySensorGuide")
            if (done != null) Handler(Looper.getMainLooper()).post { done(guard) }
        }.start()
    }

    /** 手機上緣現在有沒有被遮住；0.7 秒問不到就是 null。 */
    fun near(ctx: Context, done: (Boolean?) -> Unit) {
        val h = Handler(Looper.getMainLooper())
        val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val s = sm?.getDefaultSensor(Sensor.TYPE_PROXIMITY)
        if (sm == null || s == null) { done(null); return }
        var over = false
        val l = object : SensorEventListener {
            override fun onAccuracyChanged(x: Sensor?, a: Int) {}
            override fun onSensorChanged(e: SensorEvent) {
                if (over) return
                over = true
                sm.unregisterListener(this)
                done(e.values[0] < minOf(5f, s.maximumRange))
            }
        }
        sm.registerListener(l, s, SensorManager.SENSOR_DELAY_FASTEST, h)
        h.postDelayed({ if (!over) { over = true; sm.unregisterListener(l); done(null) } }, 700L)
    }
}
