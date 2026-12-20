package com.jj.glasstalk

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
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
    }

    private lateinit var tvGlasses: TextView
    private lateinit var tvTalk: TextView
    private lateinit var tvDiag: TextView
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
        tvTranscript = findViewById(R.id.tv_transcript)
        scroll = findViewById(R.id.scroll)
        btnConnect = findViewById(R.id.btn_connect)
        btnTalk = findViewById(R.id.btn_talk)
        btnSkip = findViewById(R.id.btn_skip)
        etInput = findViewById(R.id.et_input)
        spMode = findViewById(R.id.sp_mode)

        btnConnect.setOnClickListener { onConnectClicked() }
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
        if (Prefs.token.isNotBlank() && !GlassesLink.linkReady && !GlassesLink.connecting) {
            GlassesLink.connect(this, Prefs.token)
        }
    }

    override fun onStart() {
        super.onStart()
        TalkState.listener = { render() }
        GlassesLink.onStateChanged = { render() }
        spMode.setSelection(Mode.entries.indexOf(Prefs.mode))
        render()
    }

    override fun onStop() {
        TalkState.listener = null
        GlassesLink.onStateChanged = null
        super.onStop()
    }

    private fun render() {
        val glasses = when {
            GlassesLink.linkReady && GlassesLink.viewReady -> "眼鏡：已連線，鏡片畫面已開啟"
            GlassesLink.linkReady -> "眼鏡：已連線，正在開啟鏡片畫面…"
            GlassesLink.connecting -> "眼鏡：連線中…"
            GlassesLink.lastError != null -> "眼鏡：${GlassesLink.lastError}"
            else -> "眼鏡：尚未連線（不連也能先用手機試對話）"
        }
        tvGlasses.text = glasses
        btnConnect.text = if (GlassesLink.linkReady) "中斷眼鏡" else "連接眼鏡"
        tvTalk.text = "對話：${TalkState.status}"
        val diag = GlassesLink.diagnostics()
        tvDiag.text = diag
        tvDiag.visibility = if (diag.isEmpty()) View.GONE else View.VISIBLE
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
            GlassesLink.disconnect()
            return
        }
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
            is GlassesLink.AuthOutcome.Success -> GlassesLink.connect(this, outcome.token)
            is GlassesLink.AuthOutcome.Failed -> toast("授權失敗：${outcome.message}")
            GlassesLink.AuthOutcome.Cancelled -> toast("已取消授權")
        }
        render()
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
