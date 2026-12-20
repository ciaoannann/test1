// 眼鏡內建的語言模型（LanguageModel）。不需要金鑰，不扣 Claude API。

const POLL_MS = 16;

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

export function createBuiltinChat() {
  let session = null;

  async function ensure(system) {
    if (session) return session;
    if (typeof LanguageModel === 'undefined') {
      throw Object.assign(new Error('LanguageModel missing'), { key: 'builtinUnavailable' });
    }
    const status = await LanguageModel.availability();
    if (status !== 'available') {
      throw Object.assign(new Error('LanguageModel unavailable'), { key: 'builtinUnavailable' });
    }
    session = await LanguageModel.create({
      initialPrompts: [{ role: 'system', content: system }],
    });
    return session;
  }

  // onDelta 會收到目前累積的完整文字。回傳完整回答。
  async function ask(system, text, onDelta) {
    const active = await ensure(system);
    const stream = active.promptStreaming(text);
    let full = '';
    while (true) {
      const { done, value } = await stream.read();
      if (done) break;
      if (typeof value === 'string' && value.length > 0) {
        full += value;
        if (onDelta) onDelta(full);
      } else {
        await sleep(POLL_MS);
      }
    }
    return full.trim();
  }

  function reset() {
    if (session) {
      try { session.destroy(); } catch (_) {}
      session = null;
    }
  }

  return { ask, reset };
}
