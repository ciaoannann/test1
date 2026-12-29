package com.jj.glasshelper

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * 0.44.0：喊「Hey Claude」、Claude 也真的聽得到了，鏡片中間偏下跳出小幽靈，寫「我在聽」。
 * JJ 12-27 20:45「就會有一個動畫在那裡說我在聽」、20:46「還要做動畫，不是圖示而已」，20:53 看圖選「小幽靈」。
 * 樣子自己畫的：飄上飄下、歪著頭、一隻手放在耳邊，聲波往手那邊收，偶爾眨眼。2.1 秒一輪。
 * 尺寸照 480×640 的示意圖，一格一格對著搬過來（示意圖的程式在工具包 listen/draw.py）。
 */
object Ghost {
    private const val LOOP = 2100L
    private const val G = 0x1AFF1F
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val word = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val path = Path()
    private val box = RectF()

    private fun col(a: Float) = Color.argb((255 * a.coerceIn(0f, 1f)).toInt(), (G shr 16) and 255, (G shr 8) and 255, G and 255)
    private fun bump(t: Float, a: Float, b: Float) = if (t > a && t < b) sin(PI * (t - a) / (b - a)).toFloat() else 0f
    private fun wave(t: Float, n: Float = 1f) = sin(2 * PI * t * n).toFloat()

    /** age＝出來幾毫秒，left＝還剩幾毫秒（用來淡入淡出）。 */
    fun draw(cv: Canvas, w: Int, h: Int, text: String, age: Long, left: Long, dots: Int = 0, all: Int = 0, robot: Boolean = false) {
        val k = w / 480f
        val a = minOf(age / 180f, left / 180f, 1f).coerceIn(0f, 1f)
        val t = (age % LOOP) / LOOP.toFloat()
        val cut = text.indexOf('\n')
        if (cut < 0) {
            word.color = Color.argb((255 * a).toInt(), 0, 255, 0)
            word.textSize = 17f * k
            cv.drawText(text, w / 2f, h - 155f * k, word)
        } else {
            // 0.46.0 練習（JJ 12-28 09:13 看過圖說「這個好，可以」）：上面小字、中間大字、一排點，小幽靈在下面
            word.color = Color.argb((158 * a).toInt(), 0, 255, 0)
            word.textSize = 17f * k
            cv.drawText(text.substring(0, cut), w / 2f, h - 228f * k, word)
            val big = text.substring(cut + 1)
            word.color = Color.argb((255 * a).toInt(), 0, 255, 0)
            word.textSize = 28f * k
            val wide = word.measureText(big)
            if (wide > w - 36f * k) word.textSize = 28f * k * (w - 36f * k) / wide
            cv.drawText(big, w / 2f, h - 190f * k, word)
            stroke.strokeWidth = 1.6f * k; stroke.color = col(a); fill.color = col(a)
            for (i in 0 until all) cv.drawCircle(w / 2f + (i - (all - 1) / 2f) * 17f * k, h - 166f * k, 4.2f * k, if (i < dots) fill else stroke)
        }
        cv.save()
        cv.translate(w / 2f, h - 120f * k)
        cv.scale(k, k)
        if (robot) robot(cv, t, a) else body(cv, t, a)
        cv.restore()
    }

    /**
     * 0.55.0：ChatGPT 接好了，出來的是小機器人，寫「ChatGPT 在聽」。
     * JJ 12-29 19:07「你有幫 ChatGPT 做動畫嗎」、19:13 看圖選「小機器人」。自己畫的：天線一閃一閃、嘴巴是跳動的聲波、偶爾眨眼。
     * 尺寸一格一格照示意圖（gptanim/g.py 的 robot）。
     */
    private fun robot(cv: Canvas, t: Float, a: Float) {
        cv.translate(0f, 2f + wave(t) * 1.2f)
        box.set(-15f, -10f, 15f, 13f)
        fill.color = col(0.16f * a); cv.drawRoundRect(box, 6f, 6f, fill)
        stroke.color = col(a); stroke.strokeWidth = 1.8f; cv.drawRoundRect(box, 6f, 6f, stroke)
        cv.drawLine(0f, -10f, 0f, -15f, stroke)
        fill.color = col((0.35f + 0.65f * (0.5f + 0.5f * wave(t, 2f))) * a); cv.drawCircle(0f, -17.6f, 2.6f, fill)
        stroke.strokeWidth = 2f
        cv.drawLine(-18.5f, -2f, -18.5f, 4f, stroke); cv.drawLine(18.5f, -2f, 18.5f, 4f, stroke)
        fill.color = col(a)
        val ry = 2f * maxOf(0.12f, (1f - 0.9f * bump(t, 0.62f, 0.70f)) * 1.35f)
        for (s in intArrayOf(-1, 1)) { box.set(s * 6f - 2f, -2.5f - ry, s * 6f + 2f, -2.5f + ry); cv.drawOval(box, fill) }
        stroke.strokeWidth = 1.7f
        for (i in 0 until 5) {
            val m = 1f + 2.6f * kotlin.math.abs(wave(t * 2f + i * 0.17f)) * bump(t, -0.1f, 1.1f)
            val x = (i - 2) * 3.4f
            cv.drawLine(x, 6.5f - m, x, 6.5f + m, stroke)
        }
        for (s in intArrayOf(-1, 1)) for (i in 0 until 3) {
            val p = t - 0.10f * i
            val b = bump(p, 0.02f, 0.50f)
            if (b <= 0f) continue
            val e = (0.5 - 0.5 * cos(PI * ((p - 0.02f) / 0.48f).coerceIn(0f, 1f))).toFloat()
            val r = 17f - 10f * e
            stroke.color = col(0.9f * b * a)
            box.set(s * 23f - r, 1f - r, s * 23f + r, 1f + r)
            cv.drawArc(box, (if (s > 0) 0f else 180f) - 35.5f, 71f, false, stroke)
        }
    }

    private fun body(cv: Canvas, t: Float, a: Float) {
        cv.translate(-2f, wave(t) * 2f)
        cv.rotate(Math.toDegrees((0.10f + 0.05f * bump(t, 0.06f, 0.5f)).toDouble()).toFloat())
        // 身體
        path.reset()
        path.moveTo(-13f, 14f); path.lineTo(-13f, -3f); path.cubicTo(-13f, -21f, 13f, -21f, 13f, -3f); path.lineTo(13f, 14f)
        for (i in 0 until 3) {
            val x0 = 13f - i * 26f / 3f
            val x1 = x0 - 26f / 3f
            val y = 14f + 4.2f + sin(2 * PI * t + i).toFloat()
            path.cubicTo(x0 - 1.5f, y, x1 + 1.5f, y, x1, 14f)
        }
        path.close()
        fill.color = col(0.16f * a); cv.drawPath(path, fill)
        stroke.color = col(a); stroke.strokeWidth = 1.8f; cv.drawPath(path, stroke)
        // 眼睛（0.62–0.70 那一下眨眼）
        fill.color = col(a)
        val ry = 1.7f * maxOf(0.12f, (1f - 0.9f * bump(t, 0.62f, 0.70f)) * 1.35f)
        for (s in intArrayOf(-1, 1)) { val x = -0.5f + s * 4.6f; box.set(x - 1.7f, -4f - ry, x + 1.7f, -4f + ry); cv.drawOval(box, fill) }
        // 嘴巴
        stroke.strokeWidth = 1.5f
        cv.drawCircle(-0.5f, 2.6f, 1.7f + 0.6f * bump(t, 0.1f, 0.5f), stroke)
        // 靠在耳邊的手
        val g = 0.8f * (bump(t, 0.10f, 0.28f) + bump(t, 0.28f, 0.46f))
        stroke.strokeWidth = 2f
        path.reset(); path.moveTo(12.5f, 3f); path.cubicTo(17f, 3f, 19f + g, -1f, 18.5f + g, -7f)
        cv.drawPath(path, stroke)
        // 聲波：從外面往手這邊收
        stroke.strokeWidth = 1.7f
        for (i in 0 until 3) {
            val p = t - 0.10f * i
            val b = bump(p, 0.02f, 0.50f)
            if (b <= 0f) continue
            val e = (0.5 - 0.5 * cos(PI * ((p - 0.02f) / 0.48f).coerceIn(0f, 1f))).toFloat()
            val r = 17f - 10f * e
            stroke.color = col(0.9f * b * a)
            box.set(21f - r, -7f - r, 21f + r, -7f + r)
            cv.drawArc(box, -35.5f, 71f, false, stroke)
        }
    }
}
