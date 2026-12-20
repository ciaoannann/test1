# Agent: GlassTalk

- **Version**: 0.1.0
- **Description**: 戴著眼鏡用語音和 Claude 對話。回答會串流顯示在鏡片上並朗讀。

## Pages

- `pages/index` (entry): 持續聆聽配戴者的聲音，每講完一句送給模型，回答顯示在鏡片中央並朗讀。底部顯示目前模型和這次用量。Enter 暫停或繼續聆聽，Backspace 離開。

## Capabilities

- Permissions: `RECORD_AUDIO`
- ASR: `SpeechRecognitionSession`（Ogg/Opus，VAD 斷句，配戴者麥克風）
- LLM: 兩種引擎
  - Claude：`fetch` 直接呼叫 Claude Messages API（串流），需要使用者自己的 API 金鑰
  - 內建：`LanguageModel`，不需要金鑰
- TTS: `speechSynthesis.synthesize()` + `SpeechAudioPlayer`
- Storage: `localStorage`（引擎、模型、累計用量、金鑰）

## Voice commands

- 「快速模式」「標準模式」「最強模式」：切換 Claude Haiku / Sonnet / Opus
- 「內建模式」「Claude 模式」：切換引擎
- 「清除對話」：忘掉前面的內容
- 「查看用量」：顯示累計花費
- 「停止」：打斷正在講的回答
- 「暫停聆聽」：關麥克風（按一下鏡腿繼續）
- 「結束對話」：離開

## Privacy

- 金鑰和設定只存在裝置的本機儲存。
- 使用 Claude 引擎時，辨識後的文字會送到 Anthropic 的 API；使用內建引擎時由 Rokid 的服務處理。
- 麥克風聲音只送進語音辨識，不另外保存。
