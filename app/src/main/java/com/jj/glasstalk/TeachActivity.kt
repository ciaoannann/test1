package com.jj.glasstalk

import android.app.Activity
import android.graphics.Typeface
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 0.99.17：小幫手聽力那一頁。做的事都在 EarTeach。
 * 0.99.19：每一句口令一顆按鈕，點了念三次，念完問要不要加；最上面一顆「測試」隨便講一句。
 */
class TeachActivity : Activity() {
    private lateinit var scroll: ScrollView
    private lateinit var tvTop: TextView
    private lateinit var tvBig: TextView
    private lateinit var tvNote: TextView
    private lateinit var btnTest: Button
    private lateinit var list: LinearLayout
    private lateinit var btnStop: Button
    private lateinit var btnYes: Button
    private lateinit var btnNo: Button
    private lateinit var btnForget: Button
    private lateinit var btnPlay: Button
    private lateinit var btnWipe: Button
    private lateinit var btnTalk: Button
    private lateinit var btnNear: Button
    private lateinit var btnTwo: Button
    private lateinit var tvTwo: TextView
    private lateinit var btnModel: Button
    private lateinit var btnLive: Button
    private lateinit var rowWho: View
    private lateinit var btnWho: Button
    private lateinit var btnCut: Button
    private lateinit var level: LevelView
    private lateinit var pick: LinearLayout
    private var picked: List<EarLearn.Pick>? = null
    private val items = LinkedHashMap<String, Button>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_teach)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        scroll = findViewById(R.id.teach_scroll)
        tvTop = findViewById(R.id.tv_teach_top)
        tvBig = findViewById(R.id.tv_teach_big)
        tvNote = findViewById(R.id.tv_teach_note)
        btnTest = findViewById(R.id.btn_teach_test)
        list = findViewById(R.id.teach_list)
        btnStop = findViewById(R.id.btn_teach_stop)
        btnYes = findViewById(R.id.btn_teach_yes)
        btnNo = findViewById(R.id.btn_teach_no)
        btnForget = findViewById(R.id.btn_teach_forget)
        btnPlay = findViewById(R.id.btn_teach_play)
        btnWipe = findViewById(R.id.btn_teach_wipe)
        btnTalk = findViewById(R.id.btn_teach_talk)
        btnNear = findViewById(R.id.btn_teach_near)
        btnTwo = findViewById(R.id.btn_teach_two)
        tvTwo = findViewById(R.id.tv_teach_two)
        btnLive = findViewById(R.id.btn_teach_live)
        level = findViewById(R.id.teach_level)
        pick = findViewById(R.id.teach_pick)
        rowWho = findViewById(R.id.teach_who)
        btnWho = findViewById(R.id.btn_teach_who)
        btnWho.setOnClickListener { people() }
        findViewById<Button>(R.id.btn_teach_newwho).setOnClickListener { naming(null) }
        btnLive.setOnClickListener { scroll.scrollTo(0, 0); EarTeach.startLive() }
        btnModel = findViewById(R.id.btn_teach_model)
        btnModel.setOnClickListener { EarPick.ask(this) { draw() } }
        btnCut = findViewById(R.id.btn_teach_cut)
        btnCut.setOnClickListener { EarCut.ask(this) { draw() } }
        btnTwo.setOnClickListener { Ear2.fetch(this); draw() }
        btnNear.setOnClickListener { scroll.scrollTo(0, 0); EarTeach.askNear() }
        btnTalk.setOnClickListener { scroll.scrollTo(0, 0); EarTeach.startTalk() }
        btnPlay.setOnClickListener { EarClips.play() }
        btnWipe.setOnClickListener { clips() }
        btnTest.setOnClickListener { go(null) }
        btnStop.setOnClickListener { EarTeach.stop("你按了停止") }
        btnYes.setOnClickListener { EarTeach.answer(true) }
        btnNo.setOnClickListener { EarTeach.answer(false) }
        btnForget.setOnClickListener { taught() }
        val d = resources.displayMetrics.density
        for (pair in EarTeach.ITEMS.keys.chunked(2)) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (code in pair) {
                val b = Button(this).apply { isAllCaps = false; setOnClickListener { go(code) } }
                items[code] = b
                row.addView(b, LinearLayout.LayoutParams(0, (66 * d).toInt(), 1f))
            }
            if (pair.size == 1) row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            list.addView(row)
        }
    }

    // 0.99.33（JJ 12-28 13:58「把加過的十二種清掉，這是在幹嘛？」、14:00「全部刪掉，也太誇張了吧？」）：
    // 不再有一次全部清掉。教過的、錄過的都列出來，點一種才問要不要刪那一種。
    private fun taught() {
        val l = EarLearn.list(EarWho.now)
        if (l.isEmpty()) { draw(); return }
        android.app.AlertDialog.Builder(this).setTitle("${EarWho.name()}教過的 ${l.size} 種")
            .setItems(l.map { (c, f) -> "「${EarTeach.nm(c)}」\n聽成：" + (if (c.startsWith("2:")) Ear2.face(f) else EarTeach.nice(f)) }.toTypedArray()) { _, i ->
                val (c, f) = l[i]
                android.app.AlertDialog.Builder(this).setTitle("「${EarTeach.nm(c)}」")
                    .setMessage("聽成：" + (if (c.startsWith("2:")) Ear2.face(f) else EarTeach.nice(f)) + "\n\n平常不用刪。加錯了才刪，例如錄到旁邊的人。只刪這一種，別的不動。")
                    .setPositiveButton("留著") { _, _ -> taught() }
                    .setNegativeButton("刪掉這一種") { _, _ -> EarLearn.drop(c, f); HelperLink.learn(); DiagLog.add("練習", "刪掉一種教過的：${EarTeach.nm(c)} [$f]，還有 ${EarLearn.list().size} 種"); draw(); taught() }
                    .apply { if (EarWho.many) setNeutralButton("換成別人的") { _, _ -> other { to -> EarWho.set(c, f, to); DiagLog.add("練習", "一種唸法換成別人的：${EarTeach.nm(c)}"); draw(); taught() } } }
                    .show()
            }.setPositiveButton("關掉", null).show()
    }

    // 0.99.45（JJ 12-28 16:57「訓練的時候，新增使用者，然後點進去輸入姓名，之後我才能整理這些注音檔，不然現在全部混在一起」）
    private fun count(id: String) = "唸法 ${EarLearn.list(id).size} 種，錄音 ${EarClips.files(this, id).size} 個"

    /** 選現在是誰在練。 */
    private fun people() {
        val l = EarWho.users(); val now = EarWho.now
        android.app.AlertDialog.Builder(this).setTitle("現在是誰在練？")
            .setSingleChoiceItems(l.map { it.name + "\n" + count(it.id) }.toTypedArray(), l.indexOfFirst { it.id == now }) { d, i -> EarWho.now = l[i].id; d.dismiss(); draw() }
            .setPositiveButton("新增使用者") { _, _ -> naming(null) }
            .setNeutralButton("改「${EarWho.name()}」的名字") { _, _ -> naming(now) }
            .show()
    }

    /** 輸入名字。id＝要改名字的那個；null＝新增。 */
    private fun naming(id: String?) {
        val d = resources.displayMetrics.density
        val e = android.widget.EditText(this).apply { hint = "名字"; textSize = 22f; setSingleLine(); if (id != null) { setText(EarWho.name(id)); selectAll() } }
        val box = android.widget.FrameLayout(this).apply { setPadding((24 * d).toInt(), (12 * d).toInt(), (24 * d).toInt(), 0); addView(e) }
        val b = android.app.AlertDialog.Builder(this).setTitle(if (id == null) "新增使用者" else "改名字").setView(box)
            .setPositiveButton(if (id == null) "新增" else "改好了", null).setNegativeButton("取消", null)
        if (id != null && EarWho.empty(this, id)) b.setNeutralButton("刪掉這個人") { _, _ -> EarWho.remove(id); draw() }
        val a = b.create()
        a.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        a.show()
        e.requestFocus()
        // 名字不能用的話，那一頁不要關掉，把原因寫在格子下面
        a.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val t = e.text.toString(); val no = EarWho.bad(t, id)
            if (no != null) { e.error = no; return@setOnClickListener }
            if (id == null) EarWho.add(t) else if (!EarWho.rename(this, id, t)) { e.error = "改不了，換一個名字試試"; return@setOnClickListener }
            a.dismiss(); draw()
        }
    }

    /** 分錯人了：換成誰的。 */
    private fun other(then: (String) -> Unit) {
        val l = EarWho.users().filter { it.id != EarWho.now }
        android.app.AlertDialog.Builder(this).setTitle("換成誰的？").setItems(l.map { it.name }.toTypedArray()) { _, i -> then(l[i].id) }.setNegativeButton("取消", null).show()
    }

    private fun clips() {
        val l = EarClips.files(this, EarWho.now).reversed()
        if (l.isEmpty()) { draw(); return }
        val book = EarClips.book(this)
        android.app.AlertDialog.Builder(this).setTitle("${EarWho.name()}的錄音 ${l.size} 個，點了就放")
            .setItems(l.map { EarClips.label(it, book) }.toTypedArray()) { _, i ->
                one(l[i], book)
            }.setPositiveButton("關掉", null).show()
    }

    // 0.99.34（JJ 12-28 14:16「我可以自己去確認去重聽，從聽完我要不要決定加入就我自己決定」）：聽完覺得念得好，就可以從這裡教
    private fun one(f: java.io.File, book: Map<String, List<String>>) {
        EarClips.playOne(f)
        val b = book[f.name]; val code = b?.getOrNull(1)?.let { n -> EarTeach.ITEMS.entries.firstOrNull { it.value == n }?.key }
        val picks = if (b == null || b.size < 4 || code == null) emptyList() else listOfNotNull(
            if (b[3].startsWith("（")) null else EarLearn.pick2(this, code, b[3]),
            if (b[2].startsWith("（") || !f.name.endsWith("沒認到.wav")) null else EarLearn.pick(this, code, EarLearn.fold(b[2]), 1)).onEach { it.files = listOf(f.name) }
        val teach = if (picks.isEmpty()) null else "教它這種唸法"
        val acts = listOfNotNull("再聽一次", teach, if (EarWho.many) "換成別人的" else null, "刪掉這一個")
        android.app.AlertDialog.Builder(this).setTitle(EarClips.label(f, book))
            .setItems(acts.toTypedArray()) { _, i -> when (acts[i]) {
                "再聽一次" -> one(f, book)
                "換成別人的" -> other { to -> val ok = EarClips.move(this, f, to); DiagLog.add("練習", "一個錄音換成別人的：" + (if (ok) "好了" else "沒搬成")); draw(); clips() }
                "刪掉這一個" -> { EarClips.drop(this, f); DiagLog.add("練習", "刪掉一個錄音檔"); draw(); clips() }
                else -> { scroll.scrollTo(0, 0); EarTeach.askClip(EarClips.label(f, book), picks) }
            } }
            .setPositiveButton("留著") { _, _ -> EarClips.stop(); clips() }
            .show()
    }

    /** 一種一行：左邊打勾，右邊一顆「聽」。有疑慮的寫是什麼疑慮，不幫他決定。 */
    private fun picks(l: List<EarLearn.Pick>) {
        if (picked === l) return
        picked = l
        pick.removeAllViews()
        val d = resources.displayMetrics.density
        for (p in l) {
            val two = p.code.startsWith("2:")
            val head = "「" + EarTeach.nm(p.code.removePrefix("2:")) + "」聽成：" + (if (two) Ear2.face(p.f) else EarTeach.nice(p.f))
            val who = (if (two) "第二個模型" else "第一個模型") + when (Prefs.earModel) { 0 -> if (two) "（沒在用）" else "（你現在用的）"; 1 -> if (two) "（你現在用的）" else "（備用的）"; else -> "" } + (if (p.times > 0) "，平常聽到 ${p.times} 次" else "")
            val say = head + "\n" + who + "\n" + (if (p.ago > 0) "你喊成功前 ${p.ago} 秒聽到的，是你喊的嗎？\n" else "") + (p.why?.let { "提醒：$it" } ?: if (p.ago > 0) "是你喊的才加" else "不像生活用語，可以放心加") + (if (p.files.isEmpty()) "\n這種沒有錄音" else "")
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            row.addView(CheckBox(this).apply {
                text = SpannableStringBuilder(say).apply { setSpan(StyleSpan(Typeface.BOLD), 0, head.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE); setSpan(RelativeSizeSpan(1.2f), 0, head.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    val w = say.indexOf("提醒："); if (w >= 0) setSpan(ForegroundColorSpan(0xFFE65100.toInt()), w, w + 3 + p.why!!.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
                textSize = 16f
                isChecked = p.on && !p.lock
                isEnabled = !p.lock
                setPadding((8 * d).toInt(), (10 * d).toInt(), (6 * d).toInt(), (10 * d).toInt())
                setOnCheckedChangeListener { _, on -> p.on = on; draw() }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            if (p.files.isNotEmpty()) row.addView(Button(this).apply { text = "聽"; textSize = 20f; setOnClickListener { EarClips.playThese(this@TeachActivity, p.files) } }, LinearLayout.LayoutParams((76 * d).toInt(), (64 * d).toInt()))
            pick.addView(row)
        }
    }

    private fun go(code: String?) { scroll.scrollTo(0, 0); EarTeach.start(code) }

    override fun onStart() {
        super.onStart()
        EarTeach.onChange = { runOnUiThread { draw() } }
        Ear2.onChange = { runOnUiThread { draw() } }
        EarTeach.onLive = { if (EarTeach.live) { tvBig.text = EarTeach.liveState(); level.set(EarTeach.liveDb, EarTeach.liveGate, EarTeach.liveV, EarTeach.liveTalk, EarTeach.liveNoisy, EarTeach.pairing()) } }
        draw()
    }

    override fun onStop() {
        EarTeach.onChange = null
        Ear2.onChange = null
        EarTeach.onLive = null
        EarClips.stop()
        EarTeach.stop("離開這一頁了")
        super.onStop()
    }

    private fun draw() {
        val on = EarTeach.on
        // 錄完在等他說要不要加：只留「加進去」「不要」兩顆，免得按錯
        val ask = !on && EarTeach.offer.isNotEmpty()
        val idle = if (on || ask) View.GONE else View.VISIBLE
        tvTop.text = EarTeach.top
        tvBig.text = EarTeach.big.ifEmpty { "點一句，念三次" }
        val live = EarTeach.live
        tvNote.text = if (live && EarTeach.seen.isNotEmpty()) EarTeach.seen.joinToString("\n\n") { it.at + "　" + it.head + "\n→ " + it.tail } else EarTeach.note
        level.visibility = if (live) View.VISIBLE else View.GONE
        pick.visibility = if (ask) View.VISIBLE else View.GONE
        if (ask) picks(EarTeach.offer) else { picked = null; pick.removeAllViews() }
        if (live) { rowWho.visibility = View.GONE; btnTest.visibility = View.GONE; btnTalk.visibility = View.GONE; btnLive.visibility = View.GONE; btnNear.visibility = View.GONE; btnTwo.visibility = View.GONE
            btnModel.visibility = View.GONE; btnCut.visibility = View.GONE; tvTwo.visibility = View.GONE; list.visibility = View.GONE; btnStop.visibility = View.VISIBLE; btnPlay.visibility = View.GONE; btnWipe.visibility = View.GONE; btnForget.visibility = View.GONE
            btnYes.visibility = View.GONE; btnNo.visibility = View.GONE; if (EarTeach.seen.isNotEmpty()) tvBig.text = EarTeach.liveState(); return }
        rowWho.visibility = idle
        btnWho.text = "現在練的是：${EarWho.name()}\n" + count(EarWho.now)
        btnLive.visibility = idle
        btnTest.visibility = idle
        btnTalk.visibility = idle
        val near = EarTeach.nearCount()
        btnNear.text = "還沒決定要不要加的：$near 種"
        btnNear.visibility = if (near > 0 && !on && !ask) View.VISIBLE else View.GONE
        val have = Ear2.ready(this)
        btnTwo.text = if (Ear2.fetching) "第二個模型：" + Ear2.state.ifEmpty { "準備下載" } else Ear2.state.ifEmpty { "下載第二個模型（82 MB，一次就好）" }
        btnTwo.isEnabled = !Ear2.fetching
        btnTwo.visibility = if (have) View.GONE else idle
        btnModel.text = EarPick.label()
        btnModel.visibility = if (have) idle else View.GONE
        btnCut.text = EarCut.label()
        btnCut.visibility = idle
        tvTwo.text = listOf(EarLearn.both(), EarLearn.cuts(), EarCut.face()).filter { it.isNotEmpty() }.joinToString("\n")
        tvTwo.visibility = if (tvTwo.text.isEmpty()) View.GONE else idle
        list.visibility = idle
        btnStop.visibility = if (on) View.VISIBLE else View.GONE
        btnYes.visibility = if (ask) View.VISIBLE else View.GONE
        val n = EarTeach.offer.count { it.on && !it.lock }; val had = EarClips.inRound() > 0
        btnYes.text = if (n > 0) "把打勾的 $n 種加進去" + EarTeach.offer.filter { it.on && !it.lock }.map { EarTeach.whoOf(it) }.distinct().let { w -> if (EarWho.many && w.size == 1) "（算${EarWho.name(w[0])}的）" else "" } else if (had) "都不加，錄音留著" else "都不加"
        btnNo.text = if (had) "這次不算，錄音也刪掉" else "都不加"
        btnNo.visibility = if (ask && (had || n > 0)) View.VISIBLE else View.GONE
        btnPlay.visibility = if (!on && EarClips.inRound() > 0) View.VISIBLE else View.GONE
        val clips = EarClips.files(this, EarWho.now).size
        btnWipe.text = "${EarWho.name()}的錄音（$clips 個）"
        btnWipe.visibility = if (clips > 0 && !on && !ask) View.VISIBLE else View.GONE
        val learned = EarLearn.list(EarWho.now).map { it.first.removePrefix("2:") }
        btnForget.text = "${EarWho.name()}教過的唸法（${learned.size} 種）"
        btnForget.visibility = if (learned.isNotEmpty() && !on && !ask) View.VISIBLE else View.GONE
        if (idle == View.VISIBLE) {
            val last = EarLearn.last()
            for ((code, b) in items) {
                val r = last[code]
                val n = learned.count { it == code }
                b.text = face(EarTeach.ITEMS[code].orEmpty(),
                    EarLearn.face(code) + (if (n > 0) "，加過 $n 種" else ""),
                    r != null && r.first < r.second)
            }
        }
    }

    /** 上面大字是口令，下面小字是上次的結果；沒有全部認到的用橘色。 */
    private fun face(name: String, sub: String, weak: Boolean) = SpannableStringBuilder(name + "\n" + sub).apply {
        setSpan(StyleSpan(Typeface.BOLD), 0, name.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        setSpan(RelativeSizeSpan(0.78f), name.length + 1, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (weak) setSpan(ForegroundColorSpan(0xFFE65100.toInt()), name.length + 1, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
}
