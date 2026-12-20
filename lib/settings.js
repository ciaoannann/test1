// 本機設定：引擎、模型、金鑰、累計用量。

import { CLAUDE_API_KEY } from '../config.js';
import { MODELS, DEFAULT_MODEL } from './claude.js';

const STORE_KEY = 'glasstalk.settings.v1';

function readStore() {
  try {
    const raw = localStorage.getItem(STORE_KEY);
    const parsed = raw ? JSON.parse(raw) : null;
    return parsed && typeof parsed === 'object' ? parsed : {};
  } catch (_) {
    return {};
  }
}

function writeStore(value) {
  try {
    localStorage.setItem(STORE_KEY, JSON.stringify(value));
  } catch (error) {
    console.error('[glasstalk] settings save failed', error && error.message);
  }
}

export function loadSettings() {
  const stored = readStore();
  const configKey = String(CLAUDE_API_KEY || '').trim();
  // 打包時有填金鑰就以它為準並記下來；之後的版本沒填也能沿用。
  const apiKey = configKey || String(stored.apiKey || '');
  const settings = {
    apiKey,
    engine: stored.engine === 'builtin' || stored.engine === 'claude' ? stored.engine : apiKey ? 'claude' : 'builtin',
    model: MODELS[stored.model] ? stored.model : DEFAULT_MODEL,
    totalUsd: Number(stored.totalUsd) > 0 ? Number(stored.totalUsd) : 0,
    totalTurns: Number(stored.totalTurns) > 0 ? Number(stored.totalTurns) : 0,
  };
  if (!apiKey) settings.engine = 'builtin';
  if (configKey && configKey !== stored.apiKey) writeStore(settings);
  return settings;
}

export function saveSettings(settings) {
  writeStore(settings);
}

export function formatUsd(amount) {
  if (!(amount > 0)) return 'US$0';
  if (amount < 0.0001) return '不到 US$0.0001';
  if (amount < 0.01) return `US$${amount.toFixed(4)}`;
  if (amount < 1) return `US$${amount.toFixed(3)}`;
  return `US$${amount.toFixed(2)}`;
}
