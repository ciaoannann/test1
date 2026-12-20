// 連續語音辨識：getUserMedia → MediaRecorder (Ogg/Opus) → SpeechRecognitionSession。
// 以 VAD 斷句，每講完一句觸發一次 onsegment。
//
// 寫法依照 Rokid 官方範例 samples/realtime-voice-intelligence/lib/asr.js
// （yodaos-project/AIUI，Apache-2.0）精簡而來。

const OPUS_MIME = 'audio/ogg;codecs=opus';
const FRAME_MS = 250;
const START_TIMEOUT_MS = 15000;
const MAX_PENDING_BYTES = 128000;
const PREFERRED_SILENCE_MS = 900;

function asrError(key, detail) {
  return Object.assign(new Error(detail || key), { key });
}

// 先要求「配戴者」收音模式，眼鏡不支援時逐步放寬。
function constraintChain() {
  return [
    { captureSource: 'microphone', microphoneMode: 'wearer', echoCancellation: true },
    { captureSource: 'microphone', microphoneMode: 'wearer' },
    { captureSource: 'microphone' },
    true,
  ];
}

async function openMicrophone() {
  const devices = typeof navigator === 'undefined' ? null : navigator.mediaDevices;
  if (!devices || !devices.getUserMedia) throw asrError('micUnsupported');
  let lastError = null;
  for (const audio of constraintChain()) {
    try {
      return await devices.getUserMedia({
        audio: { ...(audio === true ? {} : audio), sampleRate: 16000, channelCount: 1 },
      });
    } catch (error) {
      lastError = error;
      if (!error || error.name !== 'OverconstrainedError') {
        const denied = error && (error.name === 'NotAllowedError' || error.name === 'SecurityError');
        throw asrError(denied ? 'micDenied' : 'micUnsupported', (error && (error.message || error.name)) || '');
      }
    }
  }
  throw asrError('micUnsupported', (lastError && lastError.message) || '');
}

function pickSegmentation(capabilities) {
  const modes = Array.isArray(capabilities && capabilities.segmentationModes)
    ? capabilities.segmentationModes
    : [];
  if (modes.includes('vad')) {
    const timing = capabilities.vadSilenceDuration;
    if (timing && timing.supported && typeof timing.minMs === 'number' && typeof timing.maxMs === 'number') {
      return {
        mode: 'vad',
        silenceDurationMs: Math.min(timing.maxMs, Math.max(timing.minMs, PREFERRED_SILENCE_MS)),
      };
    }
    return 'vad';
  }
  if (modes.includes('semantic')) return 'semantic';
  if (modes.includes('auto')) return 'auto';
  return undefined;
}

function readSegment(event) {
  const results = event && event.results;
  if (!results || typeof results.length !== 'number') return { index: -1, text: '', isFinal: false };
  const index = typeof event.resultIndex === 'number' ? event.resultIndex : results.length - 1;
  const result = results[index];
  const alternative = result && result[0];
  return {
    index,
    text: alternative && alternative.transcript ? alternative.transcript : '',
    isFinal: Boolean(result && result.isFinal),
  };
}

function releaseStream(stream) {
  if (!stream) return;
  for (const track of stream.getTracks()) {
    try { track.stop(); } catch (_) {}
  }
}

// lang: 辨識語言。callbacks: onstart / oninterim / onsegment / onerror / onend。
export function createRecognizer({ lang = 'zh-CN' } = {}) {
  let current = null;
  const api = { start, stop, isActive: () => Boolean(current) };
  const live = (run) => current === run;

  function dispose(run) {
    current = null;
    clearTimeout(run.timer);
    if (run.writer) {
      try { Promise.resolve(run.writer.abort()).catch(() => {}); } catch (_) {}
    }
    if (run.recorder && run.recorder.state !== 'inactive') {
      try { run.recorder.stop(); } catch (_) {}
    }
    releaseStream(run.stream);
  }

  function finish(run, key, message) {
    if (!live(run)) return;
    dispose(run);
    if (key) {
      console.error('[glasstalk] asr error', key, message || '');
      if (api.onerror) api.onerror({ key, message: message || '' });
    }
    if (api.onend) api.onend();
  }

  function enqueue(run, blob) {
    if (!live(run) || !blob || !blob.size) return;
    run.pendingBytes += blob.size;
    if (run.pendingBytes > MAX_PENDING_BYTES) {
      finish(run, 'uploadSlow');
      return;
    }
    run.queue = run.queue.then(async () => {
      if (!live(run)) return;
      const buffer = await blob.arrayBuffer();
      if (!live(run)) return;
      await run.writer.write(buffer);
      run.pendingBytes -= blob.size;
    });
    run.queue.catch((error) => finish(run, (error && error.key) || 'recognitionFailed', error && error.message));
  }

  async function start() {
    if (current) return;
    const run = { queue: Promise.resolve(), pendingBytes: 0, lastFinalIndex: -1 };
    current = run;
    run.timer = setTimeout(() => finish(run, 'startTimeout'), START_TIMEOUT_MS);
    try {
      const Session = typeof SpeechRecognitionSession === 'undefined' ? null : SpeechRecognitionSession;
      const Recorder = typeof MediaRecorder === 'undefined' ? null : MediaRecorder;
      if (!Session || typeof Session.getCapabilities !== 'function') throw asrError('asrUnsupported');
      if (!Recorder) throw asrError('micUnsupported');

      const capabilities = await Session.getCapabilities();
      if (!live(run)) return;
      const formats = Array.isArray(capabilities && capabilities.audioFormats) ? capabilities.audioFormats : [];
      const opusOk = formats.some(
        (format) => String(format && format.mimeType).toLowerCase().replace(/\s/g, '') === OPUS_MIME
      );
      if (!opusOk || (typeof Recorder.isTypeSupported === 'function' && !Recorder.isTypeSupported(OPUS_MIME))) {
        throw asrError('formatUnsupported');
      }
      const segmentation = pickSegmentation(capabilities);

      const stream = await openMicrophone();
      if (!live(run)) {
        releaseStream(stream);
        return;
      }
      run.stream = stream;

      const options = {
        lang,
        interimResults: Boolean(capabilities.interimResults),
        audio: { mimeType: OPUS_MIME },
      };
      if (segmentation) options.segmentation = segmentation;
      if (capabilities.phrases) {
        options.phrases = [
          { phrase: 'Claude', boost: 5 },
          { phrase: '快速模式', boost: 3 },
          { phrase: '标准模式', boost: 3 },
          { phrase: '最强模式', boost: 3 },
          { phrase: '内建模式', boost: 3 },
          { phrase: '清除对话', boost: 3 },
          { phrase: '结束对话', boost: 3 },
        ];
      }
      const session = new Session(options);
      run.writer = session.audio.getWriter();

      session.onresult = (event) => {
        if (!live(run)) return;
        const { index, text, isFinal } = readSegment(event);
        if (isFinal) {
          if (index <= run.lastFinalIndex) return;
          run.lastFinalIndex = index;
          if (api.oninterim) api.oninterim({ text: '' });
          if (text && api.onsegment) api.onsegment({ text });
        } else if (api.oninterim) {
          api.oninterim({ text });
        }
      };
      session.onerror = (event) => finish(run, (event && event.error) || 'recognitionFailed', event && event.message);
      session.onend = () => finish(run);

      const recorder = new Recorder(stream, { mimeType: OPUS_MIME });
      run.recorder = recorder;
      recorder.onstart = () => {
        if (!live(run)) return;
        clearTimeout(run.timer);
        if (api.onstart) api.onstart();
      };
      recorder.ondataavailable = (event) => enqueue(run, event.data);
      recorder.onerror = (event) =>
        finish(run, 'micUnsupported', (event && event.error && event.error.message) || (event && event.message));
      recorder.start(FRAME_MS);
    } catch (error) {
      finish(run, (error && error.key) || 'recognitionFailed', error && error.message);
    }
  }

  // 立刻關閉麥克風，不等最後一句的結果，也不觸發 onend。
  function stop() {
    if (current) dispose(current);
  }

  return api;
}

export function asrErrorText(key) {
  switch (key) {
    case 'micDenied': return '麥克風權限被拒絕';
    case 'micUnsupported': return '無法開啟麥克風';
    case 'asrUnsupported': return '這副眼鏡的系統不支援語音辨識';
    case 'formatUnsupported': return '語音格式不支援';
    case 'startTimeout': return '麥克風啟動逾時';
    case 'uploadSlow': return '網路太慢，語音送不出去';
    default: return '語音辨識中斷';
  }
}
