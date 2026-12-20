// 語音指令判斷。語音辨識可能輸出簡體字或把英文聽成別的字，所以兩種寫法都收。

const PUNCTUATION = /[\s，。！？、,.!?~～「」“”"'：:；;…]/g;

export function normalize(text) {
  return String(text || '').replace(PUNCTUATION, '').toLowerCase();
}

const RULES = [
  { type: 'exit', pattern: /^(请|請)?(结束|結束|停止|关闭|關閉|退出)(对话|對話|聊天|glasstalk)$|^退出$/ },
  { type: 'stop', pattern: /^(停|停止|停一下|别说了|別說了|不用说了|不用說了|安静|安靜)$/ },
  { type: 'pause', pattern: /^(请|請)?(暂停|暫停)(聆听|聆聽|收音|对话|對話)?$/ },
  { type: 'clear', pattern: /^(请|請)?(清除|清空|重置)(对话|對話|记忆|記憶|内容|內容)?$|^(重新开始|重新開始|新对话|新對話)$/ },
  { type: 'usage', pattern: /^(查看|显示|顯示|看)?(用量|费用|費用|花费|花費)$|^花了多少(钱|錢)?$/ },
  { type: 'model', model: 'haiku', pattern: /^(切换到|切換到|切换|切換|改用|换成|換成|用)?(快速模式|快速模型|haiku|海库|海酷)$/ },
  { type: 'model', model: 'sonnet', pattern: /^(切换到|切換到|切换|切換|改用|换成|換成|用)?(标准模式|標準模式|标准模型|標準模型|sonnet)$/ },
  { type: 'model', model: 'opus', pattern: /^(切换到|切換到|切换|切換|改用|换成|換成|用)?(最强模式|最強模式|最强模型|最強模型|opus)$/ },
  { type: 'engine', engine: 'builtin', pattern: /^(切换到|切換到|切换|切換|改用|换成|換成|用)?(内建|內建|内置|內置|免费|免費)(模式|模型)$/ },
  { type: 'engine', engine: 'claude', pattern: /^(切换到|切換到|切换|切換|改用|换成|換成|用)?(claude|cloud|克劳德|克勞德|付费|付費)(模式|模型)$/ },
];

// 只有整句都是指令時才算，避免平常講話誤觸。
export function parseCommand(text) {
  const compact = normalize(text);
  if (!compact || compact.length > 14) return null;
  for (const rule of RULES) {
    if (rule.pattern.test(compact)) {
      return { type: rule.type, model: rule.model, engine: rule.engine };
    }
  }
  return null;
}
