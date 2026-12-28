package com.jj.glasstalk

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

/** 0.99.24「即時看收音」上面那一條：現在多大聲、超過哪裡才算有聲音、像不像人聲。灰＝安靜，綠＝人聲，橘＝有聲音但不像人聲。 */
class LevelView @JvmOverloads constructor(c: Context, a: AttributeSet? = null) : View(c, a) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private var db = -90; private var gate = -58; private var v = 0; private var talk = false; private var noisy = false; private var pair = false

    fun set(db: Int, gate: Int, v: Int, talk: Boolean, noisy: Boolean, pair: Boolean) { this.pair = pair; this.db = db; this.gate = gate; this.v = v; this.talk = talk; this.noisy = noisy; invalidate() }

    private fun x(d: Int) = ((d + 90).coerceIn(0, 85) / 85f) * width

    override fun onDraw(cv: Canvas) {
        val k = resources.displayMetrics.density
        val dark = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
        val top = 6 * k; val bot = 40 * k
        p.style = Paint.Style.FILL; p.color = if (dark) Color.rgb(60, 60, 60) else Color.rgb(222, 222, 222)
        cv.drawRoundRect(0f, top, width.toFloat(), bot, 8 * k, 8 * k, p)
        p.color = if (!talk) Color.rgb(150, 150, 150) else if (v >= 50) Color.rgb(34, 150, 70) else Color.rgb(225, 125, 20)
        cv.drawRoundRect(0f, top, x(db), bot, 8 * k, 8 * k, p)
        p.color = Color.rgb(200, 40, 40)
        if (pair || !noisy) cv.drawRect(x(gate) - 1.5f * k, 0f, x(gate) + 1.5f * k, bot + 6 * k, p)
        if (pair) { p.color = Color.rgb(40, 100, 220); cv.drawRect(x(-50) - 1.5f * k, 0f, x(-50) + 1.5f * k, bot + 6 * k, p) }
        p.color = if (dark) Color.rgb(230, 230, 230) else Color.rgb(40, 40, 40); p.textSize = 15 * k; p.textAlign = Paint.Align.LEFT
        cv.drawText(if (pair) "聲音 $db" + (if (noisy) "　四周很吵" else "　四周安靜") else if (noisy) "聲音 $db　四周很吵，改聽像不像人聲" else "聲音 $db　超過紅線（$gate）才算有聲音", 0f, bot + 24 * k, p)
        cv.drawText("像不像人聲：$v 分（50 分以上算人聲）", 0f, bot + 45 * k, p)
        if (pair) { cv.drawText("紅線：小幫手優先，會跟著四周跑（$gate）", 0f, bot + 66 * k, p); cv.drawText("藍線：小模型優先，固定（-50），還要像人聲", 0f, bot + 87 * k, p) }
    }
}
