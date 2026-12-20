<script def>
{
  "navigationBarTitleText": "GlassTalk"
}
</script>

<script setup>
import wx from 'wx';
import { createRecognizer, asrErrorText } from '../../lib/asr.js';
import { askClaude, claudeErrorText, costUsd, MODELS } from '../../lib/claude.js';
import { createBuiltinChat } from '../../lib/builtin.js';
import { parseCommand } from '../../lib/commands.js';
import { loadSettings, saveSettings, formatUsd } from '../../lib/settings.js';
import { createSpeaker } from '../../lib/tts.js';

const STYLE_RULES =
  '使用者戴著智慧眼鏡用語音跟你對話，你的回答會顯示在很小的鏡片螢幕上並被朗讀出來。' +
  '請用繁體中文、台灣的口語用詞回答，直接講重點，通常控制在六十個字以內；使用者要求詳細說明時才多講。' +
  '不要使用 Markdown、條列符號、表情符號或括號註解。' +
  '使用者的話是語音辨識轉出來的，可能有錯字、同音字或簡體字，請依上下文理解，不要糾正他的用字。';

const CLAUDE_SYSTEM = `你是 Claude，由 Anthropic 開發的 AI 助理。${STYLE_RULES}`;
const BUILTIN_SYSTEM = `你是智慧眼鏡上的語音助理。${STYLE_RULES}`;

// 只帶最近幾輪對話，避免越聊越貴。
const MAX_HISTORY_MESSAGES = 12;
const MAX_ASR_RESTARTS = 3;
const USER_LINE_CHARS = 60;

function tail(text, count) {
  const value = String(text || '');
  return value.length > count ? `…${value.slice(-count)}` : value;
}

export default {
  data: {
    modeText: '',
    statusText: '啟動中',
    replyText: '',
    replyClass: 'reply reply-hint',
    userText: '',
    usageText: '',
  },

  onLoad() {
    this.loadedAt = Date.now();
    this.closed = false;
    this.paused = false;
    this.hidden = false;
    this.busy = false;
    this.asrRestarts = 0;
    this.history = [];
    this.sessionUsd = 0;
    this.settings = loadSettings();
    this.speaker = createSpeaker();
    this.builtin = createBuiltinChat();

    this.voice = createRecognizer({ lang: 'zh-CN' });
    this.voice.onstart = () => {
      this.asrRestarts = 0;
      if (!this.busy) this.setStatus('聆聽中');
    };
    this.voice.oninterim = ({ text }) => {
      if (this.busy || !text) return;
      this.setData({ userText: tail(text, USER_LINE_CHARS) });
    };
    this.voice.onsegment = ({ text }) => this.handleSegment(text);
    this.voice.onerror = ({ key }) => {
      this.lastAsrError = key;
    };
    this.voice.onend = () => this.handleAsrEnd();

    this.refreshMode();
    this.showHint(
      this.settings.apiKey
        ? '說話就可以開始。按一下鏡腿可暫停。'
        : '還沒設定 Claude 金鑰，先用內建模型回答。說話就可以開始。'
    );
    this.setData({ usageText: this.usageLine(null) });
    this.voice.start();
  },

  onShow() {
    if (!this.hidden) return;
    this.hidden = false;
    if (!this.closed && !this.paused) {
      this.asrRestarts = 0;
      this.voice.start();
    }
  },

  onHide() {
    this.hidden = true;
    this.abortTurn();
    if (this.voice) this.voice.stop();
  },

  onUnload() {
    this.closed = true;
    this.abortTurn();
    if (this.voice) this.voice.stop();
    if (this.builtin) this.builtin.reset();
  },

  // ---- 畫面 ----

  setStatus(statusText) {
    if (this.closed) return;
    this.setData({ statusText });
  },

  showHint(text) {
    if (this.closed) return;
    this.setData({ replyText: text, replyClass: 'reply reply-hint' });
  },

  showReply(text) {
    if (this.closed) return;
    this.setData({ replyText: text, replyClass: 'reply' });
  },

  refreshMode() {
    const { engine, model } = this.settings;
    const modeText = engine === 'claude' ? `Claude ${MODELS[model].label}` : '內建模型';
    this.setData({ modeText });
  },

  usageLine(turn) {
    if (this.settings.engine !== 'claude') return '內建模型，不扣 Claude API';
    const total = `累計 ${formatUsd(this.settings.totalUsd)}`;
    if (!turn) return total;
    return `本次 ${formatUsd(turn.usd)}（${turn.inputTokens}+${turn.outputTokens} token）· ${total}`;
  },

  // ---- 語音輸入 ----

  handleAsrEnd() {
    if (this.closed || this.paused || this.hidden) return;
    if (this.asrRestarts >= MAX_ASR_RESTARTS) {
      this.paused = true;
      this.setStatus('已暫停');
      this.showHint(`${asrErrorText(this.lastAsrError)}。按一下鏡腿再試一次。`);
      return;
    }
    this.asrRestarts += 1;
    const delay = 500 * this.asrRestarts;
    setTimeout(() => {
      if (this.closed || this.paused || this.hidden) return;
      this.voice.start();
    }, delay);
  },

  handleSegment(text) {
    if (this.closed || this.paused) return;
    const spoken = String(text || '').trim();
    if (!spoken) return;
    const command = parseCommand(spoken);

    // 回答進行中只接受指令，其他聲音（包含喇叭自己的聲音）一律忽略。
    if (this.busy) {
      if (!command) return;
      if (command.type === 'exit' || command.type === 'pause') {
        this.runCommand(command);
      } else if (command.type === 'stop') {
        this.abortTurn();
        this.setStatus(this.voice.isActive() ? '聆聽中' : '啟動中');
        this.showHint('已停止回答。請說話。');
      }
      return;
    }

    this.setData({ userText: tail(spoken, USER_LINE_CHARS) });
    if (command) {
      this.runCommand(command);
      return;
    }
    this.runTurn(spoken);
  },

  runCommand(command) {
    // 沒有在回答時說「停止」，不需要做任何事。
    if (command.type === 'stop') return;
    if (command.type === 'exit') {
      this.exit();
      return;
    }
    if (command.type === 'pause') {
      this.pause();
      return;
    }
    if (command.type === 'clear') {
      this.history = [];
      this.builtin.reset();
      this.announce('好，前面的對話已清除。');
      return;
    }
    if (command.type === 'usage') {
      if (this.settings.engine !== 'claude') {
        this.announce('現在用的是內建模型，不扣 Claude API。');
      } else {
        this.announce(
          `這次開啟花了 ${formatUsd(this.sessionUsd)}，累計 ${formatUsd(this.settings.totalUsd)}，共 ${this.settings.totalTurns} 次回答。`,
          false
        );
      }
      return;
    }
    if (command.type === 'model') {
      if (!this.settings.apiKey) {
        this.announce('還沒設定 Claude 金鑰，目前只能用內建模型。');
        return;
      }
      this.settings.engine = 'claude';
      this.settings.model = command.model;
      saveSettings(this.settings);
      this.refreshMode();
      this.setData({ usageText: this.usageLine(null) });
      this.announce(`已切換到 ${MODELS[command.model].label}，${MODELS[command.model].spoken}。`);
      return;
    }
    if (command.type === 'engine') {
      if (command.engine === 'claude' && !this.settings.apiKey) {
        this.announce('還沒設定 Claude 金鑰，目前只能用內建模型。');
        return;
      }
      this.settings.engine = command.engine;
      saveSettings(this.settings);
      this.refreshMode();
      this.setData({ usageText: this.usageLine(null) });
      this.announce(
        command.engine === 'claude'
          ? `已切換到 Claude ${MODELS[this.settings.model].label}。`
          : '已切換到內建模型，不扣 Claude API。'
      );
    }
  },

  // 顯示並朗讀一句系統訊息。
  async announce(text, speakIt = true) {
    this.showHint(text);
    if (!speakIt) return;
    this.busy = true;
    this.setStatus('回答中');
    try {
      await this.speaker.speak(text);
    } finally {
      this.endTurn();
    }
  },

  // ---- 一輪對話 ----

  async runTurn(spoken) {
    this.busy = true;
    this.setStatus('思考中');
    this.showReply('…');
    const controller = typeof AbortController === 'undefined' ? null : new AbortController();
    this.turnController = controller;
    const engine = this.settings.engine;
    let answer = '';
    try {
      if (engine === 'claude') {
        const messages = this.history.concat([{ role: 'user', content: spoken }]);
        const result = await askClaude({
          apiKey: this.settings.apiKey,
          modelKey: this.settings.model,
          system: CLAUDE_SYSTEM,
          messages,
          onDelta: (full) => this.showReply(full),
          signal: controller ? controller.signal : undefined,
        });
        answer = result.text;
        const usd = costUsd(this.settings.model, result.inputTokens, result.outputTokens);
        this.sessionUsd += usd;
        this.settings.totalUsd += usd;
        this.settings.totalTurns += 1;
        saveSettings(this.settings);
        this.setData({
          usageText: this.usageLine({ usd, inputTokens: result.inputTokens, outputTokens: result.outputTokens }),
        });
      } else {
        answer = await this.builtin.ask(BUILTIN_SYSTEM, spoken, (full) => this.showReply(full));
      }
      if (this.closed || this.turnController !== controller) return;
      if (!answer) {
        this.showHint('沒有收到回答，請再說一次。');
        return;
      }
      this.history = this.history
        .concat([
          { role: 'user', content: spoken },
          { role: 'assistant', content: answer },
        ])
        .slice(-MAX_HISTORY_MESSAGES);
      this.showReply(answer);
      this.setStatus('回答中');
      await this.speaker.speak(answer);
    } catch (error) {
      if (this.closed || (error && error.key === 'aborted')) return;
      console.error('[glasstalk] turn failed', error && error.key, error && error.message);
      const message =
        engine === 'claude'
          ? claudeErrorText(error)
          : error && error.key === 'builtinUnavailable'
            ? '內建模型目前無法使用'
            : '內建模型回應失敗';
      this.showHint(`${message}。`);
      if (engine !== 'claude') this.builtin.reset();
    } finally {
      if (this.turnController === controller) {
        this.turnController = null;
        this.endTurn();
      }
    }
  },

  endTurn() {
    this.busy = false;
    if (this.closed) return;
    if (this.paused) this.setStatus('已暫停');
    else this.setStatus(this.voice.isActive() ? '聆聽中' : '啟動中');
  },

  abortTurn() {
    const controller = this.turnController;
    this.turnController = null;
    if (controller) {
      try { controller.abort(); } catch (_) {}
    }
    if (this.speaker) this.speaker.stop();
    this.busy = false;
  },

  // ---- 暫停、繼續、離開 ----

  pause() {
    this.paused = true;
    this.abortTurn();
    this.voice.stop();
    this.setStatus('已暫停');
    this.showHint('已暫停聆聽。按一下鏡腿繼續。');
  },

  resume() {
    this.paused = false;
    this.asrRestarts = 0;
    this.lastAsrError = null;
    this.setStatus('啟動中');
    this.showHint('請說話。');
    this.voice.start();
  },

  exit() {
    this.closed = true;
    this.abortTurn();
    this.voice.stop();
    if (typeof this.finish === 'function') {
      this.finish();
      return;
    }
    wx.navigateBack({});
  },

  // Enter：回答中先打斷，否則切換暫停/繼續。Backspace 維持系統預設（離開）。
  onKeyUp(event) {
    if (!event || event.code !== 'Enter') return;
    if (typeof event.preventDefault === 'function') event.preventDefault();
    // 開啟頁面的那一下按鍵放開時也會進來，忽略它。
    if (Date.now() - (this.loadedAt || 0) < 1000) return;
    if (this.paused) {
      this.resume();
      return;
    }
    if (this.busy) {
      this.abortTurn();
      this.setStatus(this.voice.isActive() ? '聆聽中' : '啟動中');
      this.showHint('已停止回答。請說話。');
      return;
    }
    this.pause();
  },
};
</script>

<page>
  <view class="stage">
    <view class="top">
      <text class="mode">{{modeText}}</text>
      <text class="status">{{statusText}}</text>
    </view>

    <view class="reply-area">
      <text class="{{replyClass}}">{{replyText}}</text>
    </view>

    <view class="user-line">
      <text class="user-text">{{userText}}</text>
    </view>

    <view class="footer">
      <text class="usage">{{usageText}}</text>
    </view>
  </view>
</page>

<style>
.stage {
  width: 100%;
  height: 100%;
  display: flex;
  flex-direction: column;
  box-sizing: border-box;
  padding: 12px 16px;
}

.top {
  display: flex;
  flex-direction: row;
  justify-content: space-between;
  align-items: center;
  padding-bottom: 6px;
  border-bottom: 1px solid rgba(64, 255, 94, 0.24);
}

.mode {
  font-size: 13px;
  line-height: 18px;
  font-weight: 500;
  color: rgba(64, 255, 94, 0.72);
}

.status {
  font-size: 13px;
  line-height: 18px;
  color: #40ff5e;
}

/* 回答區：靠下對齊，內容太長時從上面裁掉，最新的字永遠看得到。 */
.reply-area {
  flex: 1 1 auto;
  display: flex;
  flex-direction: column;
  justify-content: flex-end;
  overflow: hidden;
  padding-top: 8px;
}

.reply {
  font-size: 20px;
  line-height: 30px;
  color: #40ff5e;
}

.reply-hint {
  font-size: 16px;
  line-height: 24px;
  color: rgba(64, 255, 94, 0.72);
}

.user-line {
  margin-top: 8px;
  min-height: 20px;
  width: 100%;
  display: flex;
  flex-direction: row;
  justify-content: flex-end;
  overflow: hidden;
}

.user-text {
  flex-shrink: 0;
  font-size: 13px;
  line-height: 20px;
  color: rgba(64, 255, 94, 0.48);
  white-space: nowrap;
}

.footer {
  margin-top: 6px;
  padding-top: 6px;
  border-top: 1px solid rgba(64, 255, 94, 0.24);
}

.usage {
  font-size: 11px;
  line-height: 16px;
  color: rgba(64, 255, 94, 0.48);
}
</style>
