package com.jj.glasstalk

import android.app.Activity
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView

/** 0.99.17：小幫手聽力那一頁。兩顆按鈕：測試（講一句馬上知道有沒有聽到）、幫我錄（照著唸）。做的事都在 EarTeach。 */
class TeachActivity : Activity() {
    private lateinit var tvTop: TextView
    private lateinit var tvBig: TextView
    private lateinit var tvNote: TextView
    private lateinit var btnTest: Button
    private lateinit var btnRecord: Button
    private lateinit var btnStop: Button
    private lateinit var btnHey: Button
    private lateinit var btnYes: Button
    private lateinit var btnNo: Button
    private lateinit var btnForget: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_teach)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        tvTop = findViewById(R.id.tv_teach_top)
        tvBig = findViewById(R.id.tv_teach_big)
        tvNote = findViewById(R.id.tv_teach_note)
        btnTest = findViewById(R.id.btn_teach_test)
        btnRecord = findViewById(R.id.btn_teach_record)
        btnStop = findViewById(R.id.btn_teach_stop)
        btnHey = findViewById(R.id.btn_teach_hey)
        btnYes = findViewById(R.id.btn_teach_yes)
        btnNo = findViewById(R.id.btn_teach_no)
        btnForget = findViewById(R.id.btn_teach_forget)
        btnHey.setOnClickListener { EarTeach.start(false, onlyHey = true) }
        btnYes.setOnClickListener { EarTeach.answer(true) }
        btnNo.setOnClickListener { EarTeach.answer(false) }
        btnForget.setOnClickListener { EarTeach.forget() }
        btnTest.setOnClickListener { EarTeach.start(true) }
        btnRecord.setOnClickListener { EarTeach.start(false) }
        btnStop.setOnClickListener { EarTeach.stop("你按了停止") }
    }

    override fun onStart() {
        super.onStart()
        EarTeach.onChange = { runOnUiThread { draw() } }
        EarTeach.early()
        draw()
    }

    override fun onStop() {
        EarTeach.onChange = null
        EarTeach.stop("離開這一頁了")
        super.onStop()
    }

    private fun draw() {
        val on = EarTeach.on
        tvTop.text = EarTeach.top
        tvBig.text = EarTeach.big.ifEmpty { "選下面一個開始" }
        tvNote.text = EarTeach.note
        // 錄完在等他說要不要加：只留「加進去」「不要」兩顆，免得按錯
        val ask = !on && EarTeach.offer.isNotEmpty()
        val idle = if (on || ask) View.GONE else View.VISIBLE
        btnTest.visibility = idle
        btnRecord.visibility = idle
        btnHey.visibility = idle
        btnYes.visibility = if (ask) View.VISIBLE else View.GONE
        btnNo.visibility = if (ask) View.VISIBLE else View.GONE
        val n = EarLearn.all().size
        btnForget.text = "把加過的 $n 種清掉"
        btnForget.visibility = if (n > 0 && !on && !ask) View.VISIBLE else View.GONE
        btnStop.visibility = if (on) View.VISIBLE else View.GONE
    }
}
