// Claude Messages API 串流用戶端。

const API_URL = 'https://api.anthropic.com/v1/messages';
const API_VERSION = '2023-06-01';
const REQUEST_TIMEOUT_MS = 120000;

// 價格單位：每百萬 token 的美元（2026-12 官方定價，提示在 10 萬 token 以內）。
export const MODELS = {
  haiku: { id: 'claude-haiku-5-5', label: 'Haiku', spoken: '快速模式', inUsd: 0.1, outUsd: 0.5 },
  sonnet: { id: 'claude-sonnet-5-5', label: 'Sonnet', spoken: '標準模式', inUsd: 2, outUsd: 10 },
  opus: { id: 'claude-opus-5-5', label: 'Opus', spoken: '最強模式', inUsd: 4, outUsd: 20 },
};

export const DEFAULT_MODEL = 'haiku';

export function costUsd(modelKey, inputTokens, outputTokens) {
  const model = MODELS[modelKey] || MODELS[DEFAULT_MODEL];
  return (inputTokens * model.inUsd + outputTokens * model.outUsd) / 1e6;
}

function apiError(key, message, status) {
  return Object.assign(new Error(message || key), { key, status });
}

function errorKeyForStatus(status) {
  if (status === 401 || status === 403) return 'keyInvalid';
  if (status === 404) return 'modelMissing';
  if (status === 429) return 'rateLimited';
  if (status === 400 || status === 402) return 'requestRejected';
  if (status === 529 || status >= 500) return 'overloaded';
  return 'requestFailed';
}

// 把 SSE 位元組流切成一筆筆 data JSON。回傳 feed(text) 與 flush()。
export function createSseParser(onEvent) {
  let buffer = '';
  function handleBlock(block) {
    const dataLines = [];
    for (const rawLine of block.split('\n')) {
      const line = rawLine.endsWith('\r') ? rawLine.slice(0, -1) : rawLine;
      if (line.startsWith('data:')) dataLines.push(line.slice(5).replace(/^ /, ''));
    }
    if (!dataLines.length) return;
    const payload = dataLines.join('\n');
    if (payload === '[DONE]') return;
    let parsed;
    try {
      parsed = JSON.parse(payload);
    } catch (_) {
      return;
    }
    onEvent(parsed);
  }
  return {
    feed(text) {
      buffer += text;
      let boundary = buffer.search(/\r?\n\r?\n/);
      while (boundary !== -1) {
        const block = buffer.slice(0, boundary);
        const separator = buffer.slice(boundary).match(/^\r?\n\r?\n/)[0];
        buffer = buffer.slice(boundary + separator.length);
        handleBlock(block);
        boundary = buffer.search(/\r?\n\r?\n/);
      }
    },
    flush() {
      if (buffer.trim()) handleBlock(buffer);
      buffer = '';
    },
  };
}

// 送出一輪對話。onDelta 會收到目前累積的完整文字。
// 回傳 { text, inputTokens, outputTokens }。
export async function askClaude({ apiKey, modelKey, system, messages, maxTokens = 500, onDelta, signal }) {
  const model = MODELS[modelKey] || MODELS[DEFAULT_MODEL];
  let response;
  try {
    response = await fetch(API_URL, {
      method: 'POST',
      headers: {
        'content-type': 'application/json',
        'x-api-key': apiKey,
        'anthropic-version': API_VERSION,
        'anthropic-dangerous-direct-browser-access': 'true',
      },
      body: JSON.stringify({
        model: model.id,
        max_tokens: maxTokens,
        system,
        messages,
        stream: true,
      }),
      timeout: REQUEST_TIMEOUT_MS,
      signal,
    });
  } catch (error) {
    if (signal && signal.aborted) throw apiError('aborted', 'aborted');
    throw apiError('network', (error && error.message) || String(error));
  }

  if (!response.ok) {
    let detail = '';
    try {
      const body = await response.json();
      detail = (body && body.error && body.error.message) || '';
    } catch (_) {}
    throw apiError(errorKeyForStatus(response.status), detail, response.status);
  }

  let text = '';
  let inputTokens = 0;
  let outputTokens = 0;
  let streamError = null;

  const parser = createSseParser((event) => {
    if (event.type === 'message_start' && event.message && event.message.usage) {
      const usage = event.message.usage;
      inputTokens =
        (usage.input_tokens || 0) +
        (usage.cache_creation_input_tokens || 0) +
        (usage.cache_read_input_tokens || 0);
      outputTokens = usage.output_tokens || 0;
    } else if (event.type === 'content_block_delta' && event.delta && event.delta.type === 'text_delta') {
      text += event.delta.text || '';
      if (onDelta) onDelta(text);
    } else if (event.type === 'message_delta' && event.usage) {
      if (typeof event.usage.output_tokens === 'number') outputTokens = event.usage.output_tokens;
      if (typeof event.usage.input_tokens === 'number' && event.usage.input_tokens > inputTokens) {
        inputTokens = event.usage.input_tokens;
      }
    } else if (event.type === 'error') {
      const type = (event.error && event.error.type) || '';
      streamError = apiError(
        type === 'overloaded_error' ? 'overloaded' : 'requestFailed',
        (event.error && event.error.message) || type
      );
    }
  });

  try {
    const reader = response.body.getReader();
    const decoder = new TextDecoder('utf-8');
    while (true) {
      const { value, done } = await reader.read();
      if (done) break;
      parser.feed(decoder.decode(value, { stream: true }));
      if (streamError) break;
    }
    parser.feed(decoder.decode());
    parser.flush();
  } catch (error) {
    if (signal && signal.aborted) throw apiError('aborted', 'aborted');
    // 已經拿到一部分回答時，網路中斷就把現有的內容交回去。
    if (!text) throw apiError('network', (error && error.message) || String(error));
  }

  if (streamError && !text) throw streamError;
  return { text: text.trim(), inputTokens, outputTokens };
}

export function claudeErrorText(error) {
  const key = error && error.key;
  switch (key) {
    case 'keyInvalid': return 'Claude 金鑰無效或已停用';
    case 'modelMissing': return '這把金鑰不能用這個模型';
    case 'rateLimited': return '請求太頻繁，稍等一下再說';
    case 'requestRejected': return 'Claude 拒絕了請求，可能是額度用完';
    case 'overloaded': return 'Claude 目前忙碌，稍後再試';
    case 'network': return '連不上 Claude，請檢查網路';
    default: return 'Claude 回應失敗';
  }
}
