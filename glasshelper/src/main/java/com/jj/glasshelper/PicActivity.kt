package com.jj.glasshelper

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 小實驗：住在眼鏡裡的 App 能不能直接在鏡片上畫「真的圖」（線條、圓角、漸層、點陣圖），而不是只有字和方塊。
 * 手機上的 Rokid 探測用無線偵錯把它叫起來，顯示十幾秒自己關掉。不碰任何設定，也不連網路。
 * 鏡片是 480×640、單色綠。Rokid 自己的畫面用下面三分之一，所以主要內容畫在下半部，上半部只放一個框看得到的範圍。
 */
class PicActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        log("onCreate")
        try {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } catch (_: Throwable) {
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(PicView(this))
        val ms = intent?.getIntExtra("ms", 15000) ?: 15000
        main.postDelayed({ log("時間到，自己關掉"); finish() }, ms.toLong())
    }

    override fun onResume() { super.onResume(); log("onResume（畫面在最前面）") }
    override fun onPause() { super.onPause(); log("onPause（被蓋掉或離開）") }
    override fun onDestroy() { super.onDestroy(); main.removeCallbacksAndMessages(null); log("onDestroy") }

    private fun log(s: String) {
        try {
            val f = File(getExternalFilesDir(null), "pic.log")
            f.appendText(SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date()) + " " + s + "\n")
        } catch (_: Throwable) {
        }
    }

    class PicView(c: Context) : View(c) {
        private val g = Color.rgb(64, 255, 94)
        private val dim = Color.rgb(24, 110, 40)
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = g; style = Paint.Style.STROKE; strokeWidth = 2f }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = g; style = Paint.Style.FILL }
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = g; textSize = 20f }
        private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = dim; textSize = 14f }

        override fun onDraw(cv: Canvas) {
            cv.drawColor(Color.BLACK)
            val w = width.toFloat(); val h = height.toFloat()
            // 1. 最外圈細框加四個角的記號：看鏡片實際看得到多大
            line.color = dim; line.strokeWidth = 1f
            cv.drawRect(1f, 1f, w - 1f, h - 1f, line)
            line.color = g; line.strokeWidth = 3f
            val k = 22f
            for ((x, y, sx, sy) in listOf(listOf(4f, 4f, 1f, 1f), listOf(w - 4f, 4f, -1f, 1f), listOf(4f, h - 4f, 1f, -1f), listOf(w - 4f, h - 4f, -1f, -1f))) {
                cv.drawLine(x, y, x + sx * k, y, line); cv.drawLine(x, y, x, y + sy * k, line)
            }
            cv.drawText("${width}×${height}", 12f, 30f, small)

            // 內容從下半部開始（Rokid 自己也是用下面三分之一）
            val top = h * 0.52f
            text.textSize = 22f
            cv.drawText("圖片測試：小幫手直接畫", 24f, top, text)

            // 2. 三個手機圖示（同樣大小），給 JJ 挑
            line.strokeWidth = 2f
            val iy = top + 22f
            fun phone(x: Float, pct: Float, style: Int) {
                val r = RectF(x, iy, x + 22f, iy + 38f)
                cv.drawRoundRect(r, 5f, 5f, line)
                when (style) {
                    0 -> cv.drawCircle(x + 11f, iy + 32f, 2f, fill)
                    1 -> { val fh = 30f * pct; cv.drawRoundRect(RectF(x + 4f, iy + 34f - fh, x + 18f, iy + 34f), 2f, 2f, fill) }
                    2 -> { cv.drawLine(x + 7f, iy + 5f, x + 15f, iy + 5f, line); cv.drawRect(x + 4f, iy + 10f, x + 18f, iy + 30f, line) }
                }
            }
            phone(24f, 0.8f, 0); cv.drawText("A", 30f, iy + 56f, small)
            phone(74f, 0.8f, 1); cv.drawText("B 82%", 68f, iy + 56f, small)
            phone(138f, 0.3f, 1); cv.drawText("B 30%", 132f, iy + 56f, small)
            phone(202f, 0.8f, 2); cv.drawText("C", 208f, iy + 56f, small)

            // 3. 圓跟斜線：看邊緣平不平滑
            line.strokeWidth = 2f
            cv.drawCircle(280f, iy + 19f, 18f, line)
            cv.drawArc(RectF(310f, iy + 1f, 346f, iy + 37f), -90f, 250f, false, line)
            cv.drawLine(360f, iy + 38f, 400f, iy, line)
            line.strokeWidth = 1f
            cv.drawLine(372f, iy + 38f, 412f, iy, line)

            // 4. 一條折線圖
            val gy = iy + 78f
            val pts = floatArrayOf(0.2f, 0.5f, 0.35f, 0.8f, 0.6f, 0.9f, 0.4f, 0.7f)
            val path = Path()
            for ((i, v) in pts.withIndex()) {
                val x = 24f + i * 26f; val y = gy + 60f - v * 56f
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                cv.drawCircle(x, y, 3f, fill)
            }
            line.strokeWidth = 2f
            cv.drawPath(path, line)
            line.color = dim; line.strokeWidth = 1f
            cv.drawLine(24f, gy + 62f, 210f, gy + 62f, line)
            line.color = g

            // 5. 漸層：看單色鏡片分得出幾階亮暗
            val gr = Paint().apply { shader = LinearGradient(240f, 0f, 456f, 0f, Color.BLACK, g, Shader.TileMode.CLAMP) }
            cv.drawRect(240f, gy, 456f, gy + 22f, gr)
            for (i in 0 until 8) {
                val p = Paint().apply { color = Color.rgb(64 * (i + 1) / 8, 255 * (i + 1) / 8, 94 * (i + 1) / 8) }
                cv.drawRect(240f + i * 27f, gy + 30f, 240f + i * 27f + 25f, gy + 52f, p)
            }
            cv.drawText("亮暗 8 階", 240f, gy + 70f, small)

            // 6. 一張點陣圖（程式現場做的小圖，放大貼上）：看照片類的東西出不出得來
            val bm = Bitmap.createBitmap(48, 32, Bitmap.Config.ARGB_8888)
            for (y in 0 until 32) for (x in 0 until 48) {
                val dx = x - 24; val dy = y - 16
                val d = Math.sqrt((dx * dx + dy * dy).toDouble())
                val v = (Math.max(0.0, 1.0 - d / 20.0) * 255).toInt()
                bm.setPixel(x, y, Color.rgb(v / 4, v, v / 3))
            }
            val by = gy + 84f
            cv.drawBitmap(bm, null, RectF(24f, by, 24f + 144f, by + 96f), Paint(Paint.FILTER_BITMAP_FLAG))
            cv.drawText("點陣圖", 180f, by + 20f, small)
            text.textSize = 16f
            cv.drawText("看得到這些，表示可以放真的圖", 180f, by + 50f, text)
            cv.drawText("十幾秒後自己關掉", 180f, by + 74f, small)
        }
    }
}
