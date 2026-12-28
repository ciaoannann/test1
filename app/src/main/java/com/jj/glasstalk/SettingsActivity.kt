package com.jj.glasstalk

import android.app.Activity
import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.Spinner
import android.widget.Toast

class SettingsActivity : Activity() {

    private lateinit var etKey: EditText
    private lateinit var spModel: Spinner
    private lateinit var spLang: Spinner
    private lateinit var spMic: Spinner
    private lateinit var etSize: EditText
    private lateinit var etChars: EditText
    private lateinit var etMirrorSize: EditText
    private lateinit var etMirrorChars: EditText
    private lateinit var cbMirrorScreen: CheckBox
    private lateinit var cbLogSnippets: CheckBox
    private lateinit var cbPocket: CheckBox
    private lateinit var cbRegion: CheckBox
    private lateinit var cbPocketOnly: CheckBox
    private lateinit var cbRestEar: CheckBox
    private lateinit var cbTranscript: CheckBox
    private lateinit var cbAutoRate: CheckBox
    private lateinit var cbClock: CheckBox
    private lateinit var cbClockPinned: CheckBox
    private lateinit var cbWeather: CheckBox
    private lateinit var cbRootBattery: CheckBox
    private lateinit var cbTemple: CheckBox
    private lateinit var cbHelperDraw: CheckBox
    private lateinit var etTempleHost: EditText
    private lateinit var etCardSecs: EditText
    private lateinit var cbChatStyle: CheckBox
    private lateinit var cbWeatherAuto: CheckBox
    private lateinit var etWeatherPlace: EditText
    private lateinit var etRevealRate: EditText
    private lateinit var etRegionPercent: EditText
    private lateinit var etRegionHeight: EditText
    private lateinit var etAutoHide: EditText
    private lateinit var cbShowUser: CheckBox
    private lateinit var etRate: EditText
    private lateinit var etPrompt: EditText

    private val micValues = arrayOf(Prefs.MIC_BLUETOOTH, Prefs.MIC_PHONE)
    private val micLabels = arrayOf("眼鏡的麥克風和喇叭（藍牙）", "手機的麥克風")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        etKey = findViewById(R.id.et_key)
        spModel = findViewById(R.id.sp_model)
        spLang = findViewById(R.id.sp_lang)
        spMic = findViewById(R.id.sp_mic)
        etSize = findViewById(R.id.et_size)
        etChars = findViewById(R.id.et_chars)
        etMirrorSize = findViewById(R.id.et_mirror_size)
        etMirrorChars = findViewById(R.id.et_mirror_chars)
        cbMirrorScreen = findViewById(R.id.cb_mirror_screen)
        cbLogSnippets = findViewById(R.id.cb_log_snippets)
        cbPocket = findViewById(R.id.cb_pocket)
        cbRegion = findViewById(R.id.cb_region)
        cbPocketOnly = findViewById(R.id.cb_pocket_only)
        cbRestEar = findViewById(R.id.cb_rest_ear)
        cbTranscript = findViewById(R.id.cb_transcript)
        cbAutoRate = findViewById(R.id.cb_auto_rate)
        cbClock = findViewById(R.id.cb_clock)
        cbClockPinned = findViewById(R.id.cb_clock_pinned)
        cbWeather = findViewById(R.id.cb_weather)
        cbRootBattery = findViewById(R.id.cb_root_battery)
        cbTemple = findViewById(R.id.cb_temple)
        cbHelperDraw = findViewById(R.id.cb_helper_draw)
        etTempleHost = findViewById(R.id.et_temple_host)
        etCardSecs = findViewById(R.id.et_card_secs)
        cbChatStyle = findViewById(R.id.cb_chat_style)
        cbWeatherAuto = findViewById(R.id.cb_weather_auto)
        etWeatherPlace = findViewById(R.id.et_weather_place)
        etRevealRate = findViewById(R.id.et_reveal_rate)
        etRegionPercent = findViewById(R.id.et_region_percent)
        etRegionHeight = findViewById(R.id.et_region_height)
        etAutoHide = findViewById(R.id.et_auto_hide)
        cbShowUser = findViewById(R.id.cb_show_user)
        etRate = findViewById(R.id.et_rate)
        etPrompt = findViewById(R.id.et_prompt)

        bindSpinner(spModel, Prefs.MODELS, Prefs.MODELS.indexOf(Prefs.model))
        bindSpinner(spLang, Prefs.SPEECH_LANG_LABELS, Prefs.SPEECH_LANG_TAGS.indexOf(Prefs.speechLang))
        bindSpinner(spMic, micLabels, micValues.indexOf(Prefs.micSource))

        etKey.setText(Prefs.apiKey)
        etSize.setText(Prefs.lensTextSize.toString())
        etChars.setText(Prefs.lensChars.toString())
        etMirrorSize.setText(Prefs.mirrorTextSize.toString())
        etMirrorChars.setText(Prefs.mirrorChars.toString())
        cbMirrorScreen.isChecked = Prefs.mirrorKeepScreenOn
        cbLogSnippets.isChecked = Prefs.logSnippets
        cbPocket.isChecked = Prefs.pocketButton
        cbRegion.isChecked = Prefs.mirrorRegion
        cbPocketOnly.isChecked = Prefs.mirrorPocketOnly
        cbRestEar.isChecked = Prefs.restEar
        cbTranscript.isChecked = Prefs.mirrorTranscript
        cbAutoRate.isChecked = Prefs.mirrorAutoRate
        cbClock.isChecked = Prefs.mirrorClock
        cbClockPinned.isChecked = Prefs.mirrorClockPinned
        cbWeather.isChecked = Prefs.mirrorWeather
        cbRootBattery.isChecked = Prefs.rootBattery
        cbTemple.isChecked = Prefs.templeOn
        cbHelperDraw.isChecked = Prefs.helperDraw
        etTempleHost.setText(Prefs.templeHost)
        etCardSecs.setText(Prefs.lensCardSecs.toString())
        cbChatStyle.isChecked = Prefs.mirrorChatStyle
        cbWeatherAuto.isChecked = Prefs.weatherAuto
        etWeatherPlace.setText(Prefs.weatherPlace)
        etRevealRate.setText(Prefs.mirrorRevealRate.toString())
        etRegionPercent.setText(Prefs.mirrorRegionPercent.toString())
        etRegionHeight.setText(Prefs.mirrorRegionHeight.toString())
        etAutoHide.setText(Prefs.mirrorAutoHide.toString())
        cbShowUser.isChecked = Prefs.mirrorOnlyClaude
        etRate.setText(Prefs.speechRate.toString())
        etPrompt.setText(Prefs.customPrompt)

        findViewById<Button>(R.id.btn_reset_prompt).setOnClickListener {
            etPrompt.setText(Prefs.DEFAULT_PROMPT)
        }
        findViewById<Button>(R.id.btn_save).setOnClickListener { save() }
        findViewById<Button>(R.id.btn_ear_cut).apply { text = EarCut.label(); setOnClickListener { EarCut.ask(this@SettingsActivity) { text = EarCut.label() } } }
        findViewById<Button>(R.id.btn_ear_model).apply { text = EarPick.label(); setOnClickListener { EarPick.ask(this@SettingsActivity) { text = EarPick.label() } } }
    }

    private fun bindSpinner(spinner: Spinner, labels: Array<String>, selected: Int) {
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinner.adapter = adapter
        spinner.setSelection(if (selected >= 0) selected else 0)
    }

    /** 離開設定頁（按返回、切到別的 App）也要存，不然打了勾卻沒生效。 */
    override fun onPause() {
        super.onPause()
        if (!stored) store()
    }

    private var stored = false

    private fun save() {
        store()
        stored = true
        val note = if (TalkState.running) "已儲存。模型、麥克風、語速要停止對話再重新開始才會生效" else "已儲存"
        Toast.makeText(this, note, Toast.LENGTH_LONG).show()
        finish()
    }

    private fun store() {
        val oldSize = Prefs.lensTextSize
        val oldMirrorSize = Prefs.mirrorTextSize
        Prefs.apiKey = etKey.text.toString()
        Prefs.model = Prefs.MODELS[spModel.selectedItemPosition.coerceIn(0, Prefs.MODELS.size - 1)]
        Prefs.speechLang = Prefs.SPEECH_LANG_TAGS[spLang.selectedItemPosition.coerceIn(0, Prefs.SPEECH_LANG_TAGS.size - 1)]
        Prefs.micSource = micValues[spMic.selectedItemPosition.coerceIn(0, micValues.size - 1)]
        Prefs.lensTextSize = etSize.text.toString().trim().toIntOrNull() ?: 20
        Prefs.lensChars = etChars.text.toString().trim().toIntOrNull() ?: 40
        Prefs.mirrorTextSize = etMirrorSize.text.toString().trim().toIntOrNull() ?: 15
        Prefs.mirrorChars = etMirrorChars.text.toString().trim().toIntOrNull() ?: 90
        Prefs.mirrorKeepScreenOn = cbMirrorScreen.isChecked
        Prefs.logSnippets = cbLogSnippets.isChecked
        Prefs.pocketButton = cbPocket.isChecked
        Prefs.mirrorRegion = cbRegion.isChecked
        Prefs.mirrorPocketOnly = cbPocketOnly.isChecked
        Prefs.restEar = cbRestEar.isChecked
        Prefs.mirrorTranscript = cbTranscript.isChecked
        Prefs.mirrorAutoRate = cbAutoRate.isChecked
        Prefs.mirrorClock = cbClock.isChecked
        Prefs.mirrorWeather = cbWeather.isChecked
        Prefs.rootBattery = cbRootBattery.isChecked
        Prefs.templeOn = cbTemple.isChecked
        Prefs.templeHost = etTempleHost.text.toString()
        Prefs.lensCardSecs = etCardSecs.text.toString().trim().toIntOrNull() ?: 60
        Temple.restart(this)
        val oldHelper = Prefs.helperDraw
        Prefs.helperDraw = cbHelperDraw.isChecked
        if (oldHelper != Prefs.helperDraw) {
            DiagLog.add("小幫手畫面", if (Prefs.helperDraw) "設定：打開「字幕改由小幫手畫」" else "設定：關掉「字幕改由小幫手畫」，回到官方畫面")
            if (Prefs.helperDraw) { if (MirrorState.active) HelperLink.start() } else HelperLink.stop()
            GlassesLink.helperChanged()
        }
        Prefs.weatherAuto = cbWeatherAuto.isChecked
        Prefs.weatherPlace = etWeatherPlace.text.toString().ifBlank { "25.13,121.74" }
        val oldPinned = Prefs.mirrorClockPinned
        val oldChat = Prefs.mirrorChatStyle
        Prefs.mirrorClockPinned = cbClockPinned.isChecked
        Prefs.mirrorChatStyle = cbChatStyle.isChecked
        if (oldPinned != Prefs.mirrorClockPinned || oldChat != Prefs.mirrorChatStyle) GlassesLink.reopenView()
        Prefs.mirrorRevealRate = etRevealRate.text.toString().trim().toIntOrNull() ?: 6
        Prefs.mirrorRegionPercent = etRegionPercent.text.toString().trim().toIntOrNull() ?: 40
        Prefs.mirrorRegionHeight = etRegionHeight.text.toString().trim().toIntOrNull() ?: 20
        Prefs.mirrorAutoHide = etAutoHide.text.toString().trim().toIntOrNull() ?: 15
        Prefs.mirrorOnlyClaude = cbShowUser.isChecked
        Prefs.speechRate = etRate.text.toString().trim().toFloatOrNull() ?: 1.0f
        Prefs.customPrompt = etPrompt.text.toString().trim().ifEmpty { Prefs.DEFAULT_PROMPT }

        if (Prefs.lensTextSize != oldSize || Prefs.mirrorTextSize != oldMirrorSize) GlassesLink.reopenView()
        DiagLog.add("設定", "已儲存：區域模式=${Prefs.mirrorRegion} 起點=${Prefs.mirrorRegionPercent} 高度=${Prefs.mirrorRegionHeight}")
    }
}
