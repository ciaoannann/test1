package com.jj.glasstalk

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private companion object {
        const val REQ_PERMISSIONS = 2001
        const val REQ_PHOTO = 2003
    }

    private lateinit var tvGlasses: TextView
    private lateinit var tvTalk: TextView
    private lateinit var tvDiag: TextView
    private lateinit var tvMirror: TextView
    private lateinit var tvTranscript: TextView
    private lateinit var scroll: ScrollView
    private lateinit var btnConnect: Button
    private lateinit var btnTalk: Button
    private lateinit var btnSkip: Button
    private lateinit var etInput: EditText
    private lateinit var spMode: Spinner

    private var pendingStartText: String? = null
    private var wantStartAfterPermission = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvGlasses = findViewById(R.id.tv_glasses)
        tvTalk = findViewById(R.id.tv_talk)
        tvDiag = findViewById(R.id.tv_diag)
        tvMirror = findViewById(R.id.tv_mirror)
        tvTranscript = findViewById(R.id.tv_transcript)
        scroll = findViewById(R.id.scroll)
        btnConnect = findViewById(R.id.btn_connect)
        btnTalk = findViewById(R.id.btn_talk)
        btnSkip = findViewById(R.id.btn_skip)
        etInput = findViewById(R.id.et_input)
        spMode = findViewById(R.id.sp_mode)

        btnConnect.setOnClickListener { tapped(btnConnect.text.toString()); onConnectClicked() }
        // 單獨一顆：只做一件事，把 Claude App 叫回前面（語音不會斷），不碰鏡像、不碰眼鏡
        findViewById<Button>(R.id.btn_open_claude).setOnClickListener { tapped("回到 Claude App"); openClaude() }
        findViewById<Button>(R.id.btn_mirror).setOnClickListener { tapped("Claude 鏡像"); onMirrorClicked() }
        findViewById<Button>(R.id.btn_mirror_restart).setOnClickListener { tapped("重開鏡像"); onMirrorRestartClicked() }
        findViewById<Button>(R.id.btn_log).setOnClickListener { onLogClicked() }
        findViewById<Button>(R.id.btn_log_mail).setOnClickListener { tapped("寄診斷紀錄"); onLogMailClicked(false) }
        findViewById<Button>(R.id.btn_log_mail).setOnLongClickListener { onLogMailClicked(true); true }
        findViewById<Button>(R.id.btn_draw_test).setOnClickListener {
            val ok = GlassesLink.showTestCard()
            android.widget.Toast.makeText(
                this,
                if (ok) "已送出範例圖卡，請看鏡片（40 秒後自動換回字幕）" else "眼鏡還沒連上，請先按「連接眼鏡」",
                android.widget.Toast.LENGTH_LONG
            ).show()
        }
        findViewById<Button>(R.id.btn_teach).setOnClickListener { tapped("讓 Claude 看懂畫面"); onTeachClicked() }
        findViewById<Button>(R.id.btn_photo).setOnClickListener { tapped("把最新的 Rokid 照片帶進通話"); onPhotoClicked() }
        findViewById<Button>(R.id.btn_own).let { b ->
            val label = b.text
            val tick = object : Runnable { override fun run() { val n = OwnVoice.now; b.text = n ?: label; b.isEnabled = n == null; if (n != null) b.postDelayed(this, 250L) } }
            b.setOnClickListener { tapped("測試只收我的聲音"); val no = OwnVoice.start(this); if (no != null) toast("現在不能測：$no") else tick.run() }
            tick.run()
        }
        findViewById<Button>(R.id.btn_ear).setOnClickListener { tapped("小幫手聽力"); startActivity(Intent(this, TeachActivity::class.java)) }
        findViewById<Button>(R.id.btn_loud).let { b ->
            fun face() { b.text = "Claude 講話的聲音：${ClaudeLoud.NAMES[Prefs.claudeLoud]}" }
            face()
            b.setOnClickListener {
                tapped("Claude 講話的聲音")
                AlertDialog.Builder(this).setTitle("Claude 講話的聲音要再放大嗎？")
                    .setSingleChoiceItems(ClaudeLoud.NAMES, Prefs.claudeLoud) { d, i ->
                        Prefs.claudeLoud = i; face(); ClaudeLoud.changed(this, 100L)
                        DiagLog.add("加大聲", "你選了「${ClaudeLoud.NAMES[i]}」"); d.dismiss()
                    }.setNegativeButton("關掉", null).show()
            }
        }
        findViewById<Button>(R.id.btn_rec).let { b ->
            fun face() { b.text = if (LensRec.since != 0L) "停止錄鏡片，把影片拿回來" else "錄鏡片（最長五分鐘）" }
            face()
            LensRec.onChange = { runOnUiThread { face() } }
            b.setOnClickListener { if (LensRec.since != 0L) { tapped("停止錄鏡片"); LensRec.stop(applicationContext) } else { tapped("錄鏡片"); LensVoice.onRec?.invoke(true) ?: LensRec.start(applicationContext) } }
        }
        findViewById<Button>(R.id.btn_trust).let { b ->
            b.visibility = if (Prefs.trustPage.isNotEmpty()) View.VISIBLE else View.GONE
            b.setOnClickListener {
                tapped("打開延長解鎖那一頁")
                PhoneLook.open { ok -> runOnUiThread { if (!ok) toast("這一頁叫不出來，我從紀錄看原因") } }
            }
        }
        btnTalk.setOnClickListener { onTalkClicked() }
        btnSkip.setOnClickListener {
            if (TalkState.running) startService(TalkService.intent(this, TalkService.ACTION_SKIP))
        }
        findViewById<Button>(R.id.btn_new).setOnClickListener {
            if (TalkState.running) {
                startService(TalkService.intent(this, TalkService.ACTION_NEW))
            } else {
                TalkState.clear()
            }
        }
        findViewById<Button>(R.id.btn_settings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        findViewById<Button>(R.id.btn_send).setOnClickListener { sendTyped() }
        etInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendTyped()
                true
            } else {
                false
            }
        }

        val modes = Mode.entries
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, modes.map { it.label })
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spMode.adapter = adapter
        spMode.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val m = modes[position]
                if (Prefs.mode != m) {
                    Prefs.mode = m
                    // 換模式就開新的對話，避免前後語言混在一起
                    if (TalkState.running) {
                        startService(TalkService.intent(this@MainActivity, TalkService.ACTION_NEW))
                    }
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {
            }
        }

        // 以前授權過就自動連上眼鏡
        if (!Prefs.glassesOff && Prefs.token.isNotBlank() && !GlassesLink.linkReady && !GlassesLink.connecting) {
            GlassesLink.connect(this, Prefs.token)
        }
    }

    override fun onStart() {
        super.onStart()
        TalkState.listener = { render() }
        GlassesLink.onStateChanged = { render() }
        MirrorState.listener = { render() }
        spMode.setSelection(Mode.entries.indexOf(Prefs.mode))
        render()
        // 兩個選用的權限，各只問一次，不給也不影響其他功能：
        // 「附近裝置」（藍牙）用來讀眼鏡電量；「大概位置」用來讓天氣跟著人走。
        if (!askedExtras) {
            askedExtras = true
            val want = ArrayList<String>()
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                want.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            if (Prefs.weatherAuto && checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                want.add(Manifest.permission.ACCESS_COARSE_LOCATION)
            }
            // 來電時在鏡片上顯示誰打來的：要「電話」（知道電話響了、號碼）和「聯絡人」（把號碼換成名字）
            for (perm in arrayOf(Manifest.permission.READ_PHONE_STATE, Manifest.permission.READ_CALL_LOG, Manifest.permission.READ_CONTACTS)) {
                if (checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) want.add(perm)
            }
            if (want.isNotEmpty()) requestPermissions(want.toTypedArray(), 2002)
        }
        // 主畫面開著的時候一定拿得到位置，順便更新一次
        if (Prefs.weatherAuto) Weather.refreshLocation()
    }

    private var askedExtras = false

    override fun onStop() {
        TalkState.listener = null
        GlassesLink.onStateChanged = null
        MirrorState.listener = null
        super.onStop()
    }

    private fun render() {
        val glasses = when {
            GlassesLink.linkReady && GlassesLink.parked -> "眼鏡：已連線，你在鏡腿連點三下退出了。再連點三下回來"
            GlassesLink.linkReady && GlassesLink.viewReady -> "眼鏡：已連線，鏡片畫面已開啟"
            GlassesLink.linkReady -> "眼鏡：已連線，正在開啟鏡片畫面…"
            GlassesLink.connecting -> "眼鏡：連線中…"
            GlassesLink.lastError != null && !Prefs.glassesOff -> "眼鏡：${GlassesLink.lastError}"
            Prefs.glassesOff -> "眼鏡：你按了中斷，鏡片交還給 Rokid。要用時再按「連接眼鏡」"
            else -> "眼鏡：尚未連線（不連也能先用手機試對話）"
        }
        tvGlasses.text = glasses
        btnConnect.text = if (GlassesLink.linkReady) "中斷眼鏡" else "連接眼鏡"
        tvTalk.text = "對話：${TalkState.status}"
        // 只放最近 4 筆，免得越長越多把按鈕擠下去；完整的在診斷紀錄裡
        val diag = GlassesLink.diagnostics().lines().takeLast(4).joinToString("\n")
        tvDiag.text = diag
        tvDiag.visibility = if (diag.isEmpty()) View.GONE else View.VISIBLE
        val mirrorLine = when {
            !MirrorService.isEnabled(this) -> "鏡像：未開啟"
            !MirrorState.active -> "鏡像：權限已開，但服務沒有啟動。請到無障礙設定把它關掉再開一次"
            !MirrorState.sawClaude -> "鏡像：已開啟，等你打開 Claude App"
            MirrorState.lastText.isEmpty() -> "鏡像：看到 Claude App 了，還沒有新內容"
            else -> "鏡像：${MirrorState.lastText}"
        }
        tvMirror.text = if (MirrorService.isEnabled(this)) "$mirrorLine\n（${MirrorState.diagnostics()}）" else mirrorLine
        btnTalk.text = if (TalkState.running) "停止對話" else "開始對話"
        btnSkip.isEnabled = TalkState.running
        val text = TalkState.transcript.toString()
        if (tvTranscript.text.toString() != text) {
            tvTranscript.text = text
            scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        }
        val idx = Mode.entries.indexOf(Prefs.mode)
        if (spMode.selectedItemPosition != idx) spMode.setSelection(idx)
    }

    // ───────────────────────── 眼鏡 ─────────────────────────

    private fun onConnectClicked() {
        if (GlassesLink.linkReady) {
            Prefs.glassesOff = true
            GlassesLink.disconnect()
            DiagLog.add("眼鏡", "使用者自己按了中斷，不會自動連回去")
            return
        }
        Prefs.glassesOff = false
        if (!GlassesLink.isOfficialAppInstalled(this)) {
            toast("手機上找不到 Hi Rokid，請先安裝並在裡面把眼鏡配對好")
            return
        }
        val handled = GlassesLink.requestAuthorization(this) { outcome -> applyAuth(outcome) }
        if (!handled) toast("請在 Hi Rokid 的畫面按同意")
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == GlassesLink.AUTH_REQUEST_CODE) {
            applyAuth(GlassesLink.handleAuthResult(resultCode, data))
        }
    }

    private fun applyAuth(outcome: GlassesLink.AuthOutcome) {
        when (outcome) {
            is GlassesLink.AuthOutcome.Success -> {
                GlassesLink.greet()
                GlassesLink.connect(this, outcome.token)
            }
            is GlassesLink.AuthOutcome.Failed -> toast("授權失敗：${outcome.message}")
            GlassesLink.AuthOutcome.Cancelled -> toast("已取消授權")
        }
        render()
    }

    // ───────────────────────── Claude 鏡像 ─────────────────────────

    private fun onMirrorClicked() {
        if (MirrorService.isEnabled(this)) {
            AlertDialog.Builder(this)
                .setTitle("Claude 鏡像已開啟")
                .setMessage(
                    "手機要停在 Claude App 的對話畫面，新出現的文字才會顯示在鏡片上。" +
                        "語音對話可以在背景繼續講，但畫面不在 Claude App 就讀不到字。\n\n" +
                        "要關掉的話，到無障礙設定把「GlassTalk Claude 鏡像」關閉。"
                )
                .setPositiveButton("打開 Claude App") { _, _ -> openClaude() }
                .setNegativeButton("去設定") { _, _ -> openAccessibilitySettings() }
                .show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("開啟 Claude 鏡像")
            .setMessage(
                "接下來會進到系統的無障礙設定。請找到「GlassTalk Claude 鏡像」並打開。\n\n" +
                    "它只讀 Claude App 畫面上的文字，用來顯示在鏡片上。\n\n" +
                    "如果開關是灰的、寫著「受限制的設定」：到手機的 設定 → 應用程式 → GlassTalk 鏡語，" +
                    "按右上角三個點，選「允許受限制的設定」，再回來開一次。"
            )
            .setPositiveButton("前往設定") { _, _ -> openAccessibilitySettings() }
            .setNegativeButton("取消", null)
            .show()
    }

    private var restarting = false

    /**
     * 用 root 把「Claude 鏡像」關掉再開，效果跟到無障礙設定手動關、開一樣，
     * 只是不用看那個要等 10 秒的警告。只動 GlassTalk 自己這一項，別的無障礙服務原樣留著。
     */
    private fun onMirrorRestartClicked() {
        if (restarting) return
        val me = ComponentName(this, MirrorService::class.java)
        val current = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
        val others = current.split(':').filter { it.isNotBlank() && ComponentName.unflattenFromString(it) != me }
        val without = others.joinToString(":")
        val with = (others + me.flattenToString()).joinToString(":")
        if (!Regex("[A-Za-z0-9._/:$]*").matches(with)) {
            toast("無障礙清單裡有看不懂的字，為了安全不動它。請照舊到設定裡手動關再開")
            return
        }
        restarting = true
        toast("正在重開鏡像…")
        val off = if (without.isEmpty()) "settings delete secure enabled_accessibility_services"
        else "settings put secure enabled_accessibility_services '$without'"
        val script = "$off; sleep 1; settings put secure enabled_accessibility_services '$with'; " +
            "settings put secure accessibility_enabled 1; echo done"
        Thread {
            var ok = false
            var why = ""
            try {
                val p = ProcessBuilder("su", "-c", script).redirectErrorStream(true).start()
                val out = p.inputStream.bufferedReader().readText()
                p.waitFor()
                ok = out.contains("done")
                if (!ok) why = out.trim().take(80)
            } catch (t: Throwable) {
                why = t.javaClass.simpleName
            }
            DiagLog.add("鏡像", if (ok) "用 root 重開鏡像：指令已送出" else "用 root 重開鏡像失敗：$why")
            runOnUiThread {
                // 給系統兩秒把服務叫起來，再看結果
                window.decorView.postDelayed({
                    restarting = false
                    val up = MirrorService.isEnabled(this) && MirrorState.active
                    toast(
                        when {
                            !ok -> "重開失敗（root 沒給權限？）。請照舊到無障礙設定手動關再開"
                            up -> "鏡像已重開"
                            else -> "指令送出了，但鏡像還沒起來。等幾秒看看，不行再到無障礙設定手動開"
                        }
                    )
                    render()
                }, 2000)
            }
        }.start()
    }

    /** 把「你在 GlassTalk 按了哪一顆」記進診斷紀錄，之後查問題才對得上你當時做了什麼。只記按鈕名稱。 */
    private fun tapped(name: String) {
        DiagLog.add("操作", "在 GlassTalk 按了「$name」")
    }

    /** 把 Claude App 叫到前面，停在它原本的畫面（語音對話不會中斷）。 */
    private fun openClaude() {
        val pkg = MirrorState.claudePackage.ifEmpty { "com.anthropic.claude" }
        try {
            val intent = packageManager.getLaunchIntentForPackage(pkg)
            if (intent == null) {
                toast("找不到 Claude App，請自己打開它")
                return
            }
            startActivity(intent)
        } catch (_: Throwable) {
            toast("打不開 Claude App，請自己打開它")
        }
    }

    /** 測試鈕：把最新一張 Rokid 照片帶進 Claude 的通話，帶進去之後等 JJ 開口，不會自己送出。 */
    private fun onPhotoClicked() {
        if (PhotoAttach.running) return
        if (PhotoAttach.service == null) { toast("Claude 鏡像沒有開，請先打開"); return }
        if (!RokidPhoto.allowed(this)) { requestPermissions(arrayOf(RokidPhoto.permission()), REQ_PHOTO); return }
        val found = try { RokidPhoto.newest(this) } catch (t: Throwable) { DiagLog.error("照片", "找照片出錯", t); null }
        if (found == null) { toast("手機裡找不到 Rokid 拍的照片"); return }
        openClaude()
        PhotoAttach.start()
    }

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (_: Throwable) {
            toast("打不開無障礙設定，請從手機的設定手動進去")
        }
    }

    // ───────────────────────── 診斷紀錄 ─────────────────────────

    /** 接下來三分鐘，紀錄多記畫面上每段文字的前 8 個字，讓 Claude 對得出哪一塊是什麼。 */
    private fun onTeachClicked() {
        AlertDialog.Builder(this)
            .setTitle("讓 Claude 看懂畫面")
            .setMessage(
                "接下來 3 分鐘，診斷紀錄會多記 Claude App 畫面上每段文字的前 8 個字和它的位置。" +
                    "Claude 靠這個才分得出哪一塊是它講的、哪一塊是你講的、哪一塊是按鈕。\n\n" +
                    "按下後會打開 Claude App，請照平常跟它語音對話一兩分鐘，" +
                    "然後回來按「傳送診斷紀錄給 Claude」。\n\n" +
                    "3 分鐘後自動停止，不用自己關。"
            )
            .setPositiveButton("開始記錄") { _, _ ->
                Prefs.logSnippetsUntil = System.currentTimeMillis() + 180_000L
                DiagLog.add("鏡像", "使用者同意：接下來 3 分鐘紀錄含文字開頭")
                openClaude()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 把診斷紀錄複製到剪貼簿，並打開分享選單，可以直接選 Claude 傳出去。 */
    private fun onLogClicked() {
        val text = DiagLog.exportText(this)
        try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("GlassTalk 診斷紀錄", text))
        } catch (_: Throwable) {
        }
        try {
            val send = Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_SUBJECT, "GlassTalk 診斷紀錄")
                .putExtra(Intent.EXTRA_TEXT, text)
            startActivity(Intent.createChooser(send, "傳送診斷紀錄（已同時複製）"))
        } catch (_: Throwable) {
            toast("已複製診斷紀錄，請到 Claude App 貼上")
        }
    }

    /** 把診斷紀錄寄到使用者自己的信箱。Claude 之後從 Gmail 讀，不用在通話畫面貼上再送出。長按可以改信箱。 */
    private fun onLogMailClicked(change: Boolean) {
        if (change || Prefs.logEmail.isBlank()) {
            val input = android.widget.EditText(this)
            input.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            input.hint = "你自己的 Gmail 信箱"
            input.setText(Prefs.logEmail)
            android.app.AlertDialog.Builder(this)
                .setTitle("紀錄要寄到哪個信箱？")
                .setMessage("填你自己的 Gmail。只要填一次，之後長按這顆按鈕可以改。")
                .setView(input)
                .setPositiveButton("確定") { _, _ ->
                    Prefs.logEmail = input.text.toString()
                    if (Prefs.logEmail.isNotBlank()) onLogMailClicked(false)
                }
                .setNegativeButton("取消", null)
                .show()
            return
        }
        val base = DiagLog.exportText(this)
        toast("正在準備紀錄…")
        // 順便跟系統要它自己記的「哪個 App 幾點到最前面、螢幕幾點開關」（要 root），附在最後面一起寄。
        // 這份是系統記的，比我們自己每兩秒看一次準，而且之前的也查得到。
        Thread {
            val usage = try { systemUsage() } catch (e: Throwable) { "（讀系統使用記錄失敗：${e.javaClass.simpleName}）" }
            val audio = try { AudioSnap.text(this) } catch (e: Throwable) { "（讀聲音狀況失敗：${e.javaClass.simpleName}）" }
            val extra = StringBuilder()
            // 下面五段都是用 root 跟系統問的，只挑跟我們有關的幾行。問不到就寫問不到，不影響寄信。
            // 系統日誌要最先抓：後面幾段查詢自己會在日誌裡洗出一大堆字，晚抓就只剩最後一秒
            extra.append(rootSection("回音相關：藍牙通話有沒有開消回音、用哪種音質（最近的系統日誌）",
                "logcat -d -t 30000 | grep -e NREC -e nrec -e 'bt_headset' -e 'AcousticEcho' -e 'echo_reference' -e ' AEC' -e 'aec_' -e 'mSBC' -e 'CVSD' -e 'bt_wbs' -e 'bt_swb' -e 'BT_SCO' -e 'bt_sco' -e 'SCO-' -e 'eSCO' -e 'ScoSocket' -e 'audioConnected' -e 'processNoiceReductionEvent' -e 'NoiseReduction' -e 'processAtNrec' | grep -v -e AppsFilter -e glasstalk -e 'scope=' -e 'returning mCurrentState' -e 'isScoOrCallActive' | tail -60", 7000))
            extra.append(rootSection("回音相關：手機現在掛在收音上的處理（消回音、降噪）",
                "dumpsys media.audio_flinger | grep -i -B2 -A12 'Effect' | grep -i -e 'aec' -e 'echo' -e 'noise' -e 'ns' -e 'name' -e 'session' | head -30; dumpsys audio | grep -i -e nrec -e 'bt_headset' | head -10", 3500))
            extra.append(rootSection("藍牙：眼鏡連了哪幾條、最近的連線變化",
                "dumpsys bluetooth_manager | grep -i -e glasses -e rokid -e 'active device' -e activedevice -e 'connection state' -e connectionstate -e 'state=' | tail -60", 5000))
            extra.append(rootSection("網路：現在用哪一條",
                "dumpsys connectivity | grep -i -e 'Active default network' -e 'NetworkAgentInfo{' | head -8", 3000))
            extra.append(rootSection("誰在用麥克風（系統記的錄音活動，最近幾筆）",
                "dumpsys audio | grep -i -e 'pack:' -e silenced -e 'rec update' -e 'rec start' -e 'rec stop' | tail -25", 4000))
            extra.append(rootSection("Claude、GlassTalk、Hi Rokid 有沒有被系統凍住或關掉（最近的事件）",
                "logcat -d -b events -t 3000 | grep -e am_kill -e am_proc_died -e am_proc_start -e am_freeze -e am_unfreeze -e am_low_memory | grep -i -e anthropic -e glasstalk -e rokid | tail -30", 5000))
            extra.append(rootSection("系統日誌：最近跟我們有關的（聲音、藍牙、Claude、Hi Rokid）",
                "logcat -d -t 20000 | grep -v -e AppsFilter -e 'In isSpeakerphoneOn' -e 'In isBluetoothScoOn' -e 'requestedCommunicationDevice, device: null' -e 'non sticky GC' | grep -i -e anthropic -e glasstalk -e 'rokid' -e 'AudioService' -e 'BluetoothHeadset' -e 'BtScoManager' -e 'AS.BtHelper' -e 'AudioDeviceBroker' -e 'absolute' -e 'avrcp' -e 'A2dp' | grep -v -e 'jj.glasstalk.*DiagLog' | tail -150", 16000))
            extra.append(rootSection("系統底層：現在收音走哪個裝置",
                "dumpsys media.audio_flinger | grep -i -e 'Input thread' -e 'Input device' -e 'input devices' -e 'Standby' | head -30; dumpsys media.audio_policy | grep -i -A12 'Inputs dump' | head -40", 3500))
            extra.append(rootSection("眼鏡這條藍牙的音量是誰在管（手機管還是眼鏡自己管）",
                "settings get global bluetooth_disable_absolute_volume; getprop persist.bluetooth.disableabsvol; dumpsys audio | grep -i -e 'absolute' -e 'avrcp' -e 'STREAM_MUSIC' -A3 | head -40", 3000))
            val text = base + "\n\n== 寄出這一刻手機的聲音狀況 ==\n" + audio + extra + "\n\n== 系統的使用記錄（最近 3 小時；只有 App 名稱和螢幕開關，系統自己記的） ==\n" + usage
            runOnUiThread {
                val stamp = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US).format(java.util.Date())
                val send = Intent(Intent.ACTION_SEND)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_EMAIL, arrayOf(Prefs.logEmail))
                    .putExtra(Intent.EXTRA_SUBJECT, "GlassTalk 診斷紀錄 $stamp")
                    .putExtra(Intent.EXTRA_TEXT, text)
                try {
                    startActivity(Intent(send).setPackage("com.google.android.gm"))
                } catch (_: Throwable) {
                    try {
                        startActivity(Intent.createChooser(send, "用郵件寄診斷紀錄"))
                    } catch (_: Throwable) {
                        toast("找不到可以寄信的 App")
                    }
                }
            }
        }.start()
    }

    /** 用 root 跑一個「只讀」的查詢，整理成紀錄裡的一段。太長就只留最後面（最新的）。 */
    private fun rootSection(title: String, cmd: String, maxChars: Int): String {
        val body = try {
            val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().use { it.readText() }.trim()
            try { p.waitFor() } catch (_: Throwable) {}
            when {
                out.isEmpty() -> "（系統沒有回資料）"
                out.length > maxChars -> "…（前面略）\n" + out.takeLast(maxChars)
                else -> out
            }
        } catch (e: Throwable) {
            "（問不到：${e.javaClass.simpleName}）"
        }
        return "\n\n== $title ==\n$body"
    }

    /** 用 root 讀系統的使用記錄，整理成「時間 做了什麼」一行一筆。只取 App 換到最前面、螢幕開關、上鎖解鎖。 */
    private fun systemUsage(): String {
        val cmd = "dumpsys usagestats | grep -e ACTIVITY_RESUMED -e SCREEN_INTERACTIVE -e SCREEN_NON_INTERACTIVE -e KEYGUARD_SHOWN -e KEYGUARD_HIDDEN | tail -1500"
        val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        val raw = p.inputStream.bufferedReader().use { it.readLines() }
        try { p.waitFor() } catch (_: Throwable) {}
        if (raw.isEmpty()) return "（系統沒有回資料，可能沒拿到 root）"
        val re = Regex("time=\"([^\"]+)\"\\s+type=(\\w+)(?:\\s+package=(\\S+))?")
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
        val since = System.currentTimeMillis() - 3 * 3600_000L
        val seen = java.util.TreeMap<String, String>()
        for (line in raw) {
            val m = re.find(line) ?: continue
            val time = m.groupValues[1]
            val at = try { fmt.parse(time)?.time ?: continue } catch (_: Throwable) { continue }
            if (at < since) continue
            val pkg = m.groupValues[3]
            val what = when (m.groupValues[2]) {
                "ACTIVITY_RESUMED" -> {
                    val label = try { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() } catch (_: Throwable) { "" }
                    "最前面：" + if (label.isNotEmpty()) "$label（$pkg）" else pkg
                }
                "SCREEN_INTERACTIVE" -> "螢幕開"
                "SCREEN_NON_INTERACTIVE" -> "螢幕關"
                "KEYGUARD_SHOWN" -> "上鎖"
                "KEYGUARD_HIDDEN" -> "解鎖"
                else -> continue
            }
            seen["$time $what"] = "${time.substringAfter(' ')} $what"
        }
        if (seen.isEmpty()) return "（系統回了 ${raw.size} 行，但格式跟預期的不一樣，沒整理出來。前三行：\n" + raw.take(3).joinToString("\n") { it.trim().take(200) } + "）"
        // 連續同一件事只留第一筆
        val out = ArrayList<String>()
        var last = ""
        for (v in seen.values) {
            val what = v.substringAfter(' ')
            if (what == last) continue
            last = what
            out.add(v)
        }
        return out.takeLast(250).joinToString("\n")
    }

    // ───────────────────────── 對話 ─────────────────────────

    private fun onTalkClicked() {
        if (TalkState.running) {
            startService(TalkService.intent(this, TalkService.ACTION_STOP))
        } else {
            startTalk(null)
        }
    }

    private fun sendTyped() {
        val text = etInput.text.toString().trim()
        if (text.isEmpty()) return
        etInput.setText("")
        startTalk(text)
    }

    /** 檢查金鑰和權限，然後啟動對話服務。text 不是 null 時順便送出這句話。 */
    private fun startTalk(text: String?) {
        if (Prefs.apiKey.isBlank()) {
            toast("請先輸入 Claude API 金鑰")
            startActivity(Intent(this, SettingsActivity::class.java))
            return
        }
        val need = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            need.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (need.isNotEmpty()) {
            pendingStartText = text
            wantStartAfterPermission = true
            requestPermissions(need.toTypedArray(), REQ_PERMISSIONS)
            return
        }
        val i = if (text == null) {
            TalkService.intent(this, TalkService.ACTION_START)
        } else {
            TalkService.intent(this, TalkService.ACTION_TEXT).putExtra(TalkService.EXTRA_TEXT, text)
        }
        startForegroundService(i)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PHOTO) {
            if (RokidPhoto.allowed(this)) onPhotoClicked()
            else { DiagLog.add("照片", "沒有拿到讀照片的許可"); toast("要按「全部允許」，才找得到 Rokid 的照片") }
            return
        }
        if (requestCode != REQ_PERMISSIONS || !wantStartAfterPermission) return
        wantStartAfterPermission = false
        val text = pendingStartText
        pendingStartText = null
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            // 通知權限沒給也能用，只是看不到通知列的「停止」按鈕
            val i = if (text == null) {
                TalkService.intent(this, TalkService.ACTION_START)
            } else {
                TalkService.intent(this, TalkService.ACTION_TEXT).putExtra(TalkService.EXTRA_TEXT, text)
            }
            startForegroundService(i)
        } else {
            toast("需要麥克風權限才能對話")
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }
}
